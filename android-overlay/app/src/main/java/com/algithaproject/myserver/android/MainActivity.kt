package com.algithaproject.myserver.android

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.system.Os
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : TauriActivity() {

    companion object {
        private const val REQ_MEDIA_PERMS = 4108
        private const val DOWNLOAD_CHANNEL_ID = "myserver_downloads"
        private val downloadNotifSeq = AtomicInteger(5200)
    }

    private var activeWebView: WebView? = null
    private var backCallbackRegistered: Boolean = false
    private var customFullscreenView: View? = null
    private var customFullscreenContainer: FrameLayout? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var gyroSensorManager: SensorManager? = null
    @Volatile
    private var gyroActive: Boolean = false
    @Volatile
    private var gyroRawAngleDeg: Float = 0f
    @Volatile
    private var gyroZeroAngleDeg: Float = 0f
    private val gyroRotMat = FloatArray(9)
    private val gyroAdjMat = FloatArray(9)
    private val gyroSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (!gyroActive || event == null) return
            val angleDeg: Float = when (event.sensor.type) {
                Sensor.TYPE_GAME_ROTATION_VECTOR,
                Sensor.TYPE_ROTATION_VECTOR -> {
                    try {
                        SensorManager.getRotationMatrixFromVector(gyroRotMat, event.values)
                    } catch (_: Exception) {
                        return
                    }
                    val rot = getCurrentDisplayRotation()
                    when (rot) {
                        Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(
                            gyroRotMat, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, gyroAdjMat
                        )
                        Surface.ROTATION_180 -> SensorManager.remapCoordinateSystem(
                            gyroRotMat, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, gyroAdjMat
                        )
                        Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(
                            gyroRotMat, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, gyroAdjMat
                        )
                        else -> System.arraycopy(gyroRotMat, 0, gyroAdjMat, 0, 9)
                    }
                    // Column 0's Up component (-gyroAdjMat[6]) tracks steering wheel tilt cleanly without gimbal lock
                    val rightUp = gyroAdjMat[6].toDouble()
                    val perpUp = kotlin.math.hypot(gyroAdjMat[7].toDouble(), gyroAdjMat[8].toDouble())
                    Math.toDegrees(kotlin.math.atan2(-rightUp, perpUp)).toFloat()
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    if (event.values.size < 3) return
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    val (rx, ry) = when (getCurrentDisplayRotation()) {
                        Surface.ROTATION_90 -> Pair(-ay, ax)
                        Surface.ROTATION_180 -> Pair(-ax, -ay)
                        Surface.ROTATION_270 -> Pair(ay, -ax)
                        else -> Pair(ax, ay)
                    }
                    val perp = kotlin.math.hypot(ry.toDouble(), az.toDouble())
                    Math.toDegrees(kotlin.math.atan2(rx.toDouble(), perp)).toFloat()
                }
                else -> return
            }
            if (angleDeg.isFinite()) {
                gyroRawAngleDeg = angleDeg
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        }
    }
    private val fullscreenBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitCustomFullscreen()
        }
    }
    private val gamepadBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            isEnabled = false
            exitGamepadLandscapeInternal()
            activeWebView?.post {
                activeWebView?.evaluateJavascript(
                    "if(typeof exitGamepadFullscreenFromNative==='function'){exitGamepadFullscreenFromNative();}else if(typeof setGamepadFullscreen==='function'){setGamepadFullscreen(false,{fromPopstate:true});}",
                    null
                )
            }
        }
    }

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
        Thread { pruneOpenCacheDir() }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        activeWebView?.let { ensureFullscreenChromeClient(it) }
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

    private fun exitGamepadLandscapeInternal() {
        try {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.show(WindowInsetsCompat.Type.systemBars())
        } catch (_: Exception) {
        }
    }

    override fun onWebViewCreate(webView: WebView) {
        super.onWebViewCreate(webView)
        activeWebView = webView
        if (!backCallbackRegistered) {
            backCallbackRegistered = true
            onBackPressedDispatcher.addCallback(this, fullscreenBackCallback)
            onBackPressedDispatcher.addCallback(this, gamepadBackCallback)
        }
        webView.settings.textZoom = 100
        webView.addJavascriptInterface(NativeAndroidBridge(this), "MyServerNativeAndroid")

        webView.setDownloadListener { url, _, contentDisposition, mimetype, _ ->
            if (url.isNullOrBlank() || url.startsWith("blob:", ignoreCase = true)) return@setDownloadListener
            val guessed = try {
                URLUtil.guessFileName(url, contentDisposition, mimetype)
            } catch (_: Exception) {
                "download"
            }
            startNativeDownload(url = url, filename = guessed, authToken = "")
        }

        // Wry calls webView.setWebChromeClient(RustWebChromeClient) AFTER onWebViewCreate().
        // Post onto the UI queue so we wrap RustWebChromeClient instead of being overwritten by it.
        webView.post { ensureFullscreenChromeClient(webView) }
        webView.postDelayed({ ensureFullscreenChromeClient(webView) }, 400L)
    }

    private fun ensureFullscreenChromeClient(webView: WebView) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val current = webView.webChromeClient
        if (current is FullscreenWebChromeClient) return
        webView.webChromeClient = FullscreenWebChromeClient(current)
    }

    private inner class FullscreenWebChromeClient(
        private val origChrome: WebChromeClient?
    ) : WebChromeClient() {
        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            if (view != null) {
                enterCustomFullscreen(view, callback)
            } else {
                callback?.onCustomViewHidden()
            }
        }

        override fun onHideCustomView() {
            exitCustomFullscreen()
        }

        override fun onShowFileChooser(
            wv: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            return origChrome?.onShowFileChooser(wv, filePathCallback, fileChooserParams)
                ?: super.onShowFileChooser(wv, filePathCallback, fileChooserParams)
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            if (origChrome != null) {
                origChrome.onPermissionRequest(request)
            } else {
                super.onPermissionRequest(request)
            }
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback?
        ) {
            if (origChrome != null) {
                origChrome.onGeolocationPermissionsShowPrompt(origin, callback)
            } else {
                super.onGeolocationPermissionsShowPrompt(origin, callback)
            }
        }

        override fun onJsAlert(
            view: WebView?,
            url: String?,
            message: String?,
            result: JsResult?
        ): Boolean {
            return origChrome?.onJsAlert(view, url, message, result)
                ?: super.onJsAlert(view, url, message, result)
        }

        override fun onJsConfirm(
            view: WebView?,
            url: String?,
            message: String?,
            result: JsResult?
        ): Boolean {
            return origChrome?.onJsConfirm(view, url, message, result)
                ?: super.onJsConfirm(view, url, message, result)
        }

        override fun onJsPrompt(
            view: WebView?,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult?
        ): Boolean {
            return origChrome?.onJsPrompt(view, url, message, defaultValue, result)
                ?: super.onJsPrompt(view, url, message, defaultValue, result)
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            return origChrome?.onConsoleMessage(consoleMessage)
                ?: super.onConsoleMessage(consoleMessage)
        }

        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            if (origChrome != null) {
                origChrome.onProgressChanged(view, newProgress)
            } else {
                super.onProgressChanged(view, newProgress)
            }
        }

        override fun onReceivedTitle(view: WebView?, title: String?) {
            if (origChrome != null) {
                origChrome.onReceivedTitle(view, title)
            } else {
                super.onReceivedTitle(view, title)
            }
        }
    }

    override fun onPause() {
        stopGyroSteerSensor()
        super.onPause()
    }

    override fun onDestroy() {
        stopGyroSteerSensor()
        exitCustomFullscreen()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun getCurrentDisplayRotation(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.rotation ?: Surface.ROTATION_0
            } else {
                val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
            }
        } catch (_: Exception) {
            Surface.ROTATION_0
        }
    }

    private fun hasGyroSteerHardware(): Boolean {
        return try {
            val sm = (gyroSensorManager ?: getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
                ?.also { gyroSensorManager = it } ?: return false
            sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null ||
                sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null ||
                sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
        } catch (_: Exception) {
            false
        }
    }

    private fun startGyroSteerSensor(recenter: Boolean = true): Boolean {
        return try {
            val sm = (gyroSensorManager ?: getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
                ?.also { gyroSensorManager = it } ?: return false
            val sensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                ?: return false
            sm.unregisterListener(gyroSensorListener)
            if (recenter) {
                gyroRawAngleDeg = 0f
                gyroZeroAngleDeg = 0f
            }
            gyroActive = true
            val ok = sm.registerListener(gyroSensorListener, sensor, SensorManager.SENSOR_DELAY_GAME)
            if (!ok) {
                gyroActive = false
            }
            ok
        } catch (_: Exception) {
            gyroActive = false
            false
        }
    }

    private fun stopGyroSteerSensor() {
        gyroActive = false
        try {
            gyroSensorManager?.unregisterListener(gyroSensorListener)
        } catch (_: Exception) {
        }
    }

    private fun recenterGyroSteer() {
        gyroZeroAngleDeg = gyroRawAngleDeg
    }

    private fun getGyroSteerRelativeDeg(): Float {
        if (!gyroActive) return 0f
        var diff = gyroRawAngleDeg - gyroZeroAngleDeg
        while (diff > 180f) diff -= 360f
        while (diff < -180f) diff += 360f
        return diff
    }

    private fun enterCustomFullscreen(view: View, callback: WebChromeClient.CustomViewCallback?) {
        runOnUiThread {
            if (customFullscreenView != null) {
                try { callback?.onCustomViewHidden() } catch (_: Exception) {}
                return@runOnUiThread
            }
            customFullscreenView = view
            customViewCallback = callback
            val container = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                isClickable = true
                isFocusable = true
                addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
            customFullscreenContainer = container
            try {
                (window.decorView as? ViewGroup)?.addView(
                    container,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                val controller = WindowInsetsControllerCompat(window, window.decorView)
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
                fullscreenBackCallback.isEnabled = true
            } catch (_: Exception) {
            }
        }
    }

    private fun exitCustomFullscreen() {
        runOnUiThread {
            val container = customFullscreenContainer
            val cb = customViewCallback
            customFullscreenView = null
            customFullscreenContainer = null
            customViewCallback = null
            fullscreenBackCallback.isEnabled = false
            if (container != null) {
                try {
                    container.removeAllViews()
                    (window.decorView as? ViewGroup)?.removeView(container)
                } catch (_: Exception) {
                }
            }
            if (cb != null) {
                try { cb.onCustomViewHidden() } catch (_: Exception) {}
            }
            try {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                val controller = WindowInsetsControllerCompat(window, window.decorView)
                controller.show(WindowInsetsCompat.Type.systemBars())
            } catch (_: Exception) {
            }
        }
    }

    private fun sanitizeDownloadFilename(raw: String): String {
        val base = raw.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[\\x00-\\x1F:*?\"<>|]"), "_")
            .replace("..", "_")
            .trim()
        return base.ifEmpty { "download_${System.currentTimeMillis()}" }
    }

    private fun guessMimeType(filename: String, headerMime: String?): String {
        val ext = filename.substringAfterLast('.', "").lowercase()
        val explicit = when (ext) {
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "doc" -> "application/msword"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "xls" -> "application/vnd.ms-excel"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "ppt" -> "application/vnd.ms-powerpoint"
            "odt" -> "application/vnd.oasis.opendocument.text"
            "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
            "odp" -> "application/vnd.oasis.opendocument.presentation"
            "pdf" -> "application/pdf"
            "epub" -> "application/epub+zip"
            "rtf" -> "application/rtf"
            "csv" -> "text/csv"
            "zip" -> "application/zip"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            else -> ""
        }
        if (explicit.isNotEmpty()) return explicit
        val cleanHeader = headerMime?.substringBefore(';')?.trim().orEmpty()
        if (cleanHeader.isNotEmpty() && cleanHeader != "application/octet-stream") {
            return cleanHeader
        }
        if (ext.isNotEmpty()) {
            val fromMap = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            if (!fromMap.isNullOrBlank()) return fromMap
        }
        return if (cleanHeader.isNotEmpty()) cleanHeader else "application/octet-stream"
    }

    private fun pruneOpenCacheDir() {
        try {
            val now = System.currentTimeMillis()
            val maxAgeMs = 86_400_000L
            val maxBytes = 256L * 1024L * 1024L
            val roots = listOfNotNull(
                File(cacheDir, "open_cache"),
                File(filesDir, "open_docs"),
                getExternalFilesDir("open_docs")
            )
            for (rootDir in roots) {
                if (!rootDir.exists() || !rootDir.isDirectory) continue
                val files = mutableListOf<File>()
                fun collect(dir: File) {
                    dir.listFiles()?.forEach { f ->
                        if (f.isDirectory) collect(f) else files.add(f)
                    }
                }
                collect(rootDir)
                val kept = mutableListOf<File>()
                var total = 0L
                for (f in files) {
                    if (now - f.lastModified() > maxAgeMs) {
                        try { f.delete() } catch (_: Exception) {}
                    } else {
                        kept.add(f)
                        total += f.length()
                    }
                }
                if (total > maxBytes) {
                    kept.sortBy { it.lastModified() }
                    for (f in kept) {
                        if (total <= maxBytes) break
                        val sz = f.length()
                        if (try { f.delete() } catch (_: Exception) { false }) {
                            total -= sz
                        }
                    }
                }
                fun removeEmpty(dir: File) {
                    dir.listFiles()?.forEach { child ->
                        if (child.isDirectory) {
                            removeEmpty(child)
                            if (child.listFiles()?.isEmpty() == true) {
                                try { child.delete() } catch (_: Exception) {}
                            }
                        }
                    }
                }
                removeEmpty(rootDir)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val cutoffSec = (now - maxAgeMs) / 1000L
                    contentResolver.delete(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND ${MediaStore.Downloads.DATE_MODIFIED} < ?",
                        arrayOf("%MyServer/Opened%", cutoffSec.toString())
                    )
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    fun openWithExternalApp(url: String, filename: String, authToken: String) {
        val safeName = sanitizeDownloadFilename(filename)
        runOnUiThread {
            try {
                Toast.makeText(applicationContext, "Opening $safeName...", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
        Thread {
            var conn: HttpURLConnection? = null
            var partFile: File? = null
            var pendingMediaUri: Uri? = null
            try {
                pruneOpenCacheDir()
                val maxCacheBytes = 256L * 1024L * 1024L
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 60000
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    if (authToken.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $authToken")
                    }
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val contentLen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    conn.contentLengthLong
                } else {
                    conn.contentLength.toLong()
                }
                if (contentLen > maxCacheBytes) {
                    runOnUiThread {
                        Toast.makeText(
                            applicationContext,
                            "File is too large (> 256 MB) to open directly. Use Download instead.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@Thread
                }
                val mimeType = guessMimeType(safeName, conn.contentType)
                val buf = ByteArray(65536)
                var written = 0L
                var launchUri: Uri? = null
                var isMediaStoreUri = false

                // On Android 10+, save to public MediaStore Downloads/MyServer/Opened so strict Office apps
                // (Microsoft 365 / Word / PowerPoint / Excel) can read the document directly without rejecting app cache URIs.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        val relPath = Environment.DIRECTORY_DOWNLOADS + "/MyServer/Opened"
                        try {
                            contentResolver.delete(
                                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                                arrayOf(safeName, "%MyServer/Opened%")
                            )
                        } catch (_: Exception) {
                        }
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                            put(MediaStore.Downloads.MIME_TYPE, mimeType)
                            put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val inserted = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        if (inserted != null) {
                            pendingMediaUri = inserted
                            val outStream = contentResolver.openOutputStream(inserted)
                            if (outStream != null) {
                                outStream.use { out ->
                                    conn.inputStream.use { inp ->
                                        while (true) {
                                            val n = inp.read(buf)
                                            if (n <= 0) break
                                            written += n.toLong()
                                            if (written > maxCacheBytes) {
                                                throw IllegalStateException("File exceeds 256 MB limit")
                                            }
                                            out.write(buf, 0, n)
                                        }
                                        out.flush()
                                    }
                                }
                                val doneVals = ContentValues().apply {
                                    put(MediaStore.Downloads.IS_PENDING, 0)
                                }
                                contentResolver.update(inserted, doneVals, null, null)
                                pendingMediaUri = null
                                launchUri = inserted
                                isMediaStoreUri = true
                            } else {
                                try { contentResolver.delete(inserted, null, null) } catch (_: Exception) {}
                                pendingMediaUri = null
                            }
                        }
                    } catch (_: Exception) {
                        pendingMediaUri?.let { u ->
                            try { contentResolver.delete(u, null, null) } catch (_: Exception) {}
                        }
                        pendingMediaUri = null
                    }
                }

                if (launchUri == null) {
                    val keyHash = Integer.toHexString(url.hashCode())
                    val baseOpenDir = getExternalFilesDir("open_docs") ?: File(filesDir, "open_docs")
                    val targetDir = File(baseOpenDir, keyHash)
                    if (!targetDir.exists()) targetDir.mkdirs()
                    val destFile = File(targetDir, safeName)
                    val tmp = File(targetDir, ".open_${System.currentTimeMillis()}.part")
                    partFile = tmp
                    written = 0L
                    FileOutputStream(tmp).use { out ->
                        conn.inputStream.use { inp ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                written += n.toLong()
                                if (written > maxCacheBytes) {
                                    throw IllegalStateException("File exceeds 256 MB cache limit")
                                }
                                out.write(buf, 0, n)
                            }
                            out.flush()
                        }
                    }
                    if (destFile.exists()) {
                        try { destFile.delete() } catch (_: Exception) {}
                    }
                    if (!tmp.renameTo(destFile)) {
                        tmp.copyTo(destFile, overwrite = true)
                        tmp.delete()
                    }
                    partFile = null
                    if (written <= 0L || !destFile.exists() || destFile.length() <= 0L) {
                        throw IllegalStateException("Downloaded file is empty")
                    }
                    launchUri = FileProvider.getUriForFile(
                        this,
                        "$packageName.myserverfileprovider",
                        destFile
                    )
                }

                val targetUri = launchUri!!
                if (written <= 0L) {
                    throw IllegalStateException("Downloaded file is empty")
                }
                val grantFlags = if (isMediaStoreUri) {
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                } else {
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                }
                val grantUriToResolvers = { targetIntent: Intent ->
                    if (!isMediaStoreUri) {
                        try {
                            val resList = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                packageManager.queryIntentActivities(
                                    targetIntent,
                                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                                )
                            } else {
                                @Suppress("DEPRECATION")
                                packageManager.queryIntentActivities(targetIntent, PackageManager.MATCH_DEFAULT_ONLY)
                            }
                            for (ri in resList) {
                                val pkg = ri.activityInfo?.packageName
                                if (!pkg.isNullOrBlank()) {
                                    grantUriPermission(pkg, targetUri, grantFlags)
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
                runOnUiThread {
                    try {
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(targetUri, mimeType)
                            clipData = ClipData.newRawUri(safeName, targetUri)
                            addFlags(grantFlags or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        grantUriToResolvers(viewIntent)
                        val chooser = Intent.createChooser(viewIntent, "Open with").apply {
                            clipData = ClipData.newRawUri(safeName, targetUri)
                            addFlags(grantFlags or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(chooser)
                    } catch (_: Exception) {
                        try {
                            val fallback = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(targetUri, "*/*")
                                clipData = ClipData.newRawUri(safeName, targetUri)
                                addFlags(grantFlags or Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            grantUriToResolvers(fallback)
                            val fallbackChooser = Intent.createChooser(fallback, "Open with").apply {
                                clipData = ClipData.newRawUri(safeName, targetUri)
                                addFlags(grantFlags or Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(fallbackChooser)
                        } catch (_: Exception) {
                            Toast.makeText(
                                applicationContext,
                                "No app found to open $safeName",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            } catch (e: Exception) {
                try { partFile?.delete() } catch (_: Exception) {}
                pendingMediaUri?.let { u ->
                    try { contentResolver.delete(u, null, null) } catch (_: Exception) {}
                }
                val reason = e.message?.take(80).orEmpty()
                runOnUiThread {
                    try {
                        val msg = if (reason.isNotEmpty()) "Failed to open $safeName: $reason" else "Could not open $safeName"
                        Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
                    } catch (_: Exception) {
                    }
                }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun ensureDownloadNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(DOWNLOAD_CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    DOWNLOAD_CHANNEL_ID,
                    "Downloads",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(ch)
            }
        } catch (_: Exception) {
        }
    }

    private fun postDownloadCompleteNotification(filename: String, savedUri: Uri?, mimeType: String) {
        try {
            ensureDownloadNotificationChannel()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val builder = NotificationCompat.Builder(this, DOWNLOAD_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Download complete")
                .setContentText("$filename saved to Downloads/MyServer")
                .setAutoCancel(true)
            if (savedUri != null) {
                val openIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(savedUri, mimeType)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pi = PendingIntent.getActivity(
                    this,
                    downloadNotifSeq.incrementAndGet(),
                    openIntent,
                    flags
                )
                builder.setContentIntent(pi)
            }
            nm.notify(downloadNotifSeq.incrementAndGet(), builder.build())
        } catch (_: Exception) {
        }
    }

    fun startNativeDownload(
        url: String,
        filename: String,
        authToken: String,
        postJsonBody: String? = null,
        openAfter: Boolean = false
    ) {
        val initialName = sanitizeDownloadFilename(filename)
        runOnUiThread {
            try {
                Toast.makeText(applicationContext, "Downloading $initialName...", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
        Thread {
            var conn: HttpURLConnection? = null
            var pendingUri: Uri? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 60000
                    instanceFollowRedirects = true
                    if (authToken.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $authToken")
                    }
                    if (postJsonBody != null) {
                        requestMethod = "POST"
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        val bodyBytes = postJsonBody.toByteArray(Charsets.UTF_8)
                        setFixedLengthStreamingMode(bodyBytes.size)
                        outputStream.use { it.write(bodyBytes) }
                    } else {
                        requestMethod = "GET"
                    }
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val disp = conn.getHeaderField("Content-Disposition")
                val resolvedName = if (filename.isBlank() || filename == "download") {
                    sanitizeDownloadFilename(URLUtil.guessFileName(url, disp, conn.contentType))
                } else {
                    initialName
                }
                val mimeType = guessMimeType(resolvedName, conn.contentType)
                val buf = ByteArray(65536)
                var savedUri: Uri? = null

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, resolvedName)
                        put(MediaStore.Downloads.MIME_TYPE, mimeType)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MyServer")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("MediaStore insert failed")
                    pendingUri = uri
                    val outStream = contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("MediaStore output stream failed")
                    outStream.use { out ->
                        conn.inputStream.use { inp ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                            out.flush()
                        }
                    }
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    contentResolver.update(uri, doneValues, null, null)
                    pendingUri = null
                    savedUri = uri
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "MyServer"
                    )
                    if (!dir.exists()) dir.mkdirs()
                    var outFile = File(dir, resolvedName)
                    if (outFile.exists()) {
                        val dot = resolvedName.lastIndexOf('.')
                        val stem = if (dot > 0) resolvedName.substring(0, dot) else resolvedName
                        val ext = if (dot > 0) resolvedName.substring(dot) else ""
                        outFile = File(dir, "${stem}_${System.currentTimeMillis()}$ext")
                    }
                    FileOutputStream(outFile).use { out ->
                        conn.inputStream.use { inp ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                            out.flush()
                        }
                    }
                }

                postDownloadCompleteNotification(resolvedName, savedUri, mimeType)
                runOnUiThread {
                    try {
                        Toast.makeText(
                            applicationContext,
                            "Saved to Downloads/MyServer/$resolvedName",
                            Toast.LENGTH_SHORT
                        ).show()
                        if (openAfter && savedUri != null) {
                            val openIntent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(savedUri, mimeType)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(openIntent)
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
                if (pendingUri != null) {
                    try { contentResolver.delete(pendingUri, null, null) } catch (_: Exception) {}
                }
                runOnUiThread {
                    try {
                        Toast.makeText(applicationContext, "Download failed", Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                    }
                }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.start()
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
        fun enterGamepadLandscape() {
            activity.runOnUiThread {
                try {
                    activity.gamepadBackCallback.isEnabled = true
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
                    controller.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun exitGamepadLandscape() {
            activity.stopGyroSteerSensor()
            activity.runOnUiThread {
                activity.gamepadBackCallback.isEnabled = false
                activity.exitGamepadLandscapeInternal()
            }
        }

        @JavascriptInterface
        fun hasGyroSteer(): Boolean {
            return activity.hasGyroSteerHardware()
        }

        @JavascriptInterface
        fun startGyroSteer(recenter: Boolean): Boolean {
            return activity.startGyroSteerSensor(recenter)
        }

        @JavascriptInterface
        fun stopGyroSteer() {
            activity.stopGyroSteerSensor()
        }

        @JavascriptInterface
        fun recenterGyroSteer() {
            activity.recenterGyroSteer()
        }

        @JavascriptInterface
        fun getGyroSteerDeg(): Float {
            return activity.getGyroSteerRelativeDeg()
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
        fun setSecondaryBackendUrl(url: String) {
            ClipboardSyncClient.setSecondaryBackendUrl(activity, url)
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
        fun getAppVersion(): String {
            return try {
                val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    activity.packageManager.getPackageInfo(
                        activity.packageName,
                        PackageManager.PackageInfoFlags.of(0L)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    activity.packageManager.getPackageInfo(activity.packageName, 0)
                }
                (pInfo.versionName ?: "").trim()
            } catch (_: Exception) {
                ""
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
        fun downloadFile(url: String, filename: String, authToken: String) {
            activity.startNativeDownload(url = url, filename = filename, authToken = authToken)
        }

        @JavascriptInterface
        fun downloadAndOpenFile(url: String, filename: String, authToken: String) {
            activity.startNativeDownload(
                url = url,
                filename = filename,
                authToken = authToken,
                openAfter = true
            )
        }

        @JavascriptInterface
        fun openWithExternalApp(url: String, filename: String, authToken: String) {
            activity.openWithExternalApp(url = url, filename = filename, authToken = authToken)
        }

        @JavascriptInterface
        fun openNativeVideoPlayer(
            backendOriginUrl: String,
            authToken: String,
            playlistJson: String,
            startIndex: Int
        ) {
            activity.runOnUiThread {
                try {
                    val intent = Intent(activity, NativeVideoPlayerActivity::class.java).apply {
                        putExtra(NativeVideoPlayerActivity.EXTRA_BACKEND_ORIGIN, backendOriginUrl)
                        putExtra(NativeVideoPlayerActivity.EXTRA_AUTH_TOKEN, authToken)
                        putExtra(NativeVideoPlayerActivity.EXTRA_PLAYLIST_JSON, playlistJson)
                        putExtra(NativeVideoPlayerActivity.EXTRA_START_INDEX, startIndex)
                    }
                    activity.startActivity(intent)
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun downloadZip(url: String, pathsJson: String, filename: String, authToken: String) {
            activity.startNativeDownload(
                url = url,
                filename = filename,
                authToken = authToken,
                postJsonBody = pathsJson
            )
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
