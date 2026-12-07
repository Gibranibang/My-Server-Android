package com.algithaproject.myserver.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.system.Os
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject

class MainActivity : TauriActivity() {

    private var activeWebView: WebView? = null
    private var pendingSharePayload: String? = null
    private var screenshotObserver: ContentObserver? = null
    private var lastScreenshotUri: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        try {
            Os.setenv("MYSERVER_NATIVE_LIB_DIR", applicationInfo.nativeLibraryDir, true)
        } catch (_: Exception) {
        }

        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        applySystemBarAppearance(isLight = true)
        handleIncomingShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    override fun onWebViewCreate(webView: WebView) {
        super.onWebViewCreate(webView)
        activeWebView = webView
        // Keep consistent typography scaling matching mobile browser so Bento widgets never collide.
        webView.settings.textZoom = 100
        webView.addJavascriptInterface(NativeAndroidBridge(this), "MyServerNativeAndroid")
        pendingSharePayload?.let { payload ->
            dispatchShareToWebView(payload)
            pendingSharePayload = null
        }
    }

    override fun onDestroy() {
        unregisterScreenshotObserver()
        super.onDestroy()
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_SEND) return
        val type = intent.type ?: return
        try {
            if (type.startsWith("text/")) {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                val json = JSONObject().apply {
                    put("kind", "text")
                    put("text", text)
                }.toString()
                dispatchShareToWebView(json)
            } else if (type.startsWith("image/")) {
                @Suppress("DEPRECATION")
                val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) {
                    readUriAndDispatchImage(uri, type)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun readUriAndDispatchImage(uri: Uri, mimeType: String) {
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
            if (bytes.isEmpty() || bytes.size > 15 * 1024 * 1024) return
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            val json = JSONObject().apply {
                put("kind", "image")
                put("mime_type", mimeType)
                put("filename", "screenshot_${System.currentTimeMillis()}.png")
                put("data_base64", b64)
            }.toString()
            dispatchShareToWebView(json)
        } catch (_: Exception) {
        }
    }

    private fun dispatchShareToWebView(jsonPayload: String) {
        val wv = activeWebView
        if (wv == null) {
            pendingSharePayload = jsonPayload
            return
        }
        val escaped = JSONObject.quote(jsonPayload)
        runOnUiThread {
            wv.evaluateJavascript(
                "if(typeof window.__onAndroidShareIntent==='function'){window.__onAndroidShareIntent(JSON.parse($escaped));}",
                null
            )
        }
    }

    fun setAutoScreenshotSync(enabled: Boolean) {
        runOnUiThread {
            unregisterScreenshotObserver()
            if (!enabled) return@runOnUiThread
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    super.onChange(selfChange, uri)
                    if (uri == null) return
                    val uriStr = uri.toString()
                    if (uriStr == lastScreenshotUri) return
                    try {
                        val proj = arrayOf(
                            MediaStore.Images.Media.DISPLAY_NAME,
                            MediaStore.Images.Media.RELATIVE_PATH,
                            MediaStore.Images.Media.MIME_TYPE
                        )
                        contentResolver.query(uri, proj, null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                val name = c.getString(0) ?: ""
                                val rel = c.getString(1) ?: ""
                                val mime = c.getString(2) ?: "image/png"
                                if (rel.contains("Screenshots", ignoreCase = true) || name.contains("screenshot", ignoreCase = true)) {
                                    lastScreenshotUri = uriStr
                                    readUriAndDispatchImage(uri, mime)
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            screenshotObserver = observer
            contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
        }
    }

    private fun unregisterScreenshotObserver() {
        screenshotObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {
            }
        }
        screenshotObserver = null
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

        @JavascriptInterface
        fun setAutoScreenshotSync(enabled: Boolean) {
            activity.setAutoScreenshotSync(enabled)
        }

        @JavascriptInterface
        fun configureClipboardSync(
            backendUrl: String,
            authToken: String,
            autoScreenshot: Boolean,
            autoText: Boolean
        ) {
            ClipboardSyncClient.saveConfig(activity, backendUrl, authToken, autoScreenshot, autoText)
            val svcIntent = Intent(activity, ClipboardSyncService::class.java).apply {
                action = if (autoScreenshot || autoText) {
                    ClipboardSyncService.ACTION_START
                } else {
                    ClipboardSyncService.ACTION_STOP
                }
            }
            try {
                if ((autoScreenshot || autoText) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    activity.startForegroundService(svcIntent)
                } else {
                    activity.startService(svcIntent)
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun openAccessibilitySettings() {
            activity.runOnUiThread {
                try {
                    activity.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun openExternalUrl(url: String) {
            activity.runOnUiThread {
                try {
                    val clean = url.trim()
                    if (clean.startsWith("http://") || clean.startsWith("https://")) {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(clean)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        activity.startActivity(intent)
                    }
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun isAccessibilitySyncEnabled(): Boolean {
            return try {
                val enabled = android.provider.Settings.Secure.getString(
                    activity.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                enabled.contains("ClipboardAccessibilityService", ignoreCase = true)
            } catch (_: Exception) {
                false
            }
        }
    }
}
