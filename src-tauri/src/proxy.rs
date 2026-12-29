//! Local loopback reverse proxy on 127.0.0.1:<ephemeral_port>.
//!
//! Streams `/api/*` and `/s/*` (including SSE streams, 16 MB speedtest uploads,
//! multi-GB chunked uploads, and media Range requests) directly to the currently
//! active MyServer Backend profile with DefaultBodyLimit disabled.

use crate::servers::{is_private_or_local_url, resolve_server_route, ServerProfile, ServerStore};
use axum::body::Body;
use axum::extract::{DefaultBodyLimit, State};
use axum::http::{HeaderMap, HeaderName, HeaderValue, Method, Request, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router};
use reqwest::Client;
use serde_json::json;
use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::net::TcpListener;
use tokio::sync::RwLock;
use tower_http::cors::{AllowHeaders, AllowMethods, AllowOrigin, CorsLayer};

#[derive(Debug, Clone)]
pub struct CachedRoute {
    pub route_name: String,
    pub base_url: String,
    pub checked_at: Instant,
}

#[derive(Clone)]
pub struct ProxyState {
    pub servers: Arc<RwLock<ServerStore>>,
    pub route_cache: Arc<RwLock<HashMap<String, CachedRoute>>>,
    pub route_refresh_inflight: Arc<RwLock<HashSet<String>>>,
    pub strict_client: Client,
    pub lan_client: Client,
    pub proxy_port: u16,
}

impl ProxyState {
    fn client_for_url(&self, url: &str) -> &Client {
        if is_private_or_local_url(url) {
            &self.lan_client
        } else {
            &self.strict_client
        }
    }
}

fn spawn_route_refresh(state: &ProxyState, profile: &ServerProfile) {
    let profile_id = profile.id.clone();
    let prof_clone = profile.clone();
    let route_cache = state.route_cache.clone();
    let servers = state.servers.clone();
    let inflight = state.route_refresh_inflight.clone();
    tokio::spawn(async move {
        {
            let mut set = inflight.write().await;
            if !set.insert(profile_id.clone()) {
                return;
            }
        }
        let res = resolve_server_route(&prof_clone).await;
        {
            let mut cache = route_cache.write().await;
            cache.insert(
                profile_id.clone(),
                CachedRoute {
                    route_name: res.active_route.clone(),
                    base_url: res.active_base_url.clone(),
                    checked_at: Instant::now(),
                },
            );
        }
        {
            let mut store = servers.write().await;
            store.update_active_route(&profile_id, &res.active_route, &res.active_base_url);
        }
        let mut set = inflight.write().await;
        set.remove(&profile_id);
    });
}

async fn resolve_proxy_route(state: &ProxyState, profile: &ServerProfile) -> (String, String) {
    let sec_url = profile.secondary_base_url.as_deref().unwrap_or("");
    if sec_url.is_empty() {
        return ("primary".to_string(), profile.base_url.clone());
    }
    if profile.route_preference == "primary"
        || (!profile.auto_failover && profile.route_preference != "secondary")
    {
        return ("primary".to_string(), profile.base_url.clone());
    }
    if profile.route_preference == "secondary" {
        return ("secondary".to_string(), sec_url.to_string());
    }
    let cached_opt = {
        let cache = state.route_cache.read().await;
        cache.get(&profile.id).cloned()
    };
    if let Some(entry) = cached_opt {
        if entry.checked_at.elapsed() >= Duration::from_secs(30) {
            spawn_route_refresh(state, profile);
        }
        return (entry.route_name, entry.base_url);
    }
    if let (Some(ref ar), Some(ref ab)) = (&profile.active_route, &profile.active_base_url) {
        if !ab.is_empty() {
            spawn_route_refresh(state, profile);
            return (ar.clone(), ab.clone());
        }
    }
    let res = resolve_server_route(profile).await;
    {
        let mut cache = state.route_cache.write().await;
        cache.insert(
            profile.id.clone(),
            CachedRoute {
                route_name: res.active_route.clone(),
                base_url: res.active_base_url.clone(),
                checked_at: Instant::now(),
            },
        );
    }
    {
        let mut store = state.servers.write().await;
        store.update_active_route(&profile.id, &res.active_route, &res.active_base_url);
    }
    (res.active_route, res.active_base_url)
}

