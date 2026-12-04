//! Multi-server profile store, IP/domain URL normalizer, and live health prober.

use chrono::Utc;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use std::fs;
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};
use url::Url;
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ServerProfile {
    pub id: String,
    pub name: String,
    pub address: String,
    pub base_url: String,
    pub use_https: bool,
    pub port: Option<u16>,
    pub added_at: String,
    pub last_connected_at: Option<String>,
    pub last_version: Option<String>,
    pub last_latency_ms: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ServerStoreData {
    pub active_server_id: Option<String>,
    pub servers: Vec<ServerProfile>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SaveServerInput {
    pub id: Option<String>,
    pub name: String,
    pub address: String,
    pub use_https: Option<bool>,
    pub port: Option<u16>,
    pub set_active: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ConnectionTestInput {
    pub address: String,
    pub use_https: Option<bool>,
    pub port: Option<u16>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ConnectionTestResult {
    pub ok: bool,
    pub normalized_url: String,
    pub latency_ms: Option<u64>,
    pub server_version: Option<String>,
    pub hostname: Option<String>,
    pub needs_bootstrap: Option<bool>,
    pub error: Option<String>,
}

/// Normalizes a user-supplied IP address, hostname, or full URL into a clean base URL
/// without a trailing slash.
///
/// Rules:
/// - Explicit `http://` or `https://` scheme is preserved.
/// - Bare IPv4 / IPv6 / `localhost` defaults to `http://` and port `8080` unless overridden.
/// - Bare domain (e.g. `nas.example.com`) defaults to `https://` unless `prefer_https` is `Some(false)`.
pub fn normalize_server_url(
    raw_input: &str,
    prefer_https: Option<bool>,
    custom_port: Option<u16>,
) -> Result<(String, bool, Option<u16>), String> {
    let trimmed = raw_input.trim();
    if trimmed.is_empty() {
        return Err("Server IP or domain cannot be empty.".to_string());
    }

    let has_scheme = trimmed.starts_with("http://") || trimmed.starts_with("https://");
    let candidate = if has_scheme {
        trimmed.to_string()
    } else {
        let host_part = trimmed.split('/').next().unwrap_or(trimmed);
        let host_without_port = if host_part.starts_with('[') {
            host_part
                .split(']')
                .next()
                .unwrap_or(host_part)
                .trim_start_matches('[')
        } else {
            host_part.split(':').next().unwrap_or(host_part)
        };

        let is_ip_or_local = host_without_port.eq_ignore_ascii_case("localhost")
            || host_without_port.ends_with(".local")
            || host_without_port.parse::<IpAddr>().is_ok();

        let use_https = prefer_https.unwrap_or(!is_ip_or_local);
        let scheme = if use_https { "https" } else { "http" };
        format!("{}://{}", scheme, trimmed)
    };

    let mut parsed = Url::parse(&candidate)
        .map_err(|e| format!("Invalid server address '{}': {}", trimmed, e))?;

    if parsed.scheme() != "http" && parsed.scheme() != "https" {
        return Err("Only http:// and https:// schemes are supported.".to_string());
    }

    let host = parsed
        .host_str()
        .ok_or_else(|| "Server address must include a valid host or IP.".to_string())?
        .to_string();

    if let Some(p) = custom_port {
        parsed
            .set_port(Some(p))
            .map_err(|_| "Invalid port number.".to_string())?;
    } else if !has_scheme && parsed.port().is_none() {
        let is_ip_or_local = host.eq_ignore_ascii_case("localhost")
            || host.ends_with(".local")
            || host.parse::<IpAddr>().is_ok();
        if is_ip_or_local && parsed.scheme() == "http" {
            let _ = parsed.set_port(Some(8080));
        }
    }

    let use_https = parsed.scheme() == "https";
    let port = parsed.port();

    // Keep only scheme + authority (strip path/query/fragment)
    let mut base = format!("{}://{}", parsed.scheme(), host);
    if let Some(p) = port {
        let is_default = (use_https && p == 443) || (!use_https && p == 80);
        if !is_default {
            base.push_str(&format!(":{}", p));
        }
    }

    Ok((base, use_https, port))
}

pub struct ServerStore {
    file_path: PathBuf,
    data: ServerStoreData,
}

impl ServerStore {
    pub fn load(app_data_dir: &Path) -> Self {
        let file_path = app_data_dir.join("servers.json");
        let data = if file_path.exists() {
            fs::read_to_string(&file_path)
                .ok()
                .and_then(|s| serde_json::from_str::<ServerStoreData>(&s).ok())
                .unwrap_or_default()
        } else {
            ServerStoreData::default()
        };
        Self { file_path, data }
    }

    fn persist(&self) -> Result<(), String> {
        if let Some(parent) = self.file_path.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create config directory: {}", e))?;
        }
        let tmp_path = self.file_path.with_extension("json.tmp");
        let json = serde_json::to_string_pretty(&self.data)
            .map_err(|e| format!("Failed to serialize servers: {}", e))?;
        fs::write(&tmp_path, json).map_err(|e| format!("Failed to write servers file: {}", e))?;
        fs::rename(&tmp_path, &self.file_path)
            .map_err(|e| format!("Failed to commit servers file: {}", e))?;
        Ok(())
    }

    pub fn snapshot(&self) -> ServerStoreData {
        self.data.clone()
    }

    pub fn get_active(&self) -> Option<ServerProfile> {
        if let Some(ref active_id) = self.data.active_server_id {
            if let Some(found) = self.data.servers.iter().find(|s| &s.id == active_id) {
                return Some(found.clone());
            }
        }
        self.data.servers.first().cloned()
    }

    pub fn save_server(&mut self, input: SaveServerInput) -> Result<ServerProfile, String> {
        let (base_url, use_https, port) =
            normalize_server_url(&input.address, input.use_https, input.port)?;
        let clean_name = if input.name.trim().is_empty() {
            base_url
                .trim_start_matches("https://")
                .trim_start_matches("http://")
                .to_string()
        } else {
            input.name.trim().to_string()
        };

        let now = Utc::now().to_rfc3339();
        let profile = if let Some(ref existing_id) = input.id {
            if let Some(existing) = self.data.servers.iter_mut().find(|s| &s.id == existing_id) {
                existing.name = clean_name;
                existing.address = input.address.trim().to_string();
                existing.base_url = base_url;
                existing.use_https = use_https;
                existing.port = port;
                existing.clone()
            } else {
                let p = ServerProfile {
                    id: existing_id.clone(),
                    name: clean_name,
                    address: input.address.trim().to_string(),
                    base_url,
                    use_https,
                    port,
                    added_at: now,
                    last_connected_at: None,
                    last_version: None,
                    last_latency_ms: None,
                };
                self.data.servers.push(p.clone());
                p
            }
        } else {
            let p = ServerProfile {
                id: Uuid::new_v4().to_string(),
                name: clean_name,
                address: input.address.trim().to_string(),
                base_url,
                use_https,
                port,
                added_at: now,
                last_connected_at: None,
                last_version: None,
                last_latency_ms: None,
            };
            self.data.servers.push(p.clone());
            p
        };

        if input.set_active.unwrap_or(true) || self.data.active_server_id.is_none() {
            self.data.active_server_id = Some(profile.id.clone());
        }

        self.persist()?;
        Ok(profile)
    }

    pub fn set_active(&mut self, server_id: &str) -> Result<ServerProfile, String> {
        let found = self
            .data
            .servers
            .iter()
            .find(|s| s.id == server_id)
            .cloned()
            .ok_or_else(|| "Server profile not found.".to_string())?;
        self.data.active_server_id = Some(found.id.clone());
        self.persist()?;
        Ok(found)
    }

    pub fn update_probe_metrics(
        &mut self,
        server_id: &str,
        version: Option<String>,
        latency_ms: Option<u64>,
    ) {
        if let Some(s) = self.data.servers.iter_mut().find(|s| s.id == server_id) {
            s.last_connected_at = Some(Utc::now().to_rfc3339());
            if version.is_some() {
                s.last_version = version;
            }
            if latency_ms.is_some() {
                s.last_latency_ms = latency_ms;
            }
            let _ = self.persist();
        }
    }

    pub fn delete_server(&mut self, server_id: &str) -> Result<ServerStoreData, String> {
        let before = self.data.servers.len();
        self.data.servers.retain(|s| s.id != server_id);
        if self.data.servers.len() == before {
            return Err("Server profile not found.".to_string());
        }
        if self.data.active_server_id.as_deref() == Some(server_id) {
            self.data.active_server_id = self.data.servers.first().map(|s| s.id.clone());
        }
        self.persist()?;
        Ok(self.data.clone())
    }
}

/// Probes a MyServer Backend instance at `/api/v1/health` and `/api/v1/auth/bootstrap-status`.
pub async fn probe_server_connection(input: ConnectionTestInput) -> ConnectionTestResult {
    let (normalized_url, _, _) =
        match normalize_server_url(&input.address, input.use_https, input.port) {
            Ok(v) => v,
            Err(err) => {
                return ConnectionTestResult {
                    ok: false,
                    normalized_url: input.address,
                    latency_ms: None,
                    server_version: None,
                    hostname: None,
                    needs_bootstrap: None,
                    error: Some(err),
                };
            }
        };

    let client = match Client::builder()
        .timeout(Duration::from_secs(6))
        .danger_accept_invalid_certs(true)
        .build()
    {
        Ok(c) => c,
        Err(e) => {
            return ConnectionTestResult {
                ok: false,
                normalized_url,
                latency_ms: None,
                server_version: None,
                hostname: None,
                needs_bootstrap: None,
                error: Some(format!("HTTP client init failed: {}", e)),
            };
        }
    };

    let mut active_url = normalized_url.clone();
    let started = Instant::now();
    let resp = match client.get(format!("{}/api/v1/health", active_url)).send().await {
        Ok(r) => r,
        Err(primary_err) => {
            // If user entered a bare domain without explicit scheme and HTTPS failed, try HTTP fallback.
            let raw_trim = input.address.trim();
            let has_explicit_scheme =
                raw_trim.starts_with("http://") || raw_trim.starts_with("https://");
            if !has_explicit_scheme
                && input.use_https.is_none()
                && active_url.starts_with("https://")
            {
                let fallback_url = active_url.replacen("https://", "http://", 1);
                match client
                    .get(format!("{}/api/v1/health", fallback_url))
                    .send()
                    .await
                {
                    Ok(r) => {
                        active_url = fallback_url;
                        r
                    }
                    Err(_) => {
                        return ConnectionTestResult {
                            ok: false,
                            normalized_url: active_url.clone(),
                            latency_ms: None,
                            server_version: None,
                            hostname: None,
                            needs_bootstrap: None,
                            error: Some(format!(
                                "Connection failed ({}): {}",
                                active_url, primary_err
                            )),
                        };
                    }
                }
            } else {
                return ConnectionTestResult {
                    ok: false,
                    normalized_url: active_url.clone(),
                    latency_ms: None,
                    server_version: None,
                    hostname: None,
                    needs_bootstrap: None,
                    error: Some(format!(
                        "Connection failed ({}): {}",
                        active_url, primary_err
                    )),
                };
            }
        }
    };
    let normalized_url = active_url;

    let latency_ms = started.elapsed().as_millis() as u64;
    if !resp.status().is_success() {
        return ConnectionTestResult {
            ok: false,
            normalized_url,
            latency_ms: Some(latency_ms),
            server_version: None,
            hostname: None,
            needs_bootstrap: None,
            error: Some(format!("Server returned HTTP {}", resp.status().as_u16())),
        };
    }

    let health_json = resp.json::<serde_json::Value>().await.unwrap_or_default();
    let server_version = health_json
        .get("version")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());
    let hostname = health_json
        .get("hostname")
        .or_else(|| health_json.get("service"))
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());

    let bs_url = format!("{}/api/v1/auth/bootstrap-status", normalized_url);
    let needs_bootstrap = match client.get(&bs_url).send().await {
        Ok(r) if r.status().is_success() => r
            .json::<serde_json::Value>()
            .await
            .ok()
            .and_then(|v| v.get("needs_bootstrap").and_then(|b| b.as_bool())),
        _ => None,
    };

    ConnectionTestResult {
        ok: true,
        normalized_url,
        latency_ms: Some(latency_ms),
        server_version,
        hostname,
        needs_bootstrap,
        error: None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_lan_ip_with_default_port() {
        let (url, https, port) = normalize_server_url("192.168.1.50", None, None).unwrap();
        assert_eq!(url, "http://192.168.1.50:8080");
        assert!(!https);
        assert_eq!(port, Some(8080));
    }

    #[test]
    fn normalizes_domain_to_https() {
        let (url, https, port) = normalize_server_url("nas.example.com", None, None).unwrap();
        assert_eq!(url, "https://nas.example.com");
        assert!(https);
        assert_eq!(port, None);
    }

    #[test]
    fn preserves_explicit_scheme_and_port() {
        let (url, https, port) =
            normalize_server_url("http://10.0.0.8:9090/", None, None).unwrap();
        assert_eq!(url, "http://10.0.0.8:9090");
        assert!(!https);
        assert_eq!(port, Some(9090));
    }
}
