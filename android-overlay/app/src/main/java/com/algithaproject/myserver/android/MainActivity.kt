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
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : TauriActivity() {

    companion object {
        private const val REQ_MEDIA_PERMS = 4108
    }

    private var activeWebView: WebView? = null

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
        if (ClipboardSyncClient.isSyncPaused(this) || ClipboardSyncClient.isProtectedAppActive()) return
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip = cm.primaryClip ?: return
            if (ClipboardSyncClient.isSensitiveClip(clip)) return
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
        webView.settings.textZoom = 100
        webView.addJavascriptInterface(NativeAndroidBridge(this), "MyServerNativeAndroid")
    }

    fun hasMediaPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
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

    private fun handleIncomingShareIntent(inIntent: Intent?) {
        if (inIntent == null || inIntent.action != Intent.ACTION_SEND) return
        val type = inIntent.type ?: return
        try {
            if (type.startsWith("text/")) {
                val text = inIntent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                ClipboardSyncClient.pushTextAsync(applicationContext, text, force = true)
            } else if (type.startsWith("image/")) {
                @Suppress("DEPRECATION")
                val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    inIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    inIntent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) {
                    ClipboardSyncClient.pushClipboardImageUriAsync(applicationContext, uri, force = true)
                }
            }
        } catch (_: Exception) {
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
            if (ClipboardSyncClient.isSensitiveClip(clip)) return ""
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
        fun getDeviceId(): String {
            return ClipboardSyncClient.getDeviceId(activity)
        }

        @JavascriptInterface
        fun getDeviceName(): String {
            return ClipboardSyncClient.getDeviceName()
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
        fun hasOverlayPermission(): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                android.provider.Settings.canDrawOverlays(activity)
            } else {
                true
            }
        }

        @JavascriptInterface
        fun openOverlayPermissionSettings() {
            activity.runOnUiThread {
                try {
                    val intent = Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${activity.packageName}")
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(intent)
                } catch (_: Exception) {
                    try {
                        val fallback = Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${activity.packageName}")
                        ).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        activity.startActivity(fallback)
                    } catch (_: Exception) {
                    }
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
            return ClipboardAccessibilityService.isAccessibilityEnabled(activity)
        }

        @JavascriptInterface
        fun getSyncDiagnosticsJson(): String {
            return try {
                JSONObject().apply {
                    put("service_running", ClipboardSyncService.isRunning)
                    put("sse_connected", ClipboardSyncService.isSseConnected)
                    put("network_available", ClipboardSyncService.isNetworkAvailable)
                    put("accessibility_enabled", ClipboardAccessibilityService.isAccessibilityEnabled(activity))
                    put("sync_paused", ClipboardSyncClient.isSyncPaused(activity))
                    put("protected_app_active", ClipboardSyncClient.isProtectedAppActive())
                    put("media_permission", activity.hasMediaPermission())
                    put("notification_permission", activity.hasNotificationPermission())
                    put("overlay_permission", hasOverlayPermission())
                    put("privileged_mode", PrivilegedBridge.getPrivilegedMode(activity))
                    put("write_secure_settings", PrivilegedBridge.hasWriteSecureSettings(activity))
                    put("shizuku_running", PrivilegedBridge.isShizukuRunning())
                    put("shizuku_authorized", PrivilegedBridge.isShizukuAuthorized())
                    put("device_name", ClipboardSyncClient.getDeviceName())
                    put("protected_apps_count", ClipboardSyncClient.getProtectedPackages(activity).size)
                    put("process_text_enabled", ClipboardSyncClient.isProcessTextEnabled(activity))
                    put("auto_disable_a11y", ClipboardSyncClient.isAutoDisableA11yOnProtected(activity))
                }.toString()
            } catch (_: Exception) {
                "{}"
            }
        }

        @JavascriptInterface
        fun getInstalledLaunchableAppsJson(): String {
            return try {
                val pm = activity.packageManager
                val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(mainIntent, 0)
                }
                val selectedSet = ClipboardSyncClient.getProtectedPackages(activity)
                val seen = LinkedHashMap<String, String>()
                for (ri in resolved) {
                    val pkg = ri.activityInfo?.packageName ?: continue
                    if (pkg == activity.packageName || seen.containsKey(pkg)) continue
                    val label = try {
                        ri.loadLabel(pm)?.toString()?.trim().orEmpty()
                    } catch (_: Exception) {
                        ""
                    }
                    seen[pkg] = label.ifEmpty { pkg }
                }
                val sorted = seen.entries.sortedBy { it.value.lowercase() }
                val arr = JSONArray()
                for ((pkg, label) in sorted) {
                    arr.put(
                        JSONObject().apply {
                            put("pkg", pkg)
                            put("label", label)
                            put("selected", selectedSet.contains(pkg))
                        }
                    )
                }
                arr.toString()
            } catch (_: Exception) {
                "[]"
            }
        }

        @JavascriptInterface
        fun getProtectedAppsJson(): String {
            val arr = JSONArray()
            ClipboardSyncClient.getProtectedPackages(activity).forEach { arr.put(it) }
            return arr.toString()
        }

        @JavascriptInterface
        fun setProtectedAppsJson(json: String) {
            try {
                val arr = JSONArray(json)
                val pkgs = LinkedHashSet<String>()
                for (i in 0 until arr.length()) {
                    val p = arr.optString(i, "").trim()
                    if (p.isNotEmpty() && p != activity.packageName) pkgs.add(p)
                }
                ClipboardSyncClient.setProtectedPackages(activity, pkgs)
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun isAutoDisableA11yOnProtectedEnabled(): Boolean {
            return ClipboardSyncClient.isAutoDisableA11yOnProtected(activity)
        }

        @JavascriptInterface
        fun setAutoDisableA11yOnProtectedEnabled(enabled: Boolean) {
            ClipboardSyncClient.setAutoDisableA11yOnProtected(activity, enabled)
        }

        @JavascriptInterface
        fun pauseAccessibilityNow(): Boolean {
            return ClipboardAccessibilityService.requestDisableSelf(activity)
        }

        @JavascriptInterface
        fun resumeSyncAfterPause() {
            ClipboardSyncClient.setSyncPaused(activity, false)
            ClipboardSyncClient.setProtectedAppActive(false)
            ClipboardSyncClient.cancelAccessPausedNotification(activity)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                ClipboardAccessTileService.requestTileRefresh(activity)
            }
            if (ClipboardSyncService.isRunning) {
                try {
                    activity.startService(
                        Intent(activity, ClipboardSyncService::class.java).apply {
                            action = ClipboardSyncService.ACTION_REFRESH_NOTIFICATION
                        }
                    )
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun isProcessTextMenuEnabled(): Boolean {
            return ClipboardSyncClient.isProcessTextEnabled(activity)
        }

        @JavascriptInterface
        fun setProcessTextMenuEnabled(enabled: Boolean) {
            ClipboardSyncClient.setProcessTextEnabled(activity, enabled)
        }

        @JavascriptInterface
        fun getClipboardDebugLog(): String {
            return ClipboardSyncClient.getDebugLogText()
        }

        @JavascriptInterface
        fun clearClipboardDebugLog() {
            ClipboardSyncClient.clearDebugLog()
        }

        @JavascriptInterface
        fun getPrivilegedMode(): String {
            return PrivilegedBridge.getPrivilegedMode(activity)
        }

        @JavascriptInterface
        fun setPrivilegedMode(mode: String) {
            PrivilegedBridge.setPrivilegedMode(activity, mode)
        }

        @JavascriptInterface
        fun requestShizukuPermission() {
            PrivilegedBridge.requestShizukuPermission { granted ->
                activity.runOnUiThread {
                    try {
                        android.widget.Toast.makeText(
                            activity.applicationContext,
                            if (granted) "Shizuku permission granted" else "Shizuku is not running or permission denied",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        @JavascriptInterface
        fun grantPrivilegedPermissions() {
            Thread {
                val ok = PrivilegedBridge.grantPrivilegedPermissions(activity)
                activity.runOnUiThread {
                    try {
                        android.widget.Toast.makeText(
                            activity.applicationContext,
                            if (ok) "1-tap access permissions granted" else "Could not grant permissions. Check Root or Shizuku.",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    } catch (_: Exception) {
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun reEnableAccessibilityNow(): Boolean {
            if (PrivilegedBridge.setAccessibilityEnabledDirect(activity, true)) {
                activity.runOnUiThread {
                    try {
                        android.widget.Toast.makeText(
                            activity.applicationContext,
                            "Clipboard access enabled",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    } catch (_: Exception) {
                    }
                }
                return true
            }
            openAccessibilitySettings()
            return false
        }
    }
}
