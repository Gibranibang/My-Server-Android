//! Native Syncthing daemon lifecycle and REST API controller in Rust.
//!
//! On Android, runs the bundled `libsyncthing.so` binary from `nativeLibraryDir`
//! (Android 10+ W^X compliant) and communicates with its local REST API at `127.0.0.1:8384`.

use crate::android_bridge;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

const SYNCTHING_GUI_ADDR: &str = "127.0.0.1:8384";
const SYNCTHING_GUI_URL: &str = "http://127.0.0.1:8384";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncFolderStatus {
    pub id: String,
    pub label: String,
    pub path: String,
    pub folder_type: String,
    pub paused: bool,
    pub state: String,
    pub completion_pct: f64,
    pub global_files: u64,
    pub local_files: u64,
    pub global_bytes: u64,
    pub local_bytes: u64,
    pub need_bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncDeviceStatus {
    pub device_id: String,
    pub name: String,
    pub paused: bool,
    pub connected: bool,
    pub address: Option<String>,
    pub in_bytes_total: u64,
    pub out_bytes_total: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncthingState {
    pub running: bool,
    pub binary_found: bool,
    pub binary_path: Option<String>,
    pub device_id: Option<String>,
    pub version: Option<String>,
    pub gui_url: String,
    pub uptime_secs: u64,
    pub in_bps: f64,
    pub out_bps: f64,
    pub default_sync_path: String,
    pub folders: Vec<SyncFolderStatus>,
    pub devices: Vec<SyncDeviceStatus>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncFolderInput {
    pub id: Option<String>,
    pub label: String,
    pub path: String,
    pub folder_type: Option<String>,
    pub device_ids: Option<Vec<String>>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncDeviceInput {
    pub device_id: String,
    pub name: String,
    pub auto_accept_folders: Option<bool>,
}

struct SpeedSample {
    in_total: u64,
    out_total: u64,
    at: Instant,
}

pub struct SyncthingManager {
    home_dir: PathBuf,
    child: Option<Child>,
    client: Client,
    last_speed: Option<SpeedSample>,
}

impl SyncthingManager {
    pub fn new(app_data_dir: &Path) -> Self {
        let home_dir = app_data_dir.join("syncthing");
        let _ = fs::create_dir_all(&home_dir);
        let client = Client::builder()
            .timeout(Duration::from_secs(5))
            .build()
            .unwrap_or_else(|_| Client::new());

        Self {
            home_dir,
            child: None,
            client,
            last_speed: None,
        }
    }

    pub fn resolve_binary_path(&self) -> Option<PathBuf> {
        if let Some(native_dir) = android_bridge::resolve_native_lib_dir() {
            let candidate = native_dir.join("libsyncthing.so");
            if candidate.exists() {
                return Some(candidate);
            }
        }
        if let Ok(explicit) = std::env::var("MYSERVER_SYNCTHING_BIN") {
            let p = PathBuf::from(explicit);
            if p.exists() {
                return Some(p);
            }
        }
        for candidate in [
            PathBuf::from("/usr/bin/syncthing"),
            PathBuf::from("/usr/local/bin/syncthing"),
        ] {
            if candidate.exists() {
                return Some(candidate);
            }
        }
        None
    }

    fn read_api_key(&self) -> Option<String> {
        let cfg = self.home_dir.join("config.xml");
        let content = fs::read_to_string(cfg).ok()?;
        extract_xml_tag(&content, "apikey")
    }

    pub fn start_daemon(&mut self) -> Result<(), String> {
        if let Some(ref mut child) = self.child {
            if matches!(child.try_wait(), Ok(None)) {
                return Ok(());
            }
        }

        let bin = self.resolve_binary_path().ok_or_else(|| {
            "Native Syncthing binary (libsyncthing.so) not found. Run scripts/fetch-syncthing-android.sh before building the APK.".to_string()
        })?;

        let child = Command::new(&bin)
            .env("STNORESTART", "1")
            .arg("serve")
            .arg("--no-browser")
            .arg("--no-upgrade")
            .arg(format!("--home={}", self.home_dir.display()))
            .arg(format!("--gui-address={}", SYNCTHING_GUI_ADDR))
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|e| format!("Failed to start Syncthing daemon: {}", e))?;

        self.child = Some(child);
        Ok(())
    }

    pub fn stop_daemon(&mut self) -> Result<(), String> {
        if let Some(mut child) = self.child.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
        self.last_speed = None;
        Ok(())
    }

    pub fn restart_daemon(&mut self) -> Result<(), String> {
        self.stop_daemon()?;
        self.start_daemon()
    }

    pub async fn get_state(&mut self) -> SyncthingState {
        let binary_path = self.resolve_binary_path();
        let binary_found = binary_path.is_some();
        let default_sync_path = android_bridge::default_sync_root_path();

        let api_key = match self.read_api_key() {
            Some(k) => k,
            None => {
                return SyncthingState {
                    running: false,
                    binary_found,
                    binary_path: binary_path.map(|p| p.display().to_string()),
                    device_id: None,
                    version: None,
                    gui_url: SYNCTHING_GUI_URL.to_string(),
                    uptime_secs: 0,
                    in_bps: 0.0,
                    out_bps: 0.0,
                    default_sync_path,
                    folders: vec![],
                    devices: vec![],
                    error: if binary_found {
                        None
                    } else {
                        Some("Native Syncthing binary not installed yet.".to_string())
                    },
                };
            }
        };

        let status_res = self
            .client
            .get(format!("{}/rest/system/status", SYNCTHING_GUI_URL))
            .header("X-API-Key", &api_key)
            .send()
            .await;

        let status_json = match status_res {
            Ok(r) if r.status().is_success() => r.json::<serde_json::Value>().await.unwrap_or_default(),
            _ => {
                return SyncthingState {
                    running: false,
                    binary_found,
                    binary_path: binary_path.map(|p| p.display().to_string()),
                    device_id: None,
                    version: None,
                    gui_url: SYNCTHING_GUI_URL.to_string(),
                    uptime_secs: 0,
                    in_bps: 0.0,
                    out_bps: 0.0,
                    default_sync_path,
                    folders: vec![],
                    devices: vec![],
                    error: None,
                };
            }
        };

        let device_id = status_json
            .get("myID")
            .and_then(|v| v.as_str())
            .map(|s| s.to_string());
        let uptime_secs = status_json
            .get("uptime")
            .and_then(|v| v.as_u64())
            .unwrap_or(0);

        let version = self
            .client
            .get(format!("{}/rest/system/version", SYNCTHING_GUI_URL))
            .header("X-API-Key", &api_key)
            .send()
            .await
            .ok()
            .and_then(|r| if r.status().is_success() { Some(r) } else { None });
        let version_str = match version {
            Some(r) => r
                .json::<serde_json::Value>()
                .await
                .ok()
                .and_then(|v| v.get("version").and_then(|s| s.as_str()).map(|s| s.to_string())),
            None => None,
        };

        let connections_json = match self
            .client
            .get(format!("{}/rest/system/connections", SYNCTHING_GUI_URL))
            .header("X-API-Key", &api_key)
            .send()
            .await
        {
            Ok(r) if r.status().is_success() => r.json::<serde_json::Value>().await.unwrap_or_default(),
            _ => serde_json::Value::Null,
        };

        let total_in = connections_json
            .pointer("/total/inBytesTotal")
            .and_then(|v| v.as_u64())
            .unwrap_or(0);
        let total_out = connections_json
            .pointer("/total/outBytesTotal")
            .and_then(|v| v.as_u64())
            .unwrap_or(0);

        let (in_bps, out_bps) = compute_speed_bps(&mut self.last_speed, total_in, total_out);

        let config_json = match self
            .client
            .get(format!("{}/rest/config", SYNCTHING_GUI_URL))
            .header("X-API-Key", &api_key)
            .send()
            .await
        {
            Ok(r) if r.status().is_success() => r.json::<serde_json::Value>().await.unwrap_or_default(),
            _ => serde_json::Value::Null,
        };

        let mut folders = Vec::new();
        if let Some(arr) = config_json.get("folders").and_then(|v| v.as_array()) {
            for f in arr {
                let id = f.get("id").and_then(|v| v.as_str()).unwrap_or("").to_string();
                let label = f
                    .get("label")
                    .and_then(|v| v.as_str())
                    .filter(|s| !s.is_empty())
                    .unwrap_or(&id)
                    .to_string();
                let path = f.get("path").and_then(|v| v.as_str()).unwrap_or("").to_string();
                let folder_type = f
                    .get("type")
                    .and_then(|v| v.as_str())
                    .unwrap_or("sendreceive")
                    .to_string();
                let paused = f.get("paused").and_then(|v| v.as_bool()).unwrap_or(false);

                let db_json = match self
                    .client
                    .get(format!("{}/rest/db/status?folder={}", SYNCTHING_GUI_URL, id))
                    .header("X-API-Key", &api_key)
                    .send()
                    .await
                {
                    Ok(r) if r.status().is_success() => {
                        r.json::<serde_json::Value>().await.unwrap_or_default()
                    }
                    _ => serde_json::Value::Null,
                };

                let global_bytes = db_json.get("globalBytes").and_then(|v| v.as_u64()).unwrap_or(0);
                let local_bytes = db_json.get("localBytes").and_then(|v| v.as_u64()).unwrap_or(0);
                let need_bytes = db_json.get("needBytes").and_then(|v| v.as_u64()).unwrap_or(0);
                let completion_pct = if global_bytes == 0 {
                    100.0
                } else {
                    (((global_bytes.saturating_sub(need_bytes)) as f64 / global_bytes as f64) * 100.0)
                        .clamp(0.0, 100.0)
                };

                folders.push(SyncFolderStatus {
                    id,
                    label,
                    path,
                    folder_type,
                    paused,
                    state: if paused {
                        "paused".to_string()
                    } else {
                        db_json
                            .get("state")
                            .and_then(|v| v.as_str())
                            .unwrap_or("idle")
                            .to_string()
                    },
                    completion_pct,
                    global_files: db_json.get("globalFiles").and_then(|v| v.as_u64()).unwrap_or(0),
                    local_files: db_json.get("localFiles").and_then(|v| v.as_u64()).unwrap_or(0),
                    global_bytes,
                    local_bytes,
                    need_bytes,
                });
            }
        }

        let mut devices = Vec::new();
        if let Some(arr) = config_json.get("devices").and_then(|v| v.as_array()) {
            for d in arr {
                let did = d
                    .get("deviceID")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string();
                if Some(did.as_str()) == device_id.as_deref() {
                    continue;
                }
                let conn = connections_json.get("connections").and_then(|c| c.get(&did));
                devices.push(SyncDeviceStatus {
                    device_id: did.clone(),
                    name: d
                        .get("name")
                        .and_then(|v| v.as_str())
                        .filter(|s| !s.is_empty())
                        .unwrap_or(&did)
                        .to_string(),
                    paused: d.get("paused").and_then(|v| v.as_bool()).unwrap_or(false),
                    connected: conn
                        .and_then(|c| c.get("connected"))
                        .and_then(|v| v.as_bool())
                        .unwrap_or(false),
                    address: conn
                        .and_then(|c| c.get("address"))
                        .and_then(|v| v.as_str())
                        .map(|s| s.to_string()),
                    in_bytes_total: conn
                        .and_then(|c| c.get("inBytesTotal"))
                        .and_then(|v| v.as_u64())
                        .unwrap_or(0),
                    out_bytes_total: conn
                        .and_then(|c| c.get("outBytesTotal"))
                        .and_then(|v| v.as_u64())
                        .unwrap_or(0),
                });
            }
        }

        SyncthingState {
            running: true,
            binary_found,
            binary_path: binary_path.map(|p| p.display().to_string()),
            device_id,
            version: version_str,
            gui_url: SYNCTHING_GUI_URL.to_string(),
            uptime_secs,
            in_bps,
            out_bps,
            default_sync_path,
            folders,
            devices,
            error: None,
        }
    }

    pub async fn add_folder(&self, input: SyncFolderInput) -> Result<(), String> {
        let api_key = self
            .read_api_key()
            .ok_or_else(|| "Syncthing daemon is not initialized yet.".to_string())?;
        let folder_id = input
            .id
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| {
                input
                    .label
                    .to_lowercase()
                    .chars()
                    .map(|c| if c.is_ascii_alphanumeric() { c } else { '-' })
                    .collect()
            });

        let devices: Vec<serde_json::Value> = input
            .device_ids
            .unwrap_or_default()
            .into_iter()
            .map(|id| serde_json::json!({ "deviceID": id }))
            .collect();

        let body = serde_json::json!({
            "id": folder_id,
            "label": input.label,
            "path": input.path,
            "type": input.folder_type.unwrap_or_else(|| "sendreceive".to_string()),
            "devices": devices,
            "fsWatcherEnabled": true,
            "rescanIntervalS": 3600
        });

        let res = self
            .client
            .post(format!("{}/rest/config/folders", SYNCTHING_GUI_URL))
            .header("X-API-Key", &api_key)
            .json(&body)
            .send()
            .await
            .map_err(|e| format!("Failed to add folder: {}", e))?;

        if !res.status().is_success() {
            return Err(format!("Syncthing rejected folder (HTTP {})", res.status().as_u16()));
        }
        Ok(())
    }

    pub async fn remove_folder(&self, folder_id: &str) -> Result<(), String> {
        let api_key = self
            .read_api_key()
            .ok_or_else(|| "Syncthing daemon is not initialized yet.".to_string())?;
        let res = self
            .client
            .delete(format!("{}/rest/config/folders/{}", SYNCTHING_GUI_URL, folder_id))
            .header("X-API-Key", &api_key)
            .send()
            .await
            .map_err(|e| format!("Failed to remove folder: {}", e))?;
        if !res.status().is_success() {
            return Err(format!("Syncthing returned HTTP {}", res.status().as_u16()));
        }
        Ok(())
    }

    pub async fn toggle_folder_pause(&self, folder_id: &str, paused: bool) -> Result<(), String> {
        let api_key = self
            .read_api_key()
            .ok_or_else(|| "Syncthing daemon is not initialized yet.".to_string())?;
        let res = self
            .client
            .patch(format!("{}/rest/config/folders/{}", SYNCTHING_GUI_URL, folder_id))
            .header("X-API-Key", &api_key)
            .json(&serde_json::json!({ "paused": paused }))
            .send()
            .await
            .map_err(|e| format!("Failed to update folder pause state: {}", e))?;
        if !res.status().is_success() {
            return Err(format!("Syncthing returned HTTP {}", res.status().as_u16()));
        }
        Ok(())
    }

    pub async fn rescan_folder(&self, folder_id: &str) -> Result<(), String> {
        let api_key = self
            .read_api_key()
            .ok_or_else(|| "Syncthing daemon is not initialized yet.".to_string())?;
        let res = self
            .client
            .post(format!("{}/rest/db/scan?folder={}", SYNCTHING_GUI_URL, folder_id))
            .header("X-API-Key", &api_key)
            .send()
            .await
            .map_err(|e| format!("Failed to rescan folder: {}", e))?;
        if !res.status().is_success() {
            return Err(format!("Syncthing returned HTTP {}", res.status().as_u16()));
        }
        Ok(())
    }

    pub async fn add_device(&self, input: SyncDeviceInput) -> Result<(), String> {
        let api_key = self
            .read_api_key()
            .ok_or_else(|| "Syncthing daemon is not initialized yet.".to_string())?;
        let body = serde_json::json!({
            "deviceID": input.device_id.trim(),
            "name": input.name.trim(),
            "addresses": ["dynamic"],
            "autoAcceptFolders": input.auto_accept_folders.unwrap_or(false)
        });
        let res = self
            .client
            .post(format!("{}/rest/config/devices", SYNCTHING_GUI_URL))
            .header("X-API-Key", &api_key)
            .json(&body)
            .send()
            .await
            .map_err(|e| format!("Failed to add device: {}", e))?;
        if !res.status().is_success() {
            return Err(format!("Syncthing rejected device (HTTP {})", res.status().as_u16()));
        }
        Ok(())
    }

    pub async fn remove_device(&self, device_id: &str) -> Result<(), String> {
        let api_key = self
            .read_api_key()
            .ok_or_else(|| "Syncthing daemon is not initialized yet.".to_string())?;
        let res = self
            .client
            .delete(format!("{}/rest/config/devices/{}", SYNCTHING_GUI_URL, device_id))
            .header("X-API-Key", &api_key)
            .send()
            .await
            .map_err(|e| format!("Failed to remove device: {}", e))?;
        if !res.status().is_success() {
            return Err(format!("Syncthing returned HTTP {}", res.status().as_u16()));
        }
        Ok(())
    }

    pub async fn toggle_device_pause(&self, device_id: &str, paused: bool) -> Result<(), String> {
        let api_key = self
            .read_api_key()
            .ok_or_else(|| "Syncthing daemon is not initialized yet.".to_string())?;
        let res = self
            .client
            .patch(format!("{}/rest/config/devices/{}", SYNCTHING_GUI_URL, device_id))
            .header("X-API-Key", &api_key)
            .json(&serde_json::json!({ "paused": paused }))
            .send()
            .await
            .map_err(|e| format!("Failed to update device pause state: {}", e))?;
        if !res.status().is_success() {
            return Err(format!("Syncthing returned HTTP {}", res.status().as_u16()));
        }
        Ok(())
    }
}

fn extract_xml_tag(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{}>", tag);
    let close = format!("</{}>", tag);
    let start = xml.find(&open)? + open.len();
    let end = xml[start..].find(&close)? + start;
    let value = xml[start..end].trim();
    if value.is_empty() {
        None
    } else {
        Some(value.to_string())
    }
}

fn compute_speed_bps(last: &mut Option<SpeedSample>, in_total: u64, out_total: u64) -> (f64, f64) {
    let now = Instant::now();
    let result = if let Some(prev) = last.as_ref() {
        let dt = now.duration_since(prev.at).as_secs_f64();
        if dt > 0.05 {
            let in_rate = in_total.saturating_sub(prev.in_total) as f64 / dt;
            let out_rate = out_total.saturating_sub(prev.out_total) as f64 / dt;
            (in_rate, out_rate)
        } else {
            (0.0, 0.0)
        }
    } else {
        (0.0, 0.0)
    };
    *last = Some(SpeedSample {
        in_total,
        out_total,
        at: now,
    });
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_apikey_from_syncthing_xml() {
        let sample = "<configuration><gui><apikey>abc123XYZ</apikey></gui></configuration>";
        assert_eq!(extract_xml_tag(sample, "apikey"), Some("abc123XYZ".to_string()));
        assert_eq!(extract_xml_tag(sample, "missing"), None);
    }
}