async fn build_outgoing_request(
    state: &ProxyState,
    reqwest_method: reqwest::Method,
    target_url: &str,
    _base_url: &str,
    headers: &HeaderMap,
) -> reqwest::RequestBuilder {
    let mut outgoing = state.client_for_url(target_url).request(reqwest_method, target_url);
    for (name, value) in headers.iter() {
        let lower = name.as_str().to_ascii_lowercase();
        if lower == "host" || lower == "connection" || lower == "transfer-encoding" {
            continue;
        }
        if let Ok(v) = value.to_str() {
            outgoing = outgoing.header(name.as_str(), v);
        }
    }
    outgoing
}

async fn proxy_health(State(state): State<ProxyState>) -> impl IntoResponse {
    let active = {
        let store = state.servers.read().await;
        store.get_active()
    };
    let cached = if let Some(ref srv) = active {
        let cache = state.route_cache.read().await;
        cache.get(&srv.id).cloned()
    } else {
        None
    };
    let active_route = cached
        .as_ref()
        .map(|c| c.route_name.clone())
        .or_else(|| active.as_ref().and_then(|s| s.active_route.clone()))
        .unwrap_or_else(|| "primary".to_string());
    let active_base_url = cached
        .as_ref()
        .map(|c| c.base_url.clone())
        .or_else(|| active.as_ref().and_then(|s| s.active_base_url.clone()))
        .or_else(|| active.as_ref().map(|s| s.base_url.clone()));

    Json(json!({
        "ok": true,
        "proxy_port": state.proxy_port,
        "active_server_id": active.as_ref().map(|s| s.id.clone()),
        "active_route": active_route,
        "active_base_url": active_base_url,
        "primary_base_url": active.as_ref().map(|s| s.base_url.clone()),
        "secondary_base_url": active.as_ref().and_then(|s| s.secondary_base_url.clone()),
        "auto_failover": active.as_ref().map(|s| s.auto_failover).unwrap_or(true),
        "route_preference": active.as_ref().map(|s| s.route_preference.clone()).unwrap_or_else(|| "auto".to_string()),
    }))
}

async fn forward_to_active_server(
    State(state): State<ProxyState>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
    req: Request<Body>,
) -> Response {
    let active_profile = {
        let store = state.servers.read().await;
        match store.get_active() {
            Some(s) => s,
            None => {
                return (
                    StatusCode::SERVICE_UNAVAILABLE,
                    Json(json!({
                        "detail": "No active MyServer backend configured. Complete the Setup Wizard first."
                    })),
                )
                    .into_response();
            }
        }
    };

    let (chosen_route, base_url) = resolve_proxy_route(&state, &active_profile).await;

    let path_and_query = uri
        .path_and_query()
        .map(|pq| pq.as_str())
        .unwrap_or("/");
    let target_url = format!("{}{}", base_url.trim_end_matches('/'), path_and_query);

    let reqwest_method = match reqwest::Method::from_bytes(method.as_str().as_bytes()) {
        Ok(m) => m,
        Err(_) => {
            return (StatusCode::BAD_REQUEST, "Unsupported HTTP method").into_response();
        }
    };

    let is_idempotent = method == Method::GET || method == Method::HEAD;
    let mut outgoing =
        build_outgoing_request(&state, reqwest_method.clone(), &target_url, &base_url, &headers)
            .await;

    if !is_idempotent {
        let req_stream = req.into_body().into_data_stream();
        outgoing = outgoing.body(reqwest::Body::wrap_stream(req_stream));
    }

    let mut effective_route = chosen_route.clone();
    let upstream = match outgoing.send().await {
        Ok(r) => r,
        Err(primary_err) => {
            let alt_route_opt: Option<(&str, String)> =
                if active_profile.auto_failover && active_profile.route_preference == "auto" {
                    if let Some(ref sec) = active_profile.secondary_base_url {
                        if chosen_route == "primary" {
                            Some(("secondary", sec.clone()))
                        } else {
                            Some(("primary", active_profile.base_url.clone()))
                        }
                    } else {
                        None
                    }
                } else {
                    None
                };

            if let Some((alt_name, alt_base)) = alt_route_opt {
                {
                    let mut cache = state.route_cache.write().await;
                    cache.insert(
                        active_profile.id.clone(),
                        CachedRoute {
                            route_name: alt_name.to_string(),
                            base_url: alt_base.clone(),
                            checked_at: Instant::now(),
                        },
                    );
                }
                {
                    let mut store = state.servers.write().await;
                    store.update_active_route(&active_profile.id, alt_name, &alt_base);
                }
                if is_idempotent {
                    let alt_url = format!("{}{}", alt_base.trim_end_matches('/'), path_and_query);
                    let retry_req = build_outgoing_request(
                        &state,
                        reqwest_method,
                        &alt_url,
                        &alt_base,
                        &headers,
                    )
                    .await;
                    match retry_req.send().await {
                        Ok(r) => {
                            effective_route = alt_name.to_string();
                            r
                        }
                        Err(e2) => {
                            return (
                                StatusCode::BAD_GATEWAY,
                                Json(json!({
                                    "detail": format!("Could not reach MyServer backend ({} or {}): {}", base_url, alt_base, e2)
                                })),
                            )
                                .into_response();
                        }
                    }
                } else {
                    return (
                        StatusCode::BAD_GATEWAY,
                        Json(json!({
                            "detail": format!("Could not reach MyServer backend ({}): {}", base_url, primary_err)
                        })),
                    )
                        .into_response();
                }
            } else {
                return (
                    StatusCode::BAD_GATEWAY,
                    Json(json!({
                        "detail": format!("Could not reach MyServer backend ({}): {}", base_url, primary_err)
                    })),
                )
                    .into_response();
            }
        }
    };

    let status =
        StatusCode::from_u16(upstream.status().as_u16()).unwrap_or(StatusCode::BAD_GATEWAY);
    let mut resp_builder = Response::builder().status(status);

    for (name, value) in upstream.headers().iter() {
        let lower = name.as_str().to_ascii_lowercase();
        // Strip hop-by-hop and upstream CORS/Vary headers so CorsLayer emits a single authoritative set.
        if lower == "transfer-encoding"
            || lower == "connection"
            || lower.starts_with("access-control-")
            || lower == "vary"
        {
            continue;
        }
        if let (Ok(hn), Ok(hv)) = (
            HeaderName::from_bytes(name.as_str().as_bytes()),
            HeaderValue::from_bytes(value.as_bytes()),
        ) {
            resp_builder = resp_builder.header(hn, hv);
        }
    }

    if let Ok(hv) = HeaderValue::from_str(&effective_route) {
        resp_builder = resp_builder.header(HeaderName::from_static("x-myserver-active-route"), hv);
    }

    let stream = upstream.bytes_stream();
    let body = Body::from_stream(stream);
    resp_builder
        .body(body)
        .unwrap_or_else(|_| (StatusCode::INTERNAL_SERVER_ERROR, "Proxy build error").into_response())
}

