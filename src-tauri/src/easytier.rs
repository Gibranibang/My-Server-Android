//! Native EasyTier Mesh VPN Controller in Rust (--no-tun SOCKS5 mode on Android).
//!
//! Runs bundled `libeasytier.so` from `nativeLibraryDir` without occupying Android's
//! single VpnService slot, exposing a local SOCKS5 proxy at 127.0.0.1:10808 and
//! capturing real stdout/stderr to `easytier.log` (zero silent errors).

use crate::android_bridge;
use serde::{Deserialize, Serialize};
use std::fs::{self, OpenOptions};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};

const DEFAULT_RELAY_PEERS: &[&str] = &[
    "udp://139.162.29.247:11010",
    "udp://103.29.68.33:11010",
    "udp://172.239.28.141:11010",
    "tcp://139.162.29.247:11010",
    "tcp://103.29.68.33:11010",
    "tcp://172.239.28.141:11010",
    "wss://39.96.54.49:443/",
    "wss://106.14.186.206:443/",
];

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EasyTierStartInput {
    pub network_name: String,
    pub network_secret: Option<String>,
    pub custom_peer: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EasyTierState {
    pub running: bool,
    pub binary_found: bool,
    pub binary_path: Option<String>,
    pub network_name: Option<String>,
    pub socks5_proxy: String,
    pub last_logs: Vec<String>,
    pub error: Option<String>,
}

pub struct EasyTierManager {
    home_dir: PathBuf,
    log_path: PathBuf,
    child: Option<Child>,
    network_name: Option<String>,
    last_error: Option<String>,
}

impl EasyTierManager {
    pub fn new(app_data_dir: &Path) -> Self {
        let home_dir = app_data_dir.join("easytier");
        let _ = fs::create_dir_all(&home_dir);
        let log_path = home_dir.join("easytier.log");
        Self {
            home_dir,
            log_path,
            child: None,
            network_name: None,
            last_error: None,
        }
    }

    pub fn resolve_binary_path(&self) -> Option<PathBuf> {
        if let Some(native_dir) = android_bridge::resolve_native_lib_dir() {
            let candidate = native_dir.join("libeasytier.so");
            if candidate.exists() {
                return Some(candidate);
            }
        }
        if let Ok(explicit) = std::env::var("MYSERVER_EASYTIER_BIN") {
            let p = PathBuf::from(explicit);
            if p.exists() {
                return Some(p);
            }
        }
        None
    }

    fn read_tail_logs(&self, max_lines: usize) -> Vec<String> {
        match fs::read_to_string(&self.log_path) {
            Ok(content) => {
                let lines: Vec<String> = content.lines().map(|l| l.to_string()).collect();
                let start = lines.len().saturating_sub(max_lines);
                lines[start..].to_vec()
            }
            Err(_) => vec![],
        }
    }

    pub fn start(&mut self, input: EasyTierStartInput) -> Result<(), String> {
        self.stop()?;
        self.last_error = None;

        let net_name = input.network_name.trim().to_lowercase();
        if net_name.is_empty() {
            return Err("Network Name / ZimaOS Remote ID cannot be empty.".to_string());
        }
        let net_secret = input
            .network_secret
            .as_deref()
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
            .unwrap_or(&net_name)
            .to_string();

        let bin = self.resolve_binary_path().ok_or_else(|| {
            let msg = "Native EasyTier binary (libeasytier.so) is not bundled in this APK.".to_string();
            self.last_error = Some(msg.clone());
            msg
        })?;

        let log_file = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(&self.log_path)
            .map_err(|e| format!("Failed to open easytier.log: {}", e))?;
        let err_file = log_file
            .try_clone()
            .map_err(|e| format!("Failed to clone easytier log handle: {}", e))?;

        let mut cmd = Command::new(&bin);
        cmd.env("HOME", &self.home_dir)
            .arg("--no-tun")
            .arg("--socks5")
            .arg("10808")
            .arg("-l")
            .arg("udp://0.0.0.0:0")
            .arg("-l")
            .arg("tcp://0.0.0.0:0")
            .arg("--network-name")
            .arg(&net_name)
            .arg("--network-secret")
            .arg(&net_secret)
            .arg("-i")
            .arg("10.126.126.3/24")
            .arg("-d");

        if let Some(peer) = input.custom_peer.as_deref().map(|s| s.trim()).filter(|s| !s.is_empty()) {
            cmd.arg("-p").arg(peer);
        }
        for relay in DEFAULT_RELAY_PEERS {
            cmd.arg("-p").arg(relay);
        }

        let child = cmd
            .stdout(Stdio::from(log_file))
            .stderr(Stdio::from(err_file))
            .spawn()
            .map_err(|e| {
                let msg = format!("Failed to start EasyTier: {}", e);
                self.last_error = Some(msg.clone());
                msg
            })?;

        self.network_name = Some(net_name);
        self.child = Some(child);
        Ok(())
    }

    pub fn stop(&mut self) -> Result<(), String> {
        if let Some(mut ch) = self.child.take() {
            let _ = ch.kill();
            let _ = ch.wait();
        }
        Ok(())
    }

    pub fn is_running(&mut self) -> bool {
        if let Some(ref mut ch) = self.child {
            matches!(ch.try_wait(), Ok(None))
        } else {
            false
        }
    }

    pub fn get_state(&mut self) -> EasyTierState {
        let bin = self.resolve_binary_path();
        let mut running = false;
        if let Some(ref mut ch) = self.child {
            match ch.try_wait() {
                Ok(None) => running = true,
                Ok(Some(status)) => {
                    let tail = self.read_tail_logs(6).join(" | ");
                    self.last_error = Some(format!("EasyTier exited ({}): {}", status, tail));
                    self.child = None;
                }
                Err(_) => {}
            }
        }
        EasyTierState {
            running,
            binary_found: bin.is_some(),
            binary_path: bin.map(|p| p.display().to_string()),
            network_name: self.network_name.clone(),
            socks5_proxy: "socks5h://127.0.0.1:10808".to_string(),
            last_logs: self.read_tail_logs(20),
            error: self.last_error.clone(),
        }
    }
}
