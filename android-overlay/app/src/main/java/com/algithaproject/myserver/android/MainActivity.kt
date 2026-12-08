package com.algithaproject.myserver.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.system.Os
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject

class MainActivity : TauriActivity() {

    companion object {
        private const val REQ_MEDIA_PERMS = 4108
    }

    private var activeWebView: WebView? = null
    private var pendingSharePayload: String? = null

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
        requestMissingSyncPermissions()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!ClipboardSyncService.isRunning &&
            ClipboardSyncClient.isAnySyncEnabled(this) &&
            ClipboardSyncClient.getBackendUrl(this).isNotEmpty() &&
            ClipboardSyncClient.getAuthToken(this).isNotEmpty()
        ) {
            val svcIntent = Intent(this, ClipboardSyncService::class.java).apply {
                action = ClipboardSyncService.ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svcIntent)
                } else {
                    startService(svcIntent)
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip = cm.primaryClip ?: return
            if (clip.itemCount <= 0) return
            val item = clip.getItemAt(0)
            val uri = item.uri
            val uriMime = if (uri != null) (contentResolver.getType(uri) ?: "") else ""
            if (uri != null && (uriMime.startsWith("image/", true) || clip.description?.hasMimeType("image/*") == true)) {
                if (ClipboardSyncClient.isSendImageEnabled(this)) {
                    ClipboardSyncClient.pushClipboardImageUriAsync(this, uri, force = false)
                }
                return
            }
            if (ClipboardSyncClient.isSendTextEnabled(this)) {
                val text = item.coerceToText(this)?.toString()?.trim() ?: ""
                if (text.isNotEmpty() && !text.startsWith("content://")) {
                    ClipboardSyncClient.pushTextAsync(this, text, force = false)
                }
            }
        } catch (_: Exception) {
        }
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

    fun hasMediaPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun requestMissingSyncPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_MEDIA_IMAGES)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (needed.isNotEmpty()) {
            try {
                ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_MEDIA_PERMS)
            } catch (_: Exception) {
            }
        }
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
            // Handled cleanly by ClipboardSyncService in both foreground and background.
            if (enabled) {
                activity.runOnUiThread { activity.requestMissingSyncPermissions() }
            }
        }

        @JavascriptInterface
        fun hasMediaPermission(): Boolean {
            return activity.hasMediaPermission()
        }

        @JavascriptInterface
        fun requestMediaPermission() {
            activity.runOnUiThread { activity.requestMissingSyncPermissions() }
        }

        @JavascriptInterface
        fun setAutoDeleteReceivedMinutes(minutes: Int) {
            ClipboardSyncClient.setAutoDeleteMinutes(activity, minutes)
            if (minutes > 0) {
                Thread {
                    ClipboardSyncClient.pruneExpiredOwnedImages(activity)
                }.start()
            }
        }

        @JavascriptInterface
        fun configureClipboardSync(
            backendUrl: String,
            authToken: String,
            autoScreenshot: Boolean,
            autoText: Boolean
        ) {
            configureClipboardSyncV2(
                backendUrl,
                authToken,
                sendText = autoText,
                receiveText = autoText,
                sendImage = autoScreenshot,
                receiveImage = autoScreenshot
            )
        }

        @JavascriptInterface
        fun configureClipboardSyncV2(
            backendUrl: String,
            authToken: String,
            sendText: Boolean,
            receiveText: Boolean,
            sendImage: Boolean,
            receiveImage: Boolean
        ) {
            val changed = ClipboardSyncClient.saveGranularConfig(
                activity,
                backendUrl,
                authToken,
                sendText,
                receiveText,
                sendImage,
                receiveImage
            )
            val shouldRun = sendText || receiveText || sendImage || receiveImage
            if (shouldRun && (!ClipboardSyncService.isRunning || changed)) {
                val svcIntent = Intent(activity, ClipboardSyncService::class.java).apply {
                    action = ClipboardSyncService.ACTION_START
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        activity.startForegroundService(svcIntent)
                    } else {
                        activity.startService(svcIntent)
                    }
                } catch (_: Exception) {
                }
            } else if (!shouldRun && ClipboardSyncService.isRunning) {
                val svcIntent = Intent(activity, ClipboardSyncService::class.java).apply {
                    action = ClipboardSyncService.ACTION_STOP
                }
                try {
                    activity.startService(svcIntent)
                } catch (_: Exception) {
                }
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