/// Starts the local loopback proxy on `127.0.0.1:0` and returns the bound port.
pub async fn start_local_proxy(
    servers: Arc<RwLock<ServerStore>>,
    route_cache: Arc<RwLock<HashMap<String, CachedRoute>>>,
) -> Result<u16, String> {
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|e| format!("Failed to bind local proxy: {}", e))?;
    let port = listener
        .local_addr()
        .map_err(|e| format!("Failed to inspect proxy address: {}", e))?
        .port();

    let strict_client = Client::builder()
        .connect_timeout(Duration::from_millis(2200))
        .pool_max_idle_per_host(8)
        .tcp_nodelay(true)
        .redirect(reqwest::redirect::Policy::none())
        .danger_accept_invalid_certs(false)
        .build()
        .map_err(|e| format!("Failed to create strict proxy HTTP client: {}", e))?;

    let lan_client = Client::builder()
        .connect_timeout(Duration::from_millis(2200))
        .pool_max_idle_per_host(8)
        .tcp_nodelay(true)
        .redirect(reqwest::redirect::Policy::none())
        .danger_accept_invalid_certs(true)
        .build()
        .map_err(|e| format!("Failed to create LAN proxy HTTP client: {}", e))?;

    let state = ProxyState {
        servers,
        route_cache,
        route_refresh_inflight: Arc::new(RwLock::new(HashSet::new())),
        strict_client,
        lan_client,
        proxy_port: port,
    };

    let cors = CorsLayer::new()
        .allow_origin(AllowOrigin::list([
            HeaderValue::from_static("http://tauri.localhost"),
            HeaderValue::from_static("https://tauri.localhost"),
            HeaderValue::from_static("tauri://localhost"),
        ]))
        .allow_credentials(true)
        .allow_methods(AllowMethods::mirror_request())
        .allow_headers(AllowHeaders::mirror_request())
        .expose_headers([HeaderName::from_static("x-myserver-active-route")]);

    let app = Router::new()
        .route("/_android/health", get(proxy_health))
        .fallback(forward_to_active_server)
        .layer(DefaultBodyLimit::disable())
        .layer(cors)
        .with_state(state);

    tokio::spawn(async move {
        if let Err(e) = axum::serve(listener, app).await {
            log::error!("Local MyServer proxy stopped: {}", e);
        }
    });

    Ok(port)
}
