//! MyServer Android (Tauri v2 Rust Core) entrypoint and IPC commands.

mod android_bridge;
mod easytier;
mod proxy;
mod servers;
mod syncthing;

use easytier::{EasyTierManager, EasyTierStartInput, EasyTierState};

use proxy::CachedRoute;
use serde::Serialize;
use servers::{
    probe_server_connection, resolve_server_route, ConnectionTestInput, ConnectionTestResult,
    RouteResolutionResult, SaveServerInput, ServerProfile, ServerStore, ServerStoreData,
};
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Instant;
use syncthing::{
    SyncDeviceInput, SyncFolderInput, SyncthingManager, SyncthingOptions, SyncthingState,
};
use tauri::{Manager, State};
use tokio::sync::{Mutex, RwLock};

pub struct AppState {
    pub servers: Arc<RwLock<ServerStore>>,
    pub syncthing: Arc<Mutex<SyncthingManager>>,
    pub easytier: Arc<Mutex<EasyTierManager>>,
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
        cache.insert(
            res.server_id.clone(),
            CachedRoute {
                route_name: res.active_route.clone(),
                base_url: res.active_base_url.clone(),
                checked_at: Instant::now(),
            },
        );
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
async fn syncthing_get_state(state: State<'_, AppState>) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_start(state: State<'_, AppState>) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.start_daemon().await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_stop(state: State<'_, AppState>) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.stop_daemon()?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_restart(state: State<'_, AppState>) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.restart_daemon().await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_rescan_all(state: State<'_, AppState>) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.rescan_all().await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_pause_all(state: State<'_, AppState>, paused: bool) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.set_all_paused(paused).await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_update_options(
    state: State<'_, AppState>,
    options: SyncthingOptions,
) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.update_options(options).await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_add_folder(
    state: State<'_, AppState>,
    input: SyncFolderInput,
) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.add_folder(input).await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_update_folder(
    state: State<'_, AppState>,
    input: SyncFolderInput,
) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.update_folder(input).await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_test_remote_server(
    state: State<'_, AppState>,
    url: String,
    api_key: String,
) -> Result<serde_json::Value, String> {
    let mgr = state.syncthing.lock().await;
    mgr.test_remote_server(&url, &api_key).await
}

#[tauri::command]
async fn easytier_get_state(state: State<'_, AppState>) -> Result<EasyTierState, String> {
    let mut mgr = state.easytier.lock().await;
    Ok(mgr.get_state())
}

#[tauri::command]
async fn easytier_start(
    state: State<'_, AppState>,
    input: EasyTierStartInput,
) -> Result<EasyTierState, String> {
    let mut mgr = state.easytier.lock().await;
    mgr.start(input)?;
    Ok(mgr.get_state())
}

#[tauri::command]
async fn easytier_stop(state: State<'_, AppState>) -> Result<EasyTierState, String> {
    let mut mgr = state.easytier.lock().await;
    mgr.stop()?;
    Ok(mgr.get_state())
}

#[tauri::command]
async fn syncthing_remove_folder(
    state: State<'_, AppState>,
    folder_id: String,
) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.remove_folder(&folder_id).await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_toggle_folder_pause(
    state: State<'_, AppState>,
    folder_id: String,
    paused: bool,
) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.toggle_folder_pause(&folder_id, paused).await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_rescan_folder(
    state: State<'_, AppState>,
    folder_id: String,
) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.rescan_folder(&folder_id).await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_add_device(
    state: State<'_, AppState>,
    input: SyncDeviceInput,
) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.add_device(input).await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_remove_device(
    state: State<'_, AppState>,
    device_id: String,
) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.remove_device(&device_id).await?;
    Ok(mgr.get_state().await)
}

#[tauri::command]
async fn syncthing_toggle_device_pause(
    state: State<'_, AppState>,
    device_id: String,
    paused: bool,
) -> Result<SyncthingState, String> {
    let mut mgr = state.syncthing.lock().await;
    mgr.toggle_device_pause(&device_id, paused).await?;
    Ok(mgr.get_state().await)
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
            let syncthing = Arc::new(Mutex::new(SyncthingManager::new(&data_dir)));
            let easytier = Arc::new(Mutex::new(EasyTierManager::new(&data_dir)));
            let route_cache = Arc::new(RwLock::new(HashMap::new()));

            let proxy_port = tauri::async_runtime::block_on(proxy::start_local_proxy(
                Arc::clone(&servers),
                Arc::clone(&easytier),
                Arc::clone(&route_cache),
            ))
            .expect("Failed to start local MyServer proxy");

            app.manage(AppState {
                servers,
                syncthing,
                easytier,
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
            syncthing_get_state,
            syncthing_start,
            syncthing_stop,
            syncthing_restart,
            syncthing_rescan_all,
            syncthing_pause_all,
            syncthing_update_options,
            syncthing_add_folder,
            syncthing_update_folder,
            syncthing_test_remote_server,
            syncthing_remove_folder,
            easytier_get_state,
            easytier_start,
            easytier_stop,
            syncthing_toggle_folder_pause,
            syncthing_rescan_folder,
            syncthing_add_device,
            syncthing_remove_device,
            syncthing_toggle_device_pause,
        ])
        .run(tauri::generate_context!())
        .expect("error while running MyServer Android");
}
