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
        ])
        .run(tauri::generate_context!())
        .expect("error while running MyServer Android");
}
