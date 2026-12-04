//! Android platform helpers for resolving nativeLibraryDir, default sync folder paths,
//! and Foreground Service coordination.

use std::path::PathBuf;

/// Returns the directory containing Android native libraries (`libsyncthing.so`) when
/// running on Android, or `None` on desktop platforms.
pub fn resolve_native_lib_dir() -> Option<PathBuf> {
    if let Ok(dir) = std::env::var("MYSERVER_NATIVE_LIB_DIR") {
        let trimmed = dir.trim();
        if !trimmed.is_empty() {
            return Some(PathBuf::from(trimmed));
        }
    }
    None
}

/// Returns the default user-facing directory for Syncthing folders on the current OS.
pub fn default_sync_root_path() -> String {
    #[cfg(target_os = "android")]
    {
        return "/storage/emulated/0/MyServerSync".to_string();
    }

    #[cfg(not(target_os = "android"))]
    {
        if let Ok(home) = std::env::var("HOME") {
            return format!("{}/MyServerSync", home);
        }
        "/tmp/MyServerSync".to_string()
    }
}

/// Returns the current platform label exposed to the frontend bridge.
pub fn current_platform() -> &'static str {
    #[cfg(target_os = "android")]
    {
        return "android";
    }
    #[cfg(not(target_os = "android"))]
    {
        return "desktop";
    }
}
