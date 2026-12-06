package com.algithaproject.myserver.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.system.Os
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : TauriActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        try {
            Os.setenv("MYSERVER_NATIVE_LIB_DIR", applicationInfo.nativeLibraryDir, true)
        } catch (_: Exception) {
        }

        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        // Default to Light Mode dark status bar icons so icons are visible on bright backgrounds.
        applySystemBarAppearance(isLight = true)
    }

    override fun onWebViewCreate(webView: WebView) {
        super.onWebViewCreate(webView)
        webView.addJavascriptInterface(NativeAndroidBridge(this), "MyServerNativeAndroid")
    }

    fun applySystemBarAppearance(isLight: Boolean) {
        runOnUiThread {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightStatusBars = isLight
            controller.isAppearanceLightNavigationBars = isLight
        }
    }

    fun performHaptic(durationMs: Long) {
        val ms = durationMs.coerceIn(4L, 60L)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vib?.vibrate(ms)
                }
            }
        } catch (_: Exception) {
        }
    }

    fun readClipboardText(): String {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString() ?: ""
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun writeClipboardText(text: String) {
        runOnUiThread {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("MyServer", text))
            } catch (_: Exception) {
            }
        }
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

    inner class NativeAndroidBridge(private val activity: MainActivity) {
        @JavascriptInterface
        fun setSystemBarTheme(isLight: Boolean) {
            activity.applySystemBarAppearance(isLight)
        }

        @JavascriptInterface
        fun vibrate(durationMs: Long) {
            activity.performHaptic(durationMs)
        }

        @JavascriptInterface
        fun getClipboardText(): String {
            return activity.readClipboardText()
        }

        @JavascriptInterface
        fun setClipboardText(text: String) {
            activity.writeClipboardText(text)
        }
    }
}
