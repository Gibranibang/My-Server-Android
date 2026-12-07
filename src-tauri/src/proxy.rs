//! Local loopback reverse proxy on 127.0.0.1:<ephemeral_port>.
//!
//! Streams `/api/*` and `/s/*` (including SSE streams, 16 MB speedtest uploads,
//! multi-GB chunked uploads, and media Range requests) directly to the currently
//! active MyServer Backend profile with DefaultBodyLimit disabled.

use crate::easytier::EasyTierManager;
use crate::servers::ServerStore;
use axum::body::Body;
use axum::extract::{DefaultBodyLimit, State};
use axum::http::{HeaderMap, HeaderName, HeaderValue, Method, Request, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router};
use reqwest::Client;
use serde_json::json;
use std::sync::Arc;
use tokio::net::TcpListener;
use tokio::sync::{Mutex, RwLock};
use tower_http::cors::{AllowHeaders, AllowMethods, AllowOrigin, CorsLayer};

#[derive(Clone)]
pub struct ProxyState {
    pub servers: Arc<RwLock<ServerStore>>,
    pub easytier: Arc<Mutex<EasyTierManager>>,
    pub client: Client,
    pub socks_client: Option<Client>,
    pub proxy_port: u16,
}

fn is_mesh_or_private_url(base_url: &str) -> bool {
    let lower = base_url.to_ascii_lowercase();
    lower.contains("://10.") || lower.contains("://100.") || lower.contains("://172.")
}

async fn proxy_health(State(state): State<ProxyState>) -> impl IntoResponse {
    let store = state.servers.read().await;
    let active = store.get_active();
    Json(json!({
        "ok": true,
        "proxy_port": state.proxy_port,
        "active_server_id": active.as_ref().map(|s| s.id.clone()),
        "active_base_url": active.as_ref().map(|s| s.base_url.clone()),
    }))
}

async fn forward_to_active_server(
    State(state): State<ProxyState>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
    req: Request<Body>,
) -> Response {
    let base_url = {
        let store = state.servers.read().await;
        match store.get_active() {
            Some(s) => s.base_url,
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

    let use_socks = {
        let mut et = state.easytier.lock().await;
        et.is_running() && state.socks_client.is_some() && is_mesh_or_private_url(&base_url)
    };
    let active_client = if use_socks {
        state.socks_client.as_ref().unwrap_or(&state.client)
    } else {
        &state.client
    };

    let mut outgoing = active_client.request(reqwest_method, &target_url);

    for (name, value) in headers.iter() {
        let lower = name.as_str().to_ascii_lowercase();
        if lower == "host" || lower == "connection" || lower == "transfer-encoding" {
            continue;
        }
        if let Ok(v) = value.to_str() {
            outgoing = outgoing.header(name.as_str(), v);
        }
    }

    if method != Method::GET && method != Method::HEAD {
        let req_stream = req.into_body().into_data_stream();
        outgoing = outgoing.body(reqwest::Body::wrap_stream(req_stream));
    }

    let upstream = match outgoing.send().await {
        Ok(r) => r,
        Err(e) => {
            return (
                StatusCode::BAD_GATEWAY,
                Json(json!({
                    "detail": format!("Could not reach MyServer backend ({}): {}", base_url, e)
                })),
            )
                .into_response();
        }
    };

    let status =
        StatusCode::from_u16(upstream.status().as_u16()).unwrap_or(StatusCode::BAD_GATEWAY);
    let mut resp_builder = Response::builder().status(status);

    for (name, value) in upstream.headers().iter() {
        let lower = name.as_str().to_ascii_lowercase();
        if lower == "transfer-encoding" || lower == "connection" {
            continue;
        }
        if let (Ok(hn), Ok(hv)) = (
            HeaderName::from_bytes(name.as_str().as_bytes()),
            HeaderValue::from_bytes(value.as_bytes()),
        ) {
            resp_builder = resp_builder.header(hn, hv);
        }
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
    easytier: Arc<Mutex<EasyTierManager>>,
) -> Result<u16, String> {
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|e| format!("Failed to bind local proxy: {}", e))?;
    let port = listener
        .local_addr()
        .map_err(|e| format!("Failed to inspect proxy address: {}", e))?
        .port();

    let client = Client::builder()
        .danger_accept_invalid_certs(true)
        .build()
        .map_err(|e| format!("Failed to create proxy HTTP client: {}", e))?;

    let socks_client = reqwest::Proxy::all("socks5h://127.0.0.1:10808")
        .ok()
        .and_then(|p| {
            Client::builder()
                .proxy(p)
                .danger_accept_invalid_certs(true)
                .build()
                .ok()
        });

    let state = ProxyState {
        servers,
        easytier,
        client,
        socks_client,
        proxy_port: port,
    };

    let cors = CorsLayer::new()
        .allow_origin(AllowOrigin::mirror_request())
        .allow_credentials(true)
        .allow_methods(AllowMethods::mirror_request())
        .allow_headers(AllowHeaders::mirror_request());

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
