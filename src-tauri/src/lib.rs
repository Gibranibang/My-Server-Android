//! MyServer Android (Tauri v2 Rust Core) entrypoint and IPC commands.

mod android_bridge;
mod proxy;
mod screen_stream;
mod servers;

use proxy::CachedRoute;
use serde::Serialize;
use servers::{
    probe_server_connection, resolve_server_route, ConnectionTestInput, ConnectionTestResult,
    RouteResolutionResult, SaveServerInput, ServerProfile, ServerStore, ServerStoreData,
};
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Instant;
use tauri::{Manager, State};
use tokio::sync::RwLock;

pub struct AppState {
    pub servers: Arc<RwLock<ServerStore>>,
    pub route_cache: Arc<RwLock<HashMap<String, CachedRoute>>>,
    pub proxy_port: u16,
}

#[derive(Debug, Serialize)]
pub struct AppBootstrapPayload {
    pub proxy_base_url: String,
    pub platform: String,
    pub active_server_id: Option<String>,
    pub servers: Vec<ServerProfile>,
}

#[tauri::command]
async fn get_app_bootstrap(state: State<'_, AppState>) -> Result<AppBootstrapPayload, String> {
    let store = state.servers.read().await;
    let snap = store.snapshot();
    Ok(AppBootstrapPayload {
        proxy_base_url: format!("http://127.0.0.1:{}", state.proxy_port),
        platform: android_bridge::current_platform().to_string(),
        active_server_id: snap.active_server_id,
        servers: snap.servers,
    })
}

#[tauri::command]
async fn list_servers(state: State<'_, AppState>) -> Result<ServerStoreData, String> {
    let store = state.servers.read().await;
    Ok(store.snapshot())
}

#[tauri::command]
async fn test_server_connection(input: ConnectionTestInput) -> Result<ConnectionTestResult, String> {
    Ok(probe_server_connection(input).await)
}

#[tauri::command]
async fn save_server(
    state: State<'_, AppState>,
    input: SaveServerInput,
) -> Result<ServerProfile, String> {
    let profile = {
        let mut store = state.servers.write().await;
        store.save_server(input)?
    };
    {
        let mut cache = state.route_cache.write().await;
        cache.remove(&profile.id);
    }
    Ok(profile)
}

#[tauri::command]
async fn set_active_server(
    state: State<'_, AppState>,
    server_id: String,
) -> Result<ServerProfile, String> {
    let profile = {
        let mut store = state.servers.write().await;
        store.set_active(&server_id)?
    };
    {
        let mut cache = state.route_cache.write().await;
        cache.remove(&profile.id);
    }
    Ok(profile)
}

#[tauri::command]
async fn delete_server(
    state: State<'_, AppState>,
    server_id: String,
) -> Result<ServerStoreData, String> {
    let data = {
        let mut store = state.servers.write().await;
        store.delete_server(&server_id)?
    };
    {
        let mut cache = state.route_cache.write().await;
        cache.remove(&server_id);
    }
    Ok(data)
}

#[tauri::command]
async fn resolve_active_server_route(
    state: State<'_, AppState>,
) -> Result<RouteResolutionResult, String> {
    let active = {
        let store = state.servers.read().await;
        store
            .get_active()
            .ok_or_else(|| "No server configured.".to_string())?
    };
    let res = resolve_server_route(&active).await;
    {
        let mut cache = state.route_cache.write().await;
        if res.primary_ok || res.secondary_ok {
            cache.insert(
                res.server_id.clone(),
                CachedRoute {
                    route_name: res.active_route.clone(),
                    base_url: res.active_base_url.clone(),
                    checked_at: Instant::now(),
                },
            );
        } else {
            cache.remove(&res.server_id);
        }
    }
    {
        let mut store = state.servers.write().await;
        store.update_active_route(&res.server_id, &res.active_route, &res.active_base_url);
    }
    Ok(res)
}

#[tauri::command]
async fn set_server_route_preference(
    state: State<'_, AppState>,
    server_id: String,
    route_preference: String,
) -> Result<ServerProfile, String> {
    let updated = {
        let mut store = state.servers.write().await;
        store.set_route_preference(&server_id, &route_preference)?
    };
    {
        let mut cache = state.route_cache.write().await;
        cache.remove(&updated.id);
    }
    Ok(updated)
}

#[tauri::command]
async fn screen_stream_client_status() -> Result<screen_stream::ClientSessionSnapshot, String> {
    Ok(screen_stream::get_state_snapshot())
}

