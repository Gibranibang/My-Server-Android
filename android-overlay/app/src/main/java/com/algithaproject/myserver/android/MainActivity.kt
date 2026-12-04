package com.algithaproject.myserver.android

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.system.Os
import androidx.core.view.WindowCompat
import app.tauri.TauriActivity

class MainActivity : TauriActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // Expose nativeLibraryDir so Rust can locate libsyncthing.so (Android 10+ W^X compliant).
        try {
            Os.setenv("MYSERVER_NATIVE_LIB_DIR", applicationInfo.nativeLibraryDir, true)
        } catch (_: Exception) {
            // Fallback if Os.setenv is unavailable on an older API level.
        }

        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
    }

    fun startNativeSyncthingService() {
        val intent = Intent(this, SyncthingService::class.java).apply {
            action = SyncthingService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    fun stopNativeSyncthingService() {
        val intent = Intent(this, SyncthingService::class.java).apply {
            action = SyncthingService.ACTION_STOP
        }
        startService(intent)
    }
}