#[tauri::command]
async fn screen_stream_notify_network_change(
    local_ips: Vec<String>,
    reason: Option<String>,
) -> Result<bool, String> {
    Ok(screen_stream::notify_network_changed(
        local_ips,
        reason.unwrap_or_else(|| "network_change".to_string()),
    ))
}

#[tauri::command]
async fn check_android_app_update() -> Result<serde_json::Value, String> {
    let manifest_url = "https://github.com/Gibranibang/My-Server-Android/releases/latest/download/android_manifest.json";
    let latest_url = "https://github.com/Gibranibang/My-Server-Android/releases/latest";
    let api_url = "https://api.github.com/repos/Gibranibang/My-Server-Android/releases/latest";

    let client = reqwest::Client::builder()
        .user_agent("MyServer-Android-Updater")
        .timeout(std::time::Duration::from_secs(12))
        .build()
        .map_err(|e| format!("HTTP client error: {e}"))?;

    // 1) Preferred: rate-limit-free release manifest on github.com
    if let Ok(resp) = client.get(manifest_url).send().await {
        if resp.status().is_success() {
            if let Ok(val) = resp.json::<serde_json::Value>().await {
                let raw_sha = val
                    .get("sha256")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim();
                let raw_ver = val
                    .get("version")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim();
                let raw_tag = val
                    .get("tag")
                    .or_else(|| val.get("tag_name"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim();
                let tag = if !raw_tag.is_empty() {
                    raw_tag.to_string()
                } else if !raw_ver.is_empty() {
                    format!("v{}", raw_ver.trim_start_matches('v'))
                } else {
                    String::new()
                };
                let ver = if !raw_ver.is_empty() {
                    raw_ver.trim_start_matches('v').to_string()
                } else {
                    tag.trim_start_matches('v').to_string()
                };
                if !tag.is_empty() && !raw_sha.is_empty() {
                    let apk_name = val
                        .get("apk_name")
                        .and_then(|v| v.as_str())
                        .filter(|s| !s.trim().is_empty())
                        .map(|s| s.to_string())
                        .unwrap_or_else(|| format!("MyServer-Android-{tag}-aarch64.apk"));
                    let download_url = val
                        .get("download_url")
                        .and_then(|v| v.as_str())
                        .filter(|s| !s.trim().is_empty())
                        .map(|s| s.to_string())
                        .unwrap_or_else(|| {
                            format!(
                                "https://github.com/Gibranibang/My-Server-Android/releases/download/{tag}/{apk_name}"
                            )
                        });
                    let html_url = val
                        .get("html_url")
                        .and_then(|v| v.as_str())
                        .filter(|s| !s.trim().is_empty())
                        .map(|s| s.to_string())
                        .unwrap_or_else(|| {
                            format!(
                                "https://github.com/Gibranibang/My-Server-Android/releases/tag/{tag}"
                            )
                        });
                    let sha256 = val
                        .get("sha256")
                        .and_then(|v| v.as_str())
                        .unwrap_or("")
                        .to_string();
                    let notes = val
                        .get("notes")
                        .and_then(|v| v.as_str())
                        .unwrap_or("")
                        .to_string();
                    return Ok(serde_json::json!({
                        "ok": true,
                        "source": "manifest",
                        "tag_name": tag,
                        "version": ver,
                        "apk_name": apk_name,
                        "download_url": download_url,
                        "sha256": sha256,
                        "html_url": html_url,
                        "notes": notes
                    }));
                }
            }
        }
    }

    // 2) Fallback: rate-limit-free redirect header from github.com/releases/latest
    if let Ok(no_redir) = reqwest::Client::builder()
        .user_agent("MyServer-Android-Updater")
        .timeout(std::time::Duration::from_secs(12))
        .redirect(reqwest::redirect::Policy::none())
        .build()
    {
        if let Ok(resp) = no_redir.get(latest_url).send().await {
            if resp.status().is_redirection() {
                if let Some(loc) = resp.headers().get(reqwest::header::LOCATION) {
                    if let Ok(loc_str) = loc.to_str() {
                        if let Some(tag_raw) = loc_str.rsplit("/tag/").next() {
                            let tag = tag_raw
                                .split(['?', '#'])
                                .next()
                                .unwrap_or("")
                                .trim()
                                .to_string();
                            if !tag.is_empty() && tag != loc_str {
                                let ver = tag.trim_start_matches('v').to_string();
                                let apk_name = format!("MyServer-Android-v{ver}-aarch64.apk");
                                let download_url = format!(
                                    "https://github.com/Gibranibang/My-Server-Android/releases/download/{tag}/{apk_name}"
                                );
                                let html_url = format!(
                                    "https://github.com/Gibranibang/My-Server-Android/releases/tag/{tag}"
                                );
                                // Fetch tag-scoped manifest to recover the real SHA-256 checksum
                                let mut sha256 = String::new();
                                let tag_manifest_url = format!(
                                    "https://github.com/Gibranibang/My-Server-Android/releases/download/{tag}/android_manifest.json"
                                );
                                if let Ok(mresp) = client.get(&tag_manifest_url).send().await {
                                    if mresp.status().is_success() {
                                        if let Ok(mval) = mresp.json::<serde_json::Value>().await {
                                            sha256 = mval
                                                .get("sha256")
                                                .and_then(|v| v.as_str())
                                                .unwrap_or("")
                                                .trim()
                                                .to_string();
                                        }
                                    }
                                }
                                if !sha256.is_empty() {
                                    return Ok(serde_json::json!({
                                        "ok": true,
                                        "source": "redirect_manifest",
                                        "tag_name": tag,
                                        "version": ver,
                                        "apk_name": apk_name,
                                        "download_url": download_url,
                                        "sha256": sha256,
                                        "html_url": html_url,
                                        "notes": ""
                                    }));
                                }
                                // Fall through to API fallback so SHA-256 digest is populated
                            }
                        }
                    }
                }
            }
        }
    }

    // 3) Last fallback: GitHub REST API
    let resp = client
        .get(api_url)
        .header(reqwest::header::ACCEPT, "application/vnd.github+json")
        .send()
        .await
        .map_err(|e| format!("Network error checking updates: {e}"))?;
    let status = resp.status();
    if status.as_u16() == 403 || status.as_u16() == 429 {
        return Err("GitHub API rate limit exceeded. Try again shortly.".to_string());
    }
    if !status.is_success() {
        return Err(format!("HTTP {}", status.as_u16()));
    }
    let rel: serde_json::Value = resp
        .json()
        .await
        .map_err(|e| format!("Invalid update response: {e}"))?;
    let tag = rel
        .get("tag_name")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    let ver = tag.trim_start_matches('v').to_string();
    let html_url = rel
        .get("html_url")
        .and_then(|v| v.as_str())
        .unwrap_or("https://github.com/Gibranibang/My-Server-Android/releases/latest")
        .to_string();
    let notes = rel
        .get("body")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let mut apk_name = format!("MyServer-Android-{tag}.apk");
    let mut download_url = html_url.clone();
    let mut sha256 = String::new();
    if let Some(assets) = rel.get("assets").and_then(|v| v.as_array()) {
        for a in assets {
            let name = a.get("name").and_then(|v| v.as_str()).unwrap_or("");
            if name.ends_with(".apk") {
                apk_name = name.to_string();
                if let Some(u) = a.get("browser_download_url").and_then(|v| v.as_str()) {
                    download_url = u.to_string();
                }
                if let Some(d) = a.get("digest").and_then(|v| v.as_str()) {
                    sha256 = d.to_string();
                }
                break;
            }
        }
    }
    Ok(serde_json::json!({
        "ok": true,
        "source": "api",
        "tag_name": tag,
        "version": ver,
        "apk_name": apk_name,
        "download_url": download_url,
        "sha256": sha256,
        "html_url": html_url,
        "notes": notes
    }))
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_log::Builder::default().build())
        .setup(|app| {
            let data_dir = app
                .path()
                .app_data_dir()
                .unwrap_or_else(|_| std::env::temp_dir().join("myserver-android"));

            let servers = Arc::new(RwLock::new(ServerStore::load(&data_dir)));
            let route_cache = Arc::new(RwLock::new(HashMap::new()));
            screen_stream::init_runtime(Arc::clone(&servers), Arc::clone(&route_cache));

            let proxy_port = tauri::async_runtime::block_on(proxy::start_local_proxy(
                Arc::clone(&servers),
                Arc::clone(&route_cache),
            ))
            .expect("Failed to start local MyServer proxy");

            app.manage(AppState {
                servers,
                route_cache,
                proxy_port,
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_app_bootstrap,
            list_servers,
            test_server_connection,
            save_server,
            set_active_server,
            delete_server,
            resolve_active_server_route,
            set_server_route_preference,
            screen_stream_client_status,
            screen_stream_notify_network_change,
            check_android_app_update,
        ])
        .run(tauri::generate_context!())
        .expect("error while running MyServer Android");
}
