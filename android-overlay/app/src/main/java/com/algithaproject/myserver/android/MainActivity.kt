package com.algithaproject.myserver.android

import android.Manifest
import android.annotation.TargetApi
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.media.ThumbnailUtils
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.http.SslError
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import android.util.LruCache
import android.util.Size
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class MainActivity : TauriActivity() {

    companion object {
        private const val REQ_MEDIA_PERMS = 4108
        private const val REQ_BACKUP_TREE_PICKER = 4115
        private const val REQ_AUDIO_RECORD_PERM = 4119
        private const val REQ_CAMERA_PERM = 4120
        private const val REQ_SCREEN_CAPTURE = 4125
        private const val REQ_MLKIT_DOC_SCANNER = 4135
        private const val REQ_MOBILE_SHARE_TREE_PICKER = 9304
        private const val DOWNLOAD_CHANNEL_ID = "myserver_downloads"
        private val downloadNotifSeq = AtomicInteger(5200)
        private val sharedLocalThumbCache = LruCache<String, String>(48)
        private val sharedLocalFsExecutor = Executors.newFixedThreadPool(2)
        private val sharedLocalThumbExecutor = Executors.newSingleThreadExecutor()
        private class TransferSession(
            val cancelled: AtomicBoolean = AtomicBoolean(false),
            val activeConn: AtomicReference<HttpURLConnection?> = AtomicReference(null)
        )
        private val activeTransferSessions = java.util.Collections.synchronizedSet(LinkedHashSet<TransferSession>())
        @Volatile internal var activeMainRef: java.lang.ref.WeakReference<MainActivity>? = null
        @Volatile private var selfUpdateInFlight: Boolean = false
        @Volatile private var selfUpdateCancelRequested: Boolean = false
        @Volatile private var activeSelfUpdateConn: HttpURLConnection? = null
        @Volatile private var activeSelfUpdateSessionId: Int = -1
        @Volatile private var pendingSelfUpdateWaitingPerm: Boolean = false
        @Volatile private var pendingSelfUpdateArgs: Triple<String, String, String>? = null
        @Volatile private var pendingScreenHostConfigJson: String = "{}"
        private val AUDIO_COVER_SIDECARS = arrayOf(
            "cover.jpg", "cover.jpeg", "cover.png", "cover.webp",
            "folder.jpg", "folder.jpeg", "folder.png", "folder.webp",
            "album.jpg", "album.jpeg", "album.png", "front.jpg", "artwork.jpg"
        )
        private val AUDIO_ART_LOCKS = ConcurrentHashMap<String, Any>()
        private val AUDIO_ART_SEM = Semaphore(2)

        fun dispatchNativeMediaAction(action: String, seekSec: Double = -1.0) {
            val act = activeMainRef?.get() ?: return
            act.runOnUiThread {
                try {
                    val js = if (seekSec >= 0.0) {
                        "window.MusicPlayerUI && window.MusicPlayerUI.onNativeMediaAction && window.MusicPlayerUI.onNativeMediaAction(${JSONObject.quote(action)}, $seekSec);"
                    } else {
                        "window.MusicPlayerUI && window.MusicPlayerUI.onNativeMediaAction && window.MusicPlayerUI.onNativeMediaAction(${JSONObject.quote(action)});"
                    }
                    act.activeWebView?.evaluateJavascript(js, null)
                } catch (_: Throwable) {}
            }
        }

        internal fun hasMusicStoragePerm(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }
        }

        internal fun collectAllowedLocalRoots(context: Context): List<File> {
            val roots = mutableListOf<File>()
            try {
                val primary = Environment.getExternalStorageDirectory()
                if (primary != null && primary.exists()) roots.add(primary.canonicalFile)
            } catch (_: Throwable) {}
            try {
                context.getExternalFilesDirs(null).forEach { dir ->
                    if (dir == null) return@forEach
                    val p = dir.absolutePath
                    val idx = p.indexOf("/Android/")
                    if (idx > 0) {
                        val rootDir = File(p.substring(0, idx))
                        if (rootDir.exists() && rootDir.isDirectory) {
                            val c = rootDir.canonicalFile
                            if (roots.none { it.absolutePath == c.absolutePath }) roots.add(c)
                        }
                    }
                }
            } catch (_: Throwable) {}
            return roots
        }

        private fun audioArtCacheKey(file: File): String {
            val md = MessageDigest.getInstance("MD5")
            val sig = "art_v2|${file.absolutePath}|${file.length()}|${file.lastModified()}"
            val digest = md.digest(sig.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        private fun decodeDownsampledBitmap(bytes: ByteArray, maxSize: Int): Bitmap? {
            if (bytes.isEmpty()) return null
            return try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                var sample = 1
                while (bounds.outWidth / sample > maxSize * 2 && bounds.outHeight / sample > maxSize * 2) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
                val biggest = maxOf(bmp.width, bmp.height)
                if (biggest > maxSize) {
                    val scale = maxSize.toFloat() / biggest.toFloat()
                    val scaled = Bitmap.createScaledBitmap(
                        bmp,
                        maxOf(1, (bmp.width * scale).toInt()),
                        maxOf(1, (bmp.height * scale).toInt()),
                        true
                    )
                    if (scaled !== bmp) bmp.recycle()
                    scaled
                } else {
                    bmp
                }
            } catch (_: Throwable) {
                null
            }
        }

        private fun extractEmbeddedOrSidecarAudioArtBytes(file: File): ByteArray? {
            val embedded: ByteArray? = try {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(file.absolutePath)
                    mmr.embeddedPicture
                } finally {
                    try { mmr.release() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
                null
            }
            if (embedded != null && embedded.isNotEmpty() && embedded.size <= 12 * 1024 * 1024) {
                return embedded
            }
            val parent = file.parentFile
            if (parent != null && parent.isDirectory) {
                for (name in AUDIO_COVER_SIDECARS) {
                    val sc = File(parent, name)
                    if (sc.isFile && sc.length() in 1L..(12L * 1024L * 1024L)) {
                        try {
                            return sc.readBytes()
                        } catch (_: Throwable) {}
                    }
                }
            }
            return null
        }

        fun resolveOrBuildLocalAudioArtFile(context: Context, rawPath: String, maxSize: Int = 1280): File? {
            if (rawPath.isBlank() || !hasMusicStoragePerm(context)) return null
            val cap = maxSize.coerceIn(64, 1280)
            val target = try { File(rawPath).canonicalFile } catch (_: Throwable) { return null }
            val roots = collectAllowedLocalRoots(context)
            val allowed = roots.any { r ->
                target.absolutePath == r.absolutePath ||
                    target.absolutePath.startsWith(r.absolutePath.trimEnd('/') + "/")
            }
            if (!allowed || !target.exists() || !target.isFile) return null
            val cacheDir = File(context.cacheDir, "music_art")
            if (!cacheDir.exists()) {
                try { cacheDir.mkdirs() } catch (_: Throwable) {}
            }
            val key = try { audioArtCacheKey(target) } catch (_: Throwable) { return null }
            val hdFile = File(cacheDir, "$key.jpg")
            val jpgFile = if (cap >= 1280) hdFile else File(cacheDir, "${key}_${cap}.jpg")
            val noArtFile = File(cacheDir, "$key.noart")
            if (jpgFile.isFile && jpgFile.length() > 0L) return jpgFile
            if (noArtFile.isFile) return null
            if (AUDIO_ART_LOCKS.size > 512) {
                try { AUDIO_ART_LOCKS.clear() } catch (_: Throwable) {}
            }
            val lockKey = if (cap >= 1280) key else "${key}_${cap}"
            val keyLock = AUDIO_ART_LOCKS.computeIfAbsent(lockKey) { Any() }
            synchronized(keyLock) {
                if (jpgFile.isFile && jpgFile.length() > 0L) return jpgFile
                if (noArtFile.isFile) return null
                AUDIO_ART_SEM.acquire()
                try {
                    if (jpgFile.isFile && jpgFile.length() > 0L) return jpgFile
                    if (noArtFile.isFile) return null
                    val rawBytes = if (cap < 1280 && hdFile.isFile && hdFile.length() > 0L) {
                        try { hdFile.readBytes() } catch (_: Throwable) { extractEmbeddedOrSidecarAudioArtBytes(target) }
                    } else {
                        extractEmbeddedOrSidecarAudioArtBytes(target)
                    }
                    if (rawBytes == null || rawBytes.isEmpty()) {
                        try { noArtFile.createNewFile() } catch (_: Throwable) {}
                        return null
                    }
                    val bmp = decodeDownsampledBitmap(rawBytes, cap)
                    if (bmp == null) {
                        try { noArtFile.createNewFile() } catch (_: Throwable) {}
                        return null
                    }
                    val tmp = File(cacheDir, "${lockKey}.tmp")
                    val quality = if (cap >= 1024) 92 else 84
                    return try {
                        FileOutputStream(tmp).use { fos ->
                            bmp.compress(Bitmap.CompressFormat.JPEG, quality, fos)
                            fos.flush()
                        }
                        bmp.recycle()
                        if (tmp.renameTo(jpgFile)) jpgFile else {
                            try { tmp.delete() } catch (_: Throwable) {}
                            null
                        }
                    } catch (_: Throwable) {
                        try { bmp.recycle() } catch (_: Throwable) {}
                        try { tmp.delete() } catch (_: Throwable) {}
                        null
                    }
                } finally {
                    AUDIO_ART_SEM.release()
                }
            }
        }

        fun loadLocalAudioArtBitmap(context: Context, rawPath: String, maxSize: Int = 256): Bitmap? {
            val cachedFile = resolveOrBuildLocalAudioArtFile(context, rawPath) ?: return null
            return try {
                val bytes = cachedFile.readBytes()
                decodeDownsampledBitmap(bytes, maxSize)
            } catch (_: Throwable) {
                null
            }
        }

        fun loadLocalApkIconBitmap(context: Context, apkPath: String, maxSize: Int = 144): Bitmap? {
            return try {
                val pm = context.packageManager
                val pkgInfo = pm.getPackageArchiveInfo(apkPath, 0) ?: return null
                val appInfo = pkgInfo.applicationInfo ?: return null
                appInfo.sourceDir = apkPath
                appInfo.publicSourceDir = apkPath
                val drawable = appInfo.loadIcon(pm) ?: return null
                val targetSize = maxSize.coerceIn(48, 192)
                val bmp = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(bmp)
                drawable.setBounds(0, 0, targetSize, targetSize)
                drawable.draw(canvas)
                bmp
            } catch (_: Throwable) {
                null
            }
        }
    }

    private var lastFallbackBackMs: Long = 0L

    internal var activeWebView: WebView? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var audioDeviceCallbackRegistered: Boolean = false
    private var audioDeviceCb: AudioDeviceCallback? = null
    private val audioOutputHandler = Handler(Looper.getMainLooper())
    private val audioOutputNotifyDebouncer = Runnable { notifyWebViewAudioOutputChanged() }
    @Volatile private var nativeCalCapturing: Boolean = false
    @Volatile private var nativeCalAbortRequested: Boolean = false
    @Volatile private var nativeCalThread: Thread? = null
    @Volatile private var lastNativeCalPayloadJson: String = ""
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
    @Volatile
    private var gyroFilteredRelativeDeg: Float = 0f
    @Volatile
    private var gyroDisplayRotationCached: Int = Surface.ROTATION_0
    @Volatile
    private var gyroLastRotCheckNs: Long = 0L
    @Volatile
    private var gyroFilterMinCutoff: Float = 4.5f
    @Volatile
    private var gyroFilterBeta: Float = 0.08f
    private var gyroEuroInitialized: Boolean = false
    private var gyroEuroLastTsNs: Long = 0L
    private var gyroEuroPrevRaw: Float = 0f
    private var gyroEuroPrevFiltered: Float = 0f
    private var gyroEuroPrevDx: Float = 0f
    private val gyroRotMat = FloatArray(9)
    private val gyroAdjMat = FloatArray(9)
    private val gyroSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (!gyroActive || event == null) return
            val tsNs = event.timestamp
            if (tsNs - gyroLastRotCheckNs > 250_000_000L || gyroLastRotCheckNs == 0L) {
                gyroLastRotCheckNs = tsNs
                gyroDisplayRotationCached = getCurrentDisplayRotation()
            }
            val angleDeg: Float = when (event.sensor.type) {
                Sensor.TYPE_GAME_ROTATION_VECTOR,
                Sensor.TYPE_ROTATION_VECTOR -> {
                    try {
                        SensorManager.getRotationMatrixFromVector(gyroRotMat, event.values)
                    } catch (_: Exception) {
                        return
                    }
                    when (gyroDisplayRotationCached) {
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
                    val (rx, ry) = when (gyroDisplayRotationCached) {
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
            if (!angleDeg.isFinite()) return
            gyroRawAngleDeg = angleDeg

            var relDeg = angleDeg - gyroZeroAngleDeg
            while (relDeg > 180f) relDeg -= 360f
            while (relDeg < -180f) relDeg += 360f

            val minCut = gyroFilterMinCutoff
            if (minCut <= 0f) {
                gyroFilteredRelativeDeg = relDeg
                gyroEuroInitialized = false
                return
            }

            if (!gyroEuroInitialized || gyroEuroLastTsNs == 0L || tsNs <= gyroEuroLastTsNs) {
                gyroEuroInitialized = true
                gyroEuroLastTsNs = tsNs
                gyroEuroPrevRaw = relDeg
                gyroEuroPrevFiltered = relDeg
                gyroEuroPrevDx = 0f
                gyroFilteredRelativeDeg = relDeg
                return
            }

            val dt = ((tsNs - gyroEuroLastTsNs).toDouble() * 1e-9).coerceIn(0.001, 0.1)
            gyroEuroLastTsNs = tsNs

            // One-Euro adaptive low-pass filter executed directly at native 200-400Hz sensor cadence
            val dx = (relDeg - gyroEuroPrevRaw) / dt.toFloat()
            gyroEuroPrevRaw = relDeg
            val alphaD = oneEuroAlpha(dt, 1.0)
            val edx = alphaD * dx + (1.0f - alphaD) * gyroEuroPrevDx
            gyroEuroPrevDx = edx

            val cutoff = minCut.toDouble() + gyroFilterBeta.toDouble() * kotlin.math.abs(edx.toDouble())
            val alphaX = oneEuroAlpha(dt, cutoff)
            val filtered = alphaX * relDeg + (1.0f - alphaX) * gyroEuroPrevFiltered
            gyroEuroPrevFiltered = filtered
            gyroFilteredRelativeDeg = filtered
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        }
    }

    private fun oneEuroAlpha(dtSec: Double, cutoffHz: Double): Float {
        val tau = 1.0 / (2.0 * kotlin.math.PI * cutoffHz.coerceAtLeast(0.1))
        return (1.0 / (1.0 + tau / dtSec)).toFloat()
    }

    private val udpSessionGen = AtomicInteger(0)
    private val udpActive = AtomicBoolean(false)
    private val udpConfirmed = AtomicBoolean(false)
    private val udpConfirmedHost = AtomicReference<String>("")
    private val udpTargetAddr = AtomicReference<InetAddress?>(null)
    private val udpSeq = AtomicInteger(0)
    @Volatile
    private var udpLastPongNs: Long = 0L
    @Volatile
    private var udpSocket: DatagramSocket? = null
    @Volatile
    private var udpKeyBytes: ByteArray? = null
    @Volatile
    private var udpPort: Int = 0
    @Volatile
    private var udpCandidateIps: List<String> = emptyList()
    private val udpWakeLock = Object()
    private val udpPendingEventQueue = ArrayDeque<ByteArray>(32)
    private var udpPendingGamepadBody: ByteArray? = null
    private var udpPendingRelease: Boolean = false
    private var udpPendingMoveDx: Int = 0
    private var udpPendingMoveDy: Int = 0
    private var udpPendingScrollDx: Int = 0
    private var udpPendingScrollDy: Int = 0
    private var udpPendingZoomDelta: Int = 0
    private val udpPendingPacketQueue = ArrayDeque<Pair<Byte, ByteArray>>(32)
    private val udpPendingLaserQueue = ArrayDeque<Int>(16)
    private var udpPendingLaserDx: Int = 0
    private var udpPendingLaserDy: Int = 0
    private var udpLastButtonSig: Int = 0
    private var udpLastSentBody: ByteArray? = null
    private var udpEchoRemaining: Int = 0
    private var udpLastTxNs: Long = 0L
    private var udpSenderThread: Thread? = null
    private var udpRecvThread: Thread? = null
    private var remoteWifiLock: WifiManager.WifiLock? = null
    @Volatile
    private var remoteKeepAwakeActive: Boolean = false
    @Volatile
    private var airMouseMode: Int = 0  // 0 = off, 1 = cursor, 2 = laser
    @Volatile
    private var airMouseSensitivity: Float = 1.4f
    @Volatile
    private var airMouseFreezeUntilNs: Long = 0L
    private var airMouseLastTsNs: Long = 0L
    private var airMouseLastRotCheckNs: Long = 0L
    private var airMouseDispRotCached: Int = Surface.ROTATION_0
    private var airMouseEuroInit: Boolean = false
    private var airMousePrevRawX: Float = 0f
    private var airMousePrevRawY: Float = 0f
    private var airMousePrevFiltX: Float = 0f
    private var airMousePrevFiltY: Float = 0f
    private var airMousePrevDx: Float = 0f
    private var airMousePrevDy: Float = 0f
    private var airMouseFracX: Float = 0f
    private var airMouseFracY: Float = 0f
    private var airMouseRotPrevValid: Boolean = false
    @Volatile
    private var airMouseUpDevX: Float = 0f
    @Volatile
    private var airMouseUpDevY: Float = 0f
    @Volatile
    private var airMouseUpDevZ: Float = 1f
    @Volatile
    private var airMouseHasOrient: Boolean = false
    @Volatile
    private var airMouseHasGyroHardware: Boolean = false
    private val airMouseGravMat = FloatArray(9)
    private val airMouseRotCurr = FloatArray(9)
    private val airMouseRotPrev = FloatArray(9)
    private val airMouseWsLock = Object()
    private var airMouseWsDeltaX: Int = 0
    private var airMouseWsDeltaY: Int = 0
    private val appBackCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            val wv = activeWebView
            if (wv == null) {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
                return
            }
            wv.post {
                wv.evaluateJavascript(
                    "if(typeof window.__handleNativeBack==='function'){window.__handleNativeBack();'handled';}else{'missing';}"
                ) { result ->
                    if (result != null && result.contains("missing")) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastFallbackBackMs < 2000L) {
                            finish()
                        } else {
                            lastFallbackBackMs = now
                            try {
                                Toast.makeText(this@MainActivity, "Press back again to exit", Toast.LENGTH_SHORT).show()
                            } catch (_: Exception) {}
                        }
                    }
                }
            }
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
        installGlobalCrashDiagnostics()
        try {
            Os.setenv("MYSERVER_NATIVE_LIB_DIR", applicationInfo.nativeLibraryDir, true)
        } catch (_: Exception) {
        }

        super.onCreate(savedInstanceState)
        activeMainRef = java.lang.ref.WeakReference(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        applySystemBarAppearance(isLight = true)
        handleIncomingShareIntent(intent)
        requestMissingSyncPermissions()
        Thread { pruneOpenCacheDir() }.start()
        Thread { SelfUpdateReceiver.cleanupCache(applicationContext) }.start()
        Thread { CrashDiagnosticsStore.captureHistoricalProcessExits(applicationContext) }.start()
        Thread {
            try {
                if (ScrcpySessionManager.isAlwaysOnEnabled(applicationContext) &&
                    !ScrcpyShizukuHost.isRunning() &&
                    !ScrcpySessionManager.getSavedHostConfigJson(applicationContext).isNullOrBlank()
                ) {
                    ScrcpyShizukuHost.onStateChanged = { notifyScreenHostStatusChanged() }
                    TurboScreenHostService.startAutoHost(applicationContext)
                }
            } catch (_: Throwable) {
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("open_music_player", false)) {
            activeWebView?.postDelayed({
                try {
                    activeWebView?.evaluateJavascript(
                        "window.MusicPlayerUI && window.MusicPlayerUI.openNowPlaying && window.MusicPlayerUI.openNowPlaying();",
                        null
                    )
                } catch (_: Throwable) {}
            }, 120L)
        }
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        activeMainRef = java.lang.ref.WeakReference(this)
        activeWebView?.let {
            ensureFullscreenChromeClient(it)
            ensureRecoveryWebViewClient(it)
        }
        registerNetworkRouteTracker()
        registerAudioOutputTracker()
        activeWebView?.postDelayed({ notifyWebViewNetworkChanged() }, 350L)
        if (pendingSelfUpdateWaitingPerm && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())) {
            val pending = pendingSelfUpdateArgs
            pendingSelfUpdateWaitingPerm = false
            pendingSelfUpdateArgs = null
            if (pending != null) {
                SelfUpdateReceiver.emitStateToJs("starting", 0, 0L, 0L, "Permission granted, starting update...")
                activeWebView?.postDelayed({
                    try {
                        startSelfUpdateDownload(pending.first, pending.second, pending.third)
                    } catch (_: Throwable) {}
                }, 250L)
            }
        }
        if (remoteKeepAwakeActive || udpActive.get()) {
            acquireRemotePowerLocks()
        }
        if (!ClipboardSyncService.isRunning &&
            ClipboardSyncClient.isAnyBackgroundServiceNeeded(this) &&
            ClipboardSyncClient.getBackendUrl(this).isNotEmpty() &&
            ClipboardSyncClient.getAuthToken(this).isNotEmpty()
        ) {
            val svcIntent = Intent(this, ClipboardSyncService::class.java).apply {
                action = ClipboardSyncService.ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    svcIntent.putExtra(ClipboardSyncService.EXTRA_STARTED_AS_FOREGROUND, true)
                    startForegroundService(svcIntent)
                } else {
                    startService(svcIntent)
                }
            } catch (_: Exception) {
            }
        }
        try {
            if (NativeBackupService.getConfigJson(this).optBoolean("enabled", false)) {
                val bkpIntent = Intent(this, NativeBackupService::class.java).apply {
                    action = NativeBackupService.ACTION_SYNC_SCHEDULE
                }
                startService(bkpIntent)
            }
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_BACKUP_TREE_PICKER && resultCode == RESULT_OK) {
            val treeUri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            val resolvedPath = resolveTreeUriToFilePath(treeUri)
            if (resolvedPath.isNotEmpty()) {
                val jsEsc = JSONObject.quote(resolvedPath)
                activeWebView?.post {
                    activeWebView?.evaluateJavascript(
                        "if(window.__onNativeBackupFolderPicked){window.__onNativeBackupFolderPicked($jsEsc);}",
                        null
                    )
                }
            } else {
                Toast.makeText(this, "Pick a folder inside internal storage (/storage/emulated/0)", Toast.LENGTH_SHORT).show()
            }
        } else if (requestCode == REQ_SCREEN_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                val cfgJson = pendingScreenHostConfigJson
                val svcIntent = Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_START
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                    putExtra(ScreenCaptureService.EXTRA_CONFIG_JSON, cfgJson)
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(svcIntent)
                    } else {
                        startService(svcIntent)
                    }
                    notifyScreenHostStatusChanged()
                } catch (_: Throwable) {
                }
            } else {
                notifyScreenHostStatusChanged()
            }
        } else if (requestCode == REQ_MLKIT_DOC_SCANNER) {
            if (resultCode == RESULT_OK) {
                val scanResult = try {
                    GmsDocumentScanningResult.fromActivityResultIntent(data)
                } catch (_: Throwable) {
                    null
                }
                val pages = scanResult?.pages
                if (pages.isNullOrEmpty()) {
                    dispatchNativeDocScanResult(
                        JSONObject()
                            .put("status", "error")
                            .put("message", "No scanned pages returned")
                            .put("fallback", true)
                    )
                } else {
                    val uris = pages.map { it.imageUri }
                    Thread {
                        try {
                            val dir = File(cacheDir, "mlkit_scans")
                            if (!dir.exists()) dir.mkdirs()
                            val ts = System.currentTimeMillis()
                            val arr = JSONArray()
                            uris.forEachIndexed { idx, uri ->
                                val outFile = File(dir, "scan_${ts}_${idx + 1}.jpg")
                                contentResolver.openInputStream(uri)?.use { inp ->
                                    FileOutputStream(outFile).use { out ->
                                        inp.copyTo(out, bufferSize = 32 * 1024)
                                    }
                                }
                                if (outFile.exists() && outFile.length() > 0L) {
                                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                    try { BitmapFactory.decodeFile(outFile.absolutePath, opts) } catch (_: Throwable) {}
                                    arr.put(
                                        JSONObject()
                                            .put("path", outFile.absolutePath)
                                            .put("name", "Scan_${ts}_${idx + 1}.jpg")
                                            .put("width", opts.outWidth.coerceAtLeast(0))
                                            .put("height", opts.outHeight.coerceAtLeast(0))
                                            .put("size", outFile.length())
                                    )
                                }
                            }
                            if (arr.length() > 0) {
                                dispatchNativeDocScanResult(
                                    JSONObject()
                                        .put("status", "ok")
                                        .put("pages", arr)
                                )
                            } else {
                                dispatchNativeDocScanResult(
                                    JSONObject()
                                        .put("status", "error")
                                        .put("message", "Failed to read scanned pages")
                                        .put("fallback", true)
                                )
                            }
                        } catch (e: Throwable) {
                            dispatchNativeDocScanResult(
                                JSONObject()
                                    .put("status", "error")
                                    .put("message", e.message ?: "Failed to save scanned pages")
                                    .put("fallback", true)
                            )
                        }
                    }.start()
                }
            } else if (resultCode == RESULT_CANCELED) {
                dispatchNativeDocScanResult(JSONObject().put("status", "cancelled"))
            } else {
                dispatchNativeDocScanResult(
                    JSONObject()
                        .put("status", "error")
                        .put("message", "Document scanner closed unexpectedly")
                        .put("fallback", true)
                )
            }
        } else if (requestCode == REQ_MOBILE_SHARE_TREE_PICKER && resultCode == RESULT_OK) {
            val treeUri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            val label = try {
                val docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri).orEmpty()
                val parts = docId.split(":", limit = 2)
                parts.getOrNull(1)?.trimStart('/').orEmpty().ifEmpty { ClipboardSyncClient.DEFAULT_MOBILE_SHARE_LABEL }
            } catch (_: Exception) {
                ClipboardSyncClient.DEFAULT_MOBILE_SHARE_LABEL
            }
            val uriStr = treeUri.toString()
            ClipboardSyncClient.setMobileShareFolder(this, uriStr, label)
            val payload = JSONObject().put("uri", uriStr).put("label", label).toString()
            val quoted = JSONObject.quote(payload)
            activeWebView?.post {
                activeWebView?.evaluateJavascript(
                    "if(typeof window.__onMobileShareFolderChanged==='function'){window.__onMobileShareFolderChanged(JSON.parse($quoted));}",
                    null
                )
            }
        }
    }

    private fun dispatchNativeDocScanResult(payload: JSONObject) {
        val quoted = JSONObject.quote(payload.toString())
        runOnUiThread {
            try {
                activeWebView?.evaluateJavascript(
                    "if(typeof window.__onNativeDocScanResult==='function'){window.__onNativeDocScanResult(JSON.parse($quoted));}",
                    null
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun resolveAllowedMlKitScanFile(rawPath: String): File? {
        if (rawPath.isBlank()) return null
        return try {
            val baseDir = File(cacheDir, "mlkit_scans").canonicalFile
            val candidate = File(rawPath).canonicalFile
            val basePrefix = baseDir.path + File.separator
            if (candidate.path.startsWith(basePrefix) && candidate.isFile) candidate else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun pruneStaleMlKitScanCache() {
        try {
            val dir = File(cacheDir, "mlkit_scans")
            if (!dir.exists() || !dir.isDirectory) return
            val cutoff = System.currentTimeMillis() - (2L * 60L * 60L * 1000L)
            dir.listFiles()?.forEach { f ->
                try {
                    if (f.isFile && f.lastModified() < cutoff) f.delete()
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun notifyScreenHostStatusChanged() {
        runOnUiThread {
            try {
                activeWebView?.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('myserver:screen-host-status-changed'));",
                    null
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun resolveTreeUriToFilePath(uri: Uri): String {
        return try {
            val docId = android.provider.DocumentsContract.getTreeDocumentId(uri) ?: return ""
            val parts = docId.split(":", limit = 2)
            val vol = parts.getOrNull(0).orEmpty()
            val rel = parts.getOrNull(1).orEmpty().trimStart('/')
            if (vol.equals("primary", ignoreCase = true)) {
                val base = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
                if (rel.isEmpty()) base else "$base/$rel"
            } else if (vol.isNotEmpty() && File("/storage/$vol").exists()) {
                if (rel.isEmpty()) "/storage/$vol" else "/storage/$vol/$rel"
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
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

    private var lastReportedKbRawPx = -1
    private var imeTrackerAttached = false
    @Volatile
    private var imeAnimating = false
    private var networkCallbackRegistered = false
    private var netRouteCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNetworkTransportSig = ""
    private val netChangeDebouncer = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        val wv = activeWebView ?: return@Runnable
        try {
            wv.evaluateJavascript(
                "if(window.MyServerAndroidUI&&window.MyServerAndroidUI.onNetworkChanged){window.MyServerAndroidUI.onNetworkChanged();}",
                null
            )
        } catch (_: Exception) {
        }
    }

    private fun readNetworkTransportSig(): String {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return ""
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val active = cm.activeNetwork ?: return "NONE"
                val caps = cm.getNetworkCapabilities(active) ?: return "NONE"
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN:${active.networkHandle}"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI:${active.networkHandle}"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETH:${active.networkHandle}"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELL:${active.networkHandle}"
                    else -> "OTHER:${active.networkHandle}"
                }
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo
                if (info != null && info.isConnected) "LEGACY:${info.type}" else "NONE"
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun notifyWebViewNetworkChanged() {
        val wv = activeWebView ?: return
        wv.removeCallbacks(netChangeDebouncer)
        wv.postDelayed(netChangeDebouncer, 350L)
    }

    private fun registerNetworkRouteTracker() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || networkCallbackRegistered) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            lastNetworkTransportSig = readNetworkTransportSig()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val sig = readNetworkTransportSig()
                    if (sig != lastNetworkTransportSig) {
                        lastNetworkTransportSig = sig
                        notifyWebViewNetworkChanged()
                        ScreenStreamNativeBridge.notifyNetworkChanged(
                            ScreenStreamNativeBridge.collectLocalIpv4AddressesJson()
                        )
                    }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val sig = readNetworkTransportSig()
                    if (sig != lastNetworkTransportSig) {
                        lastNetworkTransportSig = sig
                        notifyWebViewNetworkChanged()
                        ScreenStreamNativeBridge.notifyNetworkChanged(
                            ScreenStreamNativeBridge.collectLocalIpv4AddressesJson()
                        )
                    }
                }

                override fun onLost(network: Network) {
                    lastNetworkTransportSig = readNetworkTransportSig()
                    notifyWebViewNetworkChanged()
                    ScreenStreamNativeBridge.notifyNetworkChanged(
                        ScreenStreamNativeBridge.collectLocalIpv4AddressesJson()
                    )
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netRouteCallback = cb
            networkCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkRouteTracker() {
        val cb = netRouteCallback ?: return
        netRouteCallback = null
        networkCallbackRegistered = false
        try {
            activeWebView?.removeCallbacks(netChangeDebouncer)
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun buildAudioOutputInfoJson(): String {
        var kind = "speaker"
        var label = "Phone Speaker"
        var id = "speaker"
        var estimateMs = 0
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val devs = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: emptyArray()
                var btName: String? = null
                var usbName: String? = null
                var hasWired = false
                for (d in devs) {
                    val type = d.type
                    val isBt = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                            ))
                    if (isBt && btName == null) {
                        val pn = try { d.productName?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" }
                        btName = pn.ifBlank { "Bluetooth Audio" }
                    } else if (
                        (type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && type == AudioDeviceInfo.TYPE_USB_HEADSET)) &&
                        usbName == null
                    ) {
                        val pn = try { d.productName?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" }
                        usbName = pn.ifBlank { "USB Audio" }
                    } else if (
                        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        type == AudioDeviceInfo.TYPE_LINE_ANALOG
                    ) {
                        hasWired = true
                    }
                }
                val sanitizeId = { raw: String ->
                    raw.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_').take(48).ifBlank { "device" }
                }
                if (btName != null) {
                    kind = "bluetooth"
                    label = btName
                    id = "bt:${sanitizeId(btName)}"
                    estimateMs = 140
                } else if (usbName != null) {
                    kind = "usb"
                    label = usbName
                    id = "usb:${sanitizeId(usbName)}"
                    estimateMs = 25
                } else if (hasWired) {
                    kind = "wired"
                    label = "Wired Audio"
                    id = "wired"
                    estimateMs = 10
                }
            }
        } catch (_: Throwable) {}
        return try {
            JSONObject()
                .put("kind", kind)
                .put("id", id)
                .put("label", label)
                .put("defaultEstimateMs", estimateMs)
                .toString()
        } catch (_: Throwable) {
            "{\"kind\":\"speaker\",\"id\":\"speaker\",\"label\":\"Phone Speaker\",\"defaultEstimateMs\":0}"
        }
    }

    private fun notifyWebViewAudioOutputChanged() {
        if (isFinishing || isDestroyed) return
        val wv = activeWebView ?: return
        val payload = JSONObject.quote(buildAudioOutputInfoJson())
        try {
            wv.post {
                wv.evaluateJavascript(
                    "window.MusicPlayerUI && window.MusicPlayerUI.onAudioOutputChanged && window.MusicPlayerUI.onAudioOutputChanged($payload);",
                    null
                )
            }
        } catch (_: Throwable) {}
    }

    private fun registerAudioOutputTracker() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || audioDeviceCallbackRegistered) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    audioOutputHandler.removeCallbacks(audioOutputNotifyDebouncer)
                    audioOutputHandler.postDelayed(audioOutputNotifyDebouncer, 250L)
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    audioOutputHandler.removeCallbacks(audioOutputNotifyDebouncer)
                    audioOutputHandler.postDelayed(audioOutputNotifyDebouncer, 250L)
                }
            }
            am.registerAudioDeviceCallback(cb, audioOutputHandler)
            audioDeviceCb = cb
            audioDeviceCallbackRegistered = true
        } catch (_: Throwable) {}
    }

    private fun unregisterAudioOutputTracker() {
        val cb = audioDeviceCb ?: return
        audioDeviceCb = null
        audioDeviceCallbackRegistered = false
        try {
            audioOutputHandler.removeCallbacks(audioOutputNotifyDebouncer)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.unregisterAudioDeviceCallback(cb)
            }
        } catch (_: Throwable) {}
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO_RECORD_PERM) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            val req = pendingWebPermissionRequest
            pendingWebPermissionRequest = null
            if (req != null) {
                runOnUiThread {
                    try {
                        if (granted) {
                            req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                        } else {
                            req.deny()
                        }
                    } catch (_: Throwable) {}
                }
            }
            activeWebView?.post {
                try {
                    activeWebView?.evaluateJavascript(
                        "window.MusicPlayerUI && window.MusicPlayerUI.onMicPermissionResult && window.MusicPlayerUI.onMicPermissionResult($granted);",
                        null
                    )
                } catch (_: Throwable) {}
            }
        } else if (requestCode == REQ_CAMERA_PERM) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            val req = pendingWebPermissionRequest
            pendingWebPermissionRequest = null
            if (req != null) {
                runOnUiThread {
                    try {
                        if (granted) {
                            req.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                        } else {
                            req.deny()
                        }
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun attachImeInsetsTracker() {
        if (imeTrackerAttached) return
        val decor = window?.decorView ?: return
        imeTrackerAttached = true
        ViewCompat.setWindowInsetsAnimationCallback(
            decor,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onStart(
                    animation: WindowInsetsAnimationCompat,
                    bounds: WindowInsetsAnimationCompat.BoundsCompat
                ): WindowInsetsAnimationCompat.BoundsCompat {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        imeAnimating = true
                        activeWebView?.evaluateJavascript(
                            "if(window.__setNativeKeyboardAnimating){window.__setNativeKeyboardAnimating(true);}",
                            null
                        )
                    }
                    return super.onStart(animation, bounds)
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    val hasImeAnim = runningAnimations.any {
                        (it.typeMask and WindowInsetsCompat.Type.ime()) != 0
                    }
                    if (!hasImeAnim) return insets
                    val wv = activeWebView ?: return insets
                    val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    var wvGapBelow = 0
                    if (wv.height > 0 && decor.height > 0) {
                        val loc = IntArray(2)
                        wv.getLocationInWindow(loc)
                        wvGapBelow = maxOf(0, decor.height - (loc[1] + wv.height))
                    }
                    val rawKbPx = maxOf(0, imeBottom - wvGapBelow)
                    if (rawKbPx != lastReportedKbRawPx && (rawKbPx == 0 || kotlin.math.abs(rawKbPx - lastReportedKbRawPx) >= 3)) {
                        lastReportedKbRawPx = rawKbPx
                        wv.evaluateJavascript(
                            "if(window.__setNativeKeyboardRawPx){window.__setNativeKeyboardRawPx($rawKbPx,true);}",
                            null
                        )
                    }
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        imeAnimating = false
                        val wv = activeWebView ?: return
                        val rootInsets = ViewCompat.getRootWindowInsets(decor)
                        val imeVisible = rootInsets?.isVisible(WindowInsetsCompat.Type.ime()) == true
                        val imeBottom = rootInsets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                        var wvGapBelow = 0
                        if (wv.height > 0 && decor.height > 0) {
                            val loc = IntArray(2)
                            wv.getLocationInWindow(loc)
                            wvGapBelow = maxOf(0, decor.height - (loc[1] + wv.height))
                        }
                        val rawKbPx = if (imeVisible) maxOf(0, imeBottom - wvGapBelow) else 0
                        lastReportedKbRawPx = rawKbPx
                        wv.post {
                            wv.evaluateJavascript(
                                "if(window.__setNativeKeyboardRawPx){window.__setNativeKeyboardRawPx($rawKbPx,false);}",
                                null
                            )
                        }
                    }
                    super.onEnd(animation)
                }
            }
        )
        ViewCompat.setOnApplyWindowInsetsListener(decor) { v, insets ->
            if (!imeAnimating) {
                val wv = activeWebView
                val rootInsets = ViewCompat.getRootWindowInsets(decor) ?: insets
                val imeVisible = rootInsets.isVisible(WindowInsetsCompat.Type.ime())
                val imeBottom = rootInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                var wvGapBelow = 0
                if (wv != null && wv.height > 0 && decor.height > 0) {
                    val loc = IntArray(2)
                    wv.getLocationInWindow(loc)
                    wvGapBelow = maxOf(0, decor.height - (loc[1] + wv.height))
                }
                val rawKbPx = if (imeVisible) maxOf(0, imeBottom - wvGapBelow) else 0
                if (rawKbPx != lastReportedKbRawPx) {
                    lastReportedKbRawPx = rawKbPx
                    wv?.post {
                        wv.evaluateJavascript(
                            "if(window.__setNativeKeyboardRawPx){window.__setNativeKeyboardRawPx($rawKbPx,false);}",
                            null
                        )
                    }
                }
            }
            ViewCompat.onApplyWindowInsets(v, insets)
        }
        ViewCompat.requestApplyInsets(decor)
    }

    override fun onWebViewCreate(webView: WebView) {
        super.onWebViewCreate(webView)
        activeWebView = webView
        webView.post {
            attachImeInsetsTracker()
            registerNetworkRouteTracker()
        }
        if (!backCallbackRegistered) {
            backCallbackRegistered = true
            onBackPressedDispatcher.addCallback(this, appBackCallback)
            onBackPressedDispatcher.addCallback(this, fullscreenBackCallback)
            onBackPressedDispatcher.addCallback(this, gamepadBackCallback)
        }
        webView.settings.textZoom = 100
        webView.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            } catch (_: Exception) {
            }
        }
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

        // Wry calls webView.setWebChromeClient/setWebViewClient AFTER onWebViewCreate().
        // Post onto the UI queue so we wrap both clients instead of being overwritten by Wry.
        webView.post {
            ensureFullscreenChromeClient(webView)
            ensureRecoveryWebViewClient(webView)
        }
        webView.postDelayed({
            ensureFullscreenChromeClient(webView)
            ensureRecoveryWebViewClient(webView)
        }, 400L)
    }

    private var lastRendererRecoverMs: Long = 0L
    private var crashHandlerInstalled: Boolean = false
    private var lastLowMemBreadcrumbMs: Long = 0L

    private fun recordCrashDiagnostic(kind: String, details: String) {
        try {
            val f = File(filesDir, "last_crash_log.txt")
            val line = "${System.currentTimeMillis()} [$kind] $details\n"
            if (f.exists() && f.length() > 65_536L) {
                f.writeText(line)
            } else {
                f.appendText(line)
            }
        } catch (_: Exception) {
        }
        try {
            val normKind: String
            val severity: String
            val summary: String
            when {
                kind == "render_process_gone" -> {
                    val crashed = details.contains("didCrash=true", ignoreCase = true)
                    normKind = if (crashed) "WEBVIEW_CRASH" else "WEBVIEW_OOM"
                    severity = "fatal"
                    summary = if (crashed) "WebView Renderer Crashed" else "WebView Killed by System (OOM/LMK)"
                }
                kind.startsWith("uncaught:") -> {
                    normKind = "UNCAUGHT_EXCEPTION"
                    severity = "fatal"
                    summary = "Uncaught Exception (${kind.removePrefix("uncaught:")})"
                }
                else -> {
                    normKind = kind.uppercase(Locale.ROOT)
                    severity = "warn"
                    summary = kind
                }
            }
            CrashDiagnosticsStore.record(this, normKind, severity, summary, details)
        } catch (_: Throwable) {
        }
    }

    private fun installGlobalCrashDiagnostics() {
        if (crashHandlerInstalled) return
        crashHandlerInstalled = true
        try {
            val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    val stack = android.util.Log.getStackTraceString(throwable)
                    recordCrashDiagnostic("uncaught:${thread.name}", stack)
                } catch (_: Exception) {
                }
                prevHandler?.uncaughtException(thread, throwable)
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureRecoveryWebViewClient(webView: WebView) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val current = try {
            webView.webViewClient
        } catch (_: Exception) {
            null
        }
        if (current is RecoveryWebViewClient) return
        webView.webViewClient = RecoveryWebViewClient(current)
    }

    @TargetApi(Build.VERSION_CODES.O)
    private inner class RecoveryWebViewClient(
        private val origClient: WebViewClient?
    ) : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            return origClient?.shouldOverrideUrlLoading(view, request)
                ?: super.shouldOverrideUrlLoading(view, request)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
            return origClient?.shouldOverrideUrlLoading(view, url)
                ?: super.shouldOverrideUrlLoading(view, url)
        }

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val url = request?.url
            if (url != null) {
                val host = (url.host ?: "").lowercase(Locale.ROOT)
                val localMediaPort = LocalMediaHttpServer.getBoundPort()
                val isLocalMediaHttpServer = host == "127.0.0.1" && localMediaPort > 0 && url.port == localMediaPort
                if (isLocalMediaHttpServer) {
                    return super.shouldInterceptRequest(view, request)
                }
                val isLocalHost = host == "tauri.localhost" || host == "localhost" || host == "127.0.0.1" || host == "appassets.androidplatform.net"
                if (isLocalHost && url.path == "/_local_media") {
                    val localResp = this@MainActivity.serveLocalMediaRequest(
                        url.getQueryParameter("path") ?: "",
                        request.requestHeaders,
                        request.method ?: "GET"
                    )
                    if (localResp != null) return localResp
                } else if (isLocalHost && url.path == "/_local_audio_art") {
                    val reqSize = url.getQueryParameter("size")?.toIntOrNull()?.coerceIn(64, 1280) ?: 1280
                    val artResp = this@MainActivity.serveLocalAudioArtRequest(
                        url.getQueryParameter("path") ?: "",
                        request.requestHeaders,
                        reqSize
                    )
                    if (artResp != null) return artResp
                }
            }
            return origClient?.shouldInterceptRequest(view, request)
                ?: super.shouldInterceptRequest(view, request)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun shouldInterceptRequest(view: WebView?, url: String?): WebResourceResponse? {
            return origClient?.shouldInterceptRequest(view, url)
                ?: super.shouldInterceptRequest(view, url)
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            if (origClient != null) origClient.onPageStarted(view, url, favicon)
            else super.onPageStarted(view, url, favicon)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (origClient != null) origClient.onPageFinished(view, url)
            else super.onPageFinished(view, url)
        }

        override fun onLoadResource(view: WebView?, url: String?) {
            if (origClient != null) origClient.onLoadResource(view, url)
            else super.onLoadResource(view, url)
        }

        override fun onPageCommitVisible(view: WebView?, url: String?) {
            if (origClient != null) origClient.onPageCommitVisible(view, url)
            else super.onPageCommitVisible(view, url)
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            if (origClient != null) origClient.onReceivedError(view, request, error)
            else super.onReceivedError(view, request, error)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
            if (origClient != null) origClient.onReceivedError(view, errorCode, description, failingUrl)
            else super.onReceivedError(view, errorCode, description, failingUrl)
        }

        override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
            if (origClient != null) origClient.onReceivedHttpError(view, request, errorResponse)
            else super.onReceivedHttpError(view, request, errorResponse)
        }

        override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
            if (origClient != null) origClient.onReceivedSslError(view, handler, error)
            else super.onReceivedSslError(view, handler, error)
        }

        override fun onReceivedClientCertRequest(view: WebView?, request: ClientCertRequest?) {
            if (origClient != null) origClient.onReceivedClientCertRequest(view, request)
            else super.onReceivedClientCertRequest(view, request)
        }

        override fun onReceivedHttpAuthRequest(view: WebView?, handler: HttpAuthHandler?, host: String?, realm: String?) {
            if (origClient != null) origClient.onReceivedHttpAuthRequest(view, handler, host, realm)
            else super.onReceivedHttpAuthRequest(view, handler, host, realm)
        }

        override fun onFormResubmission(view: WebView?, dontResend: Message?, resend: Message?) {
            if (origClient != null) origClient.onFormResubmission(view, dontResend, resend)
            else super.onFormResubmission(view, dontResend, resend)
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            if (origClient != null) origClient.doUpdateVisitedHistory(view, url, isReload)
            else super.doUpdateVisitedHistory(view, url, isReload)
        }

        override fun onScaleChanged(view: WebView?, oldScale: Float, newScale: Float) {
            if (origClient != null) origClient.onScaleChanged(view, oldScale, newScale)
            else super.onScaleChanged(view, oldScale, newScale)
        }

        override fun onUnhandledKeyEvent(view: WebView?, event: KeyEvent?) {
            if (origClient != null) origClient.onUnhandledKeyEvent(view, event)
            else super.onUnhandledKeyEvent(view, event)
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            val didCrash = try { detail?.didCrash() ?: false } catch (_: Exception) { false }
            val prio = try { detail?.rendererPriorityAtExit() ?: -1 } catch (_: Exception) { -1 }
            recordCrashDiagnostic("render_process_gone", "didCrash=$didCrash priority=$prio")

            val nowMs = SystemClock.elapsedRealtime()
            val shouldRecover = (nowMs - lastRendererRecoverMs) > 1500L
            lastRendererRecoverMs = nowMs

            if (view != null) {
                try { (view.parent as? ViewGroup)?.removeView(view) } catch (_: Exception) {}
                try { view.destroy() } catch (_: Exception) {}
                if (activeWebView === view) activeWebView = null
            }

            if (shouldRecover && !isFinishing && !isDestroyed) {
                runOnUiThread {
                    try {
                        Toast.makeText(this@MainActivity, "Recovering display session...", Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {}
                    try {
                        recreate()
                    } catch (_: Exception) {
                        try {
                            val relaunch = Intent(this@MainActivity, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                            }
                            finish()
                            startActivity(relaunch)
                        } catch (_: Exception) {}
                    }
                }
            }
            return true
        }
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
            if (request != null && request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
                val hasCam = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                if (hasCam) {
                    runOnUiThread {
                        try {
                            request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                        } catch (_: Throwable) {}
                    }
                } else {
                    pendingWebPermissionRequest = request
                    runOnUiThread {
                        try {
                            ActivityCompat.requestPermissions(
                                this@MainActivity,
                                arrayOf(Manifest.permission.CAMERA),
                                REQ_CAMERA_PERM
                            )
                        } catch (_: Throwable) {
                            pendingWebPermissionRequest = null
                            try { request.deny() } catch (_: Throwable) {}
                        }
                    }
                }
                return
            }
            if (request != null && request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                val hasPerm = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasPerm) {
                    runOnUiThread {
                        try {
                            request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                        } catch (_: Throwable) {}
                    }
                } else {
                    pendingWebPermissionRequest = request
                    runOnUiThread {
                        try {
                            ActivityCompat.requestPermissions(
                                this@MainActivity,
                                arrayOf(Manifest.permission.RECORD_AUDIO),
                                REQ_AUDIO_RECORD_PERM
                            )
                        } catch (_: Throwable) {
                            pendingWebPermissionRequest = null
                            try { request.deny() } catch (_: Throwable) {}
                        }
                    }
                }
                return
            }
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

    private fun stopNativeCalCaptureInternal() {
        nativeCalAbortRequested = true
        val t = nativeCalThread
        nativeCalThread = null
        if (t != null) {
            try { t.interrupt() } catch (_: Throwable) {}
        }
        nativeCalCapturing = false
    }

    private fun startNativeCalCaptureInternal(calId: String, durationMs: Int): Boolean {
        val hasPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return false
        stopNativeCalCaptureInternal()
        lastNativeCalPayloadJson = ""
        val safeDurMs = durationMs.coerceIn(1500, 12000)
        nativeCalAbortRequested = false
        nativeCalCapturing = true
        val thread = Thread({
            var ar: AudioRecord? = null
            var chosenSr = 0
            try {
                val unprocessedSrc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    MediaRecorder.AudioSource.UNPROCESSED
                } else {
                    MediaRecorder.AudioSource.MIC
                }
                val candidates = listOf(
                    Pair(unprocessedSrc, 16000),
                    Pair(MediaRecorder.AudioSource.MIC, 16000),
                    Pair(MediaRecorder.AudioSource.MIC, 44100),
                    Pair(MediaRecorder.AudioSource.MIC, 48000)
                )
                for ((src, sr) in candidates) {
                    if (nativeCalAbortRequested) break
                    val minBuf = try {
                        AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (minBuf <= 0) continue
                    val bufBytes = maxOf(minBuf * 2, sr)
                    val rec = try {
                        AudioRecord(src, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
                    } catch (_: Throwable) {
                        null
                    }
                    if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                        ar = rec
                        chosenSr = sr
                        break
                    } else {
                        try { rec?.release() } catch (_: Throwable) {}
                    }
                }
                if (nativeCalAbortRequested || isFinishing || isDestroyed) return@Thread
                if (ar == null || chosenSr <= 0) {
                    val qId = JSONObject.quote(calId)
                    val qErr = JSONObject.quote("AudioRecord init failed")
                    activeWebView?.post {
                        try {
                            activeWebView?.evaluateJavascript(
                                "window.MusicPlayerUI && window.MusicPlayerUI.onNativeCalAudioError && window.MusicPlayerUI.onNativeCalAudioError($qId, $qErr);",
                                null
                            )
                        } catch (_: Throwable) {}
                    }
                    return@Thread
                }
                val targetSamples = ((chosenSr.toLong() * safeDurMs.toLong()) / 1000L).toInt()
                val readChunkShorts = maxOf(512, minOf(2048, chosenSr / 10))
                val shortBuf = ShortArray(readChunkShorts)
                val pcmOut = ByteArrayOutputStream(targetSamples * 2)
                val startEsts = ArrayList<Double>(64)
                var totalSamples = 0
                ar.startRecording()
                while (totalSamples < targetSamples && !nativeCalAbortRequested && !isFinishing && !isDestroyed) {
                    val toRead = minOf(shortBuf.size, targetSamples - totalSamples)
                    val n = ar.read(shortBuf, 0, toRead)
                    if (n < 0) break
                    if (n == 0) {
                        try { Thread.sleep(5L) } catch (_: InterruptedException) { break }
                        continue
                    }
                    val byteChunk = ByteArray(n * 2)
                    for (i in 0 until n) {
                        val s = shortBuf[i].toInt()
                        byteChunk[i * 2] = (s and 0xFF).toByte()
                        byteChunk[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                    }
                    pcmOut.write(byteChunk, 0, byteChunk.size)
                    totalSamples += n
                    startEsts.add(System.currentTimeMillis().toDouble() - (totalSamples.toDouble() * 1000.0 / chosenSr.toDouble()))
                }
                if (nativeCalAbortRequested || isFinishing || isDestroyed) return@Thread
                if (totalSamples <= 0 || startEsts.isEmpty()) {
                    val qId = JSONObject.quote(calId)
                    val qErr = JSONObject.quote("No microphone samples captured")
                    activeWebView?.post {
                        try {
                            activeWebView?.evaluateJavascript(
                                "window.MusicPlayerUI && window.MusicPlayerUI.onNativeCalAudioError && window.MusicPlayerUI.onNativeCalAudioError($qId, $qErr);",
                                null
                            )
                        } catch (_: Throwable) {}
                    }
                    return@Thread
                }
                startEsts.sort()
                val recStartWallMs = startEsts[startEsts.size / 2]
                val b64 = Base64.encodeToString(pcmOut.toByteArray(), Base64.NO_WRAP)
                lastNativeCalPayloadJson = JSONObject()
                    .put("calId", calId)
                    .put("sampleRate", chosenSr)
                    .put("startWallMs", recStartWallMs)
                    .put("pcm16B64", b64)
                    .toString()
                val qId = JSONObject.quote(calId)
                activeWebView?.post {
                    try {
                        activeWebView?.evaluateJavascript(
                            "window.MusicPlayerUI && window.MusicPlayerUI.onNativeCalAudioReady && window.MusicPlayerUI.onNativeCalAudioReady($qId);",
                            null
                        )
                    } catch (_: Throwable) {}
                }
            } catch (e: Throwable) {
                if (!nativeCalAbortRequested && !isFinishing && !isDestroyed) {
                    val qId = JSONObject.quote(calId)
                    val qErr = JSONObject.quote(e.message ?: "Native mic error")
                    activeWebView?.post {
                        try {
                            activeWebView?.evaluateJavascript(
                                "window.MusicPlayerUI && window.MusicPlayerUI.onNativeCalAudioError && window.MusicPlayerUI.onNativeCalAudioError($qId, $qErr);",
                                null
                            )
                        } catch (_: Throwable) {}
                    }
                }
            } finally {
                try { ar?.stop() } catch (_: Throwable) {}
                try { ar?.release() } catch (_: Throwable) {}
                nativeCalCapturing = false
                if (nativeCalThread === Thread.currentThread()) {
                    nativeCalThread = null
                }
            }
        }, "MyServer-CalMic")
        nativeCalThread = thread
        thread.start()
        return true
    }

    override fun onPause() {
        stopNativeCalCaptureInternal()
        stopGyroSteerSensor()
        stopAirMouseSensor()
        releaseRemotePowerLocks()
        super.onPause()
        if (MusicPlaybackService.isKeepAliveActive) {
            try {
                activeWebView?.resumeTimers()
            } catch (_: Throwable) {}
        }
    }

    override fun onStop() {
        super.onStop()
        if (MusicPlaybackService.isKeepAliveActive) {
            try {
                activeWebView?.resumeTimers()
            } catch (_: Throwable) {}
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        gyroDisplayRotationCached = getCurrentDisplayRotation()
        airMouseDispRotCached = gyroDisplayRotationCached
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val isRunningPressure = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        val isSevereMemPressure = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        val isCriticalMemPressure = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        if (isRunningPressure || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            try {
                sharedLocalThumbCache.evictAll()
            } catch (_: Throwable) {
            }
        }
        if (isSevereMemPressure && (!MusicPlaybackService.isKeepAliveActive || isCriticalMemPressure)) {
            try {
                activeWebView?.clearCache(false)
            } catch (_: Exception) {
            }
        }
        if (isCriticalMemPressure) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastLowMemBreadcrumbMs >= 300_000L) {
                lastLowMemBreadcrumbMs = nowMs
                Thread {
                    CrashDiagnosticsStore.record(
                        this,
                        "LOW_MEMORY",
                        "warn",
                        "Critical Memory Pressure (level=$level)",
                        "onTrimMemory signaled critical RAM pressure before potential OS LMK kill."
                    )
                }.start()
            }
        }
    }

    override fun onDestroy() {
        stopNativeCalCaptureInternal()
        unregisterNetworkRouteTracker()
        unregisterAudioOutputTracker()
        pendingWebPermissionRequest = null
        remoteKeepAwakeActive = false
        releaseRemotePowerLocks()
        stopDirectRemoteUdp()
        stopGyroSteerSensor()
        stopAirMouseSensor()
        exitCustomFullscreen()
        if (isFinishing) {
            try {
                ScreenStreamNativeBridge.stopClient()
            } catch (_: Throwable) {}
            try {
                stopService(Intent(this, MusicPlaybackService::class.java))
            } catch (_: Throwable) {}
        }
        if (activeMainRef?.get() === this) {
            activeMainRef = null
        }
        activeWebView = null
        super.onDestroy()
    }

    private fun acquireRemotePowerLocks() {
        runOnUiThread {
            try {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } catch (_: Exception) {
            }
        }
        try {
            var lock = remoteWifiLock
            if (lock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wm != null) {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    lock = wm.createWifiLock(mode, "MyServer:RemoteGamepad")
                    lock.setReferenceCounted(false)
                    remoteWifiLock = lock
                }
            }
            if (lock != null && !lock.isHeld) {
                lock.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseRemotePowerLocks() {
        if (customFullscreenView == null && !remoteKeepAwakeActive && !udpActive.get()) {
            runOnUiThread {
                try {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } catch (_: Exception) {
                }
            }
        }
        try {
            val lock = remoteWifiLock
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun setRemoteKeepAwake(enabled: Boolean) {
        remoteKeepAwakeActive = enabled
        if (enabled) {
            acquireRemotePowerLocks()
        } else {
            releaseRemotePowerLocks()
        }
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

    private fun registerHighRateSensor(sm: SensorManager, listener: SensorEventListener, sensor: Sensor): Boolean {
        var ok = try {
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST)
        } catch (_: SecurityException) {
            false
        }
        if (!ok) {
            ok = try {
                sm.registerListener(listener, sensor, 5000)
            } catch (_: SecurityException) {
                false
            }
        }
        if (!ok) {
            ok = try {
                sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
            } catch (_: Exception) {
                false
            }
        }
        return ok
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
            gyroDisplayRotationCached = getCurrentDisplayRotation()
            gyroLastRotCheckNs = System.nanoTime()
            gyroEuroInitialized = false
            if (recenter) {
                gyroRawAngleDeg = 0f
                gyroZeroAngleDeg = 0f
                gyroFilteredRelativeDeg = 0f
            }
            gyroActive = true
            val ok = registerHighRateSensor(sm, gyroSensorListener, sensor)
            if (!ok) {
                gyroActive = false
            }
            ok
        } catch (_: Exception) {
            gyroActive = false
            false
        }
    }

    private val airMouseSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val mode = airMouseMode
            if (mode == 0 || event == null) return
            val tsNs = event.timestamp
            if (tsNs - airMouseLastRotCheckNs > 250_000_000L || airMouseLastRotCheckNs == 0L) {
                airMouseLastRotCheckNs = tsNs
                airMouseDispRotCached = getCurrentDisplayRotation()
            }

            // Update World-UP direction in device coordinates from fused orientation or accelerometer
            val stype = event.sensor.type
            if (stype == Sensor.TYPE_GAME_ROTATION_VECTOR || stype == Sensor.TYPE_ROTATION_VECTOR) {
                try {
                    SensorManager.getRotationMatrixFromVector(airMouseGravMat, event.values)
                    airMouseUpDevX = airMouseGravMat[6]
                    airMouseUpDevY = airMouseGravMat[7]
                    airMouseUpDevZ = airMouseGravMat[8]
                    airMouseHasOrient = true
                } catch (_: Exception) {
                    return
                }
                if (airMouseHasGyroHardware) {
                    return
                }
            } else if (stype == Sensor.TYPE_ACCELEROMETER) {
                if (event.values.size >= 3) {
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    val gLen = kotlin.math.hypot(kotlin.math.hypot(ax.toDouble(), ay.toDouble()), az.toDouble()).toFloat()
                    if (gLen > 1.0f && !airMouseHasOrient) {
                        airMouseUpDevX = ax / gLen
                        airMouseUpDevY = ay / gLen
                        airMouseUpDevZ = az / gLen
                    }
                }
                return
            } else if (stype != Sensor.TYPE_GYROSCOPE) {
                return
            }

            if (airMouseLastTsNs == 0L || tsNs <= airMouseLastTsNs) {
                airMouseLastTsNs = tsNs
                if (stype != Sensor.TYPE_GYROSCOPE && event.values.size >= 3) {
                    try {
                        SensorManager.getRotationMatrixFromVector(airMouseRotPrev, event.values)
                        airMouseRotPrevValid = true
                    } catch (_: Exception) {
                        airMouseRotPrevValid = false
                    }
                }
                return
            }
            val dt = ((tsNs - airMouseLastTsNs).toDouble() * 1e-9).coerceIn(0.001, 0.06)
            airMouseLastTsNs = tsNs

            var wx = 0f
            var wy = 0f
            var wz = 0f
            if (stype == Sensor.TYPE_GYROSCOPE) {
                if (event.values.size < 3) return
                wx = event.values[0]
                wy = event.values[1]
                wz = event.values[2]
            } else {
                System.arraycopy(airMouseGravMat, 0, airMouseRotCurr, 0, 9)
                if (!airMouseRotPrevValid) {
                    System.arraycopy(airMouseRotCurr, 0, airMouseRotPrev, 0, 9)
                    airMouseRotPrevValid = true
                    return
                }
                val d01 = airMouseRotPrev[0] * airMouseRotCurr[1] + airMouseRotPrev[3] * airMouseRotCurr[4] + airMouseRotPrev[6] * airMouseRotCurr[7]
                val d10 = airMouseRotPrev[1] * airMouseRotCurr[0] + airMouseRotPrev[4] * airMouseRotCurr[3] + airMouseRotPrev[7] * airMouseRotCurr[6]
                val d02 = airMouseRotPrev[0] * airMouseRotCurr[2] + airMouseRotPrev[3] * airMouseRotCurr[5] + airMouseRotPrev[6] * airMouseRotCurr[8]
                val d20 = airMouseRotPrev[2] * airMouseRotCurr[0] + airMouseRotPrev[5] * airMouseRotCurr[3] + airMouseRotPrev[8] * airMouseRotCurr[6]
                val d12 = airMouseRotPrev[1] * airMouseRotCurr[2] + airMouseRotPrev[4] * airMouseRotCurr[5] + airMouseRotPrev[7] * airMouseRotCurr[8]
                val d21 = airMouseRotPrev[2] * airMouseRotCurr[1] + airMouseRotPrev[5] * airMouseRotCurr[4] + airMouseRotPrev[8] * airMouseRotCurr[7]
                val dtF = dt.toFloat()
                wx = ((d21 - d12) * 0.5f) / dtF
                wy = ((d02 - d20) * 0.5f) / dtF
                wz = ((d10 - d01) * 0.5f) / dtF
                System.arraycopy(airMouseRotCurr, 0, airMouseRotPrev, 0, 9)
            }
            if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) return

            // Remap angular velocity and World-UP into screen frame (+X right, +Y top pointing edge, +Z out)
            val (ox, oy, oz) = when (airMouseDispRotCached) {
                Surface.ROTATION_90 -> Triple(-wy, wx, wz)
                Surface.ROTATION_180 -> Triple(-wx, -wy, wz)
                Surface.ROTATION_270 -> Triple(wy, -wx, wz)
                else -> Triple(wx, wy, wz)
            }
            val (ux, uy, uz) = when (airMouseDispRotCached) {
                Surface.ROTATION_90 -> Triple(-airMouseUpDevY, airMouseUpDevX, airMouseUpDevZ)
                Surface.ROTATION_180 -> Triple(-airMouseUpDevX, -airMouseUpDevY, airMouseUpDevZ)
                Surface.ROTATION_270 -> Triple(airMouseUpDevY, -airMouseUpDevX, airMouseUpDevZ)
                else -> Triple(airMouseUpDevX, airMouseUpDevY, airMouseUpDevZ)
            }

            // Compute pointing velocity of top edge (+Y_screen) = omega x (0, 1, 0) = (-oz, 0, ox)
            // This inherently rejects wrist-roll (oy) around the pointing shaft at any tilt angle.
            val tipVx = -oz
            val tipVz = ox
            val horizLen = kotlin.math.hypot(ux.toDouble(), uz.toDouble()).toFloat()
            val yawRight: Float
            val pitchDown: Float
            if (horizLen >= 0.25f) {
                val hx = uz / horizLen
                val hz = -ux / horizLen
                yawRight = tipVx * hx + tipVz * hz
                // u_perp = (ux / horizLen, 0, uz / horizLen); pointer UP is positive dot with u_perp,
                // so Windows screen DOWN (+dy) is negative dot with u_perp.
                pitchDown = -(tipVx * (ux / horizLen) + tipVz * (uz / horizLen))
            } else {
                // Near-vertical phone posture fallback (top edge pointing nearly straight up)
                yawRight = -(ox * ux + oy * uy + oz * uz)
                pitchDown = -ox
            }

            if (!airMouseEuroInit) {
                airMouseEuroInit = true
                airMousePrevRawX = yawRight
                airMousePrevRawY = pitchDown
                airMousePrevFiltX = yawRight
                airMousePrevFiltY = pitchDown
                airMousePrevDx = 0f
                airMousePrevDy = 0f
            }
            val dtF = dt.toFloat()
            val alphaD = oneEuroAlpha(dt, 1.0)
            val ddx = (yawRight - airMousePrevRawX) / dtF
            val ddy = (pitchDown - airMousePrevRawY) / dtF
            airMousePrevRawX = yawRight
            airMousePrevRawY = pitchDown
            val edx = alphaD * ddx + (1.0f - alphaD) * airMousePrevDx
            val edy = alphaD * ddy + (1.0f - alphaD) * airMousePrevDy
            airMousePrevDx = edx
            airMousePrevDy = edy

            val speedDeriv = kotlin.math.hypot(edx.toDouble(), edy.toDouble())
            val cutoff = 1.35 + 0.35 * speedDeriv
            val alphaX = oneEuroAlpha(dt, cutoff)
            val filtX = alphaX * yawRight + (1.0f - alphaX) * airMousePrevFiltX
            val filtY = alphaX * pitchDown + (1.0f - alphaX) * airMousePrevFiltY
            airMousePrevFiltX = filtX
            airMousePrevFiltY = filtY

            if (System.nanoTime() < airMouseFreezeUntilNs) {
                return
            }
            val mag = kotlin.math.hypot(filtX.toDouble(), filtY.toDouble()).toFloat()
            val tremorGate = 0.024f
            if (mag < tremorGate) {
                return
            }
            // Smooth soft-knee ramp from 0.024 to 0.065 rad/s so micro-aim starts cleanly without stepping
            val rampScale = ((mag - tremorGate) / 0.041f).coerceIn(0.25f, 1.0f)

            val baseScale = if (mode == 2) 640f else 520f
            val accel = (1.0f + 0.34f * mag.coerceAtMost(3.2f))
            val gain = baseScale * airMouseSensitivity.coerceIn(0.5f, 3.0f) * accel * rampScale * dtF
            airMouseFracX += filtX * gain
            airMouseFracY += filtY * gain
            val stepX = airMouseFracX.toInt()
            val stepY = airMouseFracY.toInt()
            if (stepX == 0 && stepY == 0) return
            airMouseFracX -= stepX.toFloat()
            airMouseFracY -= stepY.toFloat()

            if (mode == 2) {
                if (!enqueueDirectLaserMoveUdp(stepX, stepY)) {
                    synchronized(airMouseWsLock) {
                        airMouseWsDeltaX = (airMouseWsDeltaX + stepX).coerceIn(-250, 250)
                        airMouseWsDeltaY = (airMouseWsDeltaY + stepY).coerceIn(-250, 250)
                    }
                }
            } else {
                if (!enqueueDirectMouseMoveUdp(stepX, stepY)) {
                    synchronized(airMouseWsLock) {
                        airMouseWsDeltaX = (airMouseWsDeltaX + stepX).coerceIn(-200, 200)
                        airMouseWsDeltaY = (airMouseWsDeltaY + stepY).coerceIn(-200, 200)
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        }
    }

    private fun startAirMouseSensor(mode: Int, sensitivity: Float): Boolean {
        val cleanMode = if (mode == 2) 2 else 1
        airMouseSensitivity = sensitivity.coerceIn(0.5f, 3.0f)
        return try {
            val sm = (gyroSensorManager ?: getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
                ?.also { gyroSensorManager = it } ?: return false
            val gyroSensor = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val orientSensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            val accelFallback = if (orientSensor == null) sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) else null
            if (gyroSensor == null && orientSensor == null) return false

            sm.unregisterListener(airMouseSensorListener)
            airMouseDispRotCached = getCurrentDisplayRotation()
            airMouseLastRotCheckNs = System.nanoTime()
            airMouseLastTsNs = 0L
            airMouseEuroInit = false
            airMouseRotPrevValid = false
            airMouseHasOrient = false
            airMouseHasGyroHardware = (gyroSensor != null)
            airMouseUpDevX = 0f
            airMouseUpDevY = 0f
            airMouseUpDevZ = 1f
            airMouseFracX = 0f
            airMouseFracY = 0f
            airMouseFreezeUntilNs = 0L
            synchronized(airMouseWsLock) {
                airMouseWsDeltaX = 0
                airMouseWsDeltaY = 0
            }
            airMouseMode = cleanMode

            var ok = false
            if (gyroSensor != null) {
                ok = registerHighRateSensor(sm, airMouseSensorListener, gyroSensor)
                if (!ok) {
                    airMouseHasGyroHardware = false
                }
            }
            val gravSensor = orientSensor ?: accelFallback
            if (gravSensor != null) {
                val orientOk = if (airMouseHasGyroHardware) {
                    try {
                        sm.registerListener(airMouseSensorListener, gravSensor, SensorManager.SENSOR_DELAY_GAME)
                    } catch (_: Exception) {
                        false
                    }
                } else {
                    registerHighRateSensor(sm, airMouseSensorListener, gravSensor)
                }
                if (!ok && orientOk) {
                    ok = true
                }
            }
            if (!ok) {
                airMouseMode = 0
            }
            ok
        } catch (_: Exception) {
            airMouseMode = 0
            false
        }
    }

    private fun stopAirMouseSensor() {
        airMouseMode = 0
        airMouseLastTsNs = 0L
        airMouseEuroInit = false
        airMouseRotPrevValid = false
        airMouseHasOrient = false
        airMouseHasGyroHardware = false
        airMouseFracX = 0f
        airMouseFracY = 0f
        synchronized(airMouseWsLock) {
            airMouseWsDeltaX = 0
            airMouseWsDeltaY = 0
        }
        try {
            gyroSensorManager?.unregisterListener(airMouseSensorListener)
        } catch (_: Exception) {
        }
    }

    private fun hasAirMouseHardware(): Boolean {
        return try {
            val sm = (gyroSensorManager ?: getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
                ?.also { gyroSensorManager = it } ?: return false
            sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null ||
                sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null ||
                sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null
        } catch (_: Exception) {
            false
        }
    }

    private fun freezeAirMouseMs(durationMs: Long) {
        val ms = durationMs.coerceIn(0L, 400L)
        airMouseFreezeUntilNs = System.nanoTime() + ms * 1_000_000L
        airMouseFracX = 0f
        airMouseFracY = 0f
    }

    private fun consumeAirMouseWsDelta(): String {
        val dx: Int
        val dy: Int
        synchronized(airMouseWsLock) {
            dx = airMouseWsDeltaX
            dy = airMouseWsDeltaY
            airMouseWsDeltaX = 0
            airMouseWsDeltaY = 0
        }
        return "$dx,$dy"
    }

    private fun stopGyroSteerSensor() {
        gyroActive = false
        gyroEuroInitialized = false
        gyroFilteredRelativeDeg = 0f
        try {
            gyroSensorManager?.unregisterListener(gyroSensorListener)
        } catch (_: Exception) {
        }
    }

    private fun recenterGyroSteer() {
        gyroZeroAngleDeg = gyroRawAngleDeg
        gyroFilteredRelativeDeg = 0f
        gyroEuroInitialized = false
    }

    private fun setGyroFilterSmoothing(smoothingNorm: Float) {
        val clamped = smoothingNorm.coerceIn(0f, 0.75f)
        if (clamped <= 0.01f) {
            gyroFilterMinCutoff = 0f
            gyroFilterBeta = 0f
        } else {
            val t = clamped / 0.75f
            gyroFilterMinCutoff = (12.0f - t * 10.2f).coerceIn(1.5f, 12.0f)
            gyroFilterBeta = (0.04f + t * 0.08f).coerceIn(0.02f, 0.15f)
        }
    }

    private fun getGyroSteerRelativeDeg(): Float {
        if (!gyroActive) return 0f
        if (gyroFilterMinCutoff > 0f && gyroEuroInitialized) {
            return gyroFilteredRelativeDeg
        }
        var diff = gyroRawAngleDeg - gyroZeroAngleDeg
        while (diff > 180f) diff -= 360f
        while (diff < -180f) diff += 360f
        return diff
    }

    private fun signUdpPacket(bodyNoTag: ByteArray, keyBytes: ByteArray, mac: Mac? = null): ByteArray {
        val m = mac ?: Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(keyBytes, "HmacSHA256")) }
        val digest = m.doFinal(bodyNoTag)
        val out = ByteArray(bodyNoTag.size + 8)
        System.arraycopy(bodyNoTag, 0, out, 0, bodyNoTag.size)
        System.arraycopy(digest, 0, out, bodyNoTag.size, 8)
        return out
    }

    private fun buildSignedUdpPacket(
        pktType: Byte,
        seq: Int,
        payload: ByteArray?,
        keyBytes: ByteArray,
        mac: Mac? = null,
    ): ByteArray {
        val payloadLen = payload?.size ?: 0
        val bb = ByteBuffer.allocate(9 + payloadLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.put('M'.code.toByte())
        bb.put('S'.code.toByte())
        bb.put('G'.code.toByte())
        bb.put('P'.code.toByte())
        bb.put(pktType)
        bb.putInt(seq)
        if (payload != null && payloadLen > 0) {
            bb.put(payload)
        }
        return signUdpPacket(bb.array(), keyBytes, mac)
    }

    private fun startDirectRemoteUdp(ipsJson: String, port: Int, keyBase64: String): Boolean {
        stopDirectRemoteUdp()
        if (port <= 0 || port > 65535 || keyBase64.isBlank()) return false
        val keyBytes = try {
            Base64.decode(keyBase64, Base64.DEFAULT)
        } catch (_: Exception) {
            return false
        }
        if (keyBytes.size < 16) return false
        val parsedIps = mutableListOf<String>()
        try {
            val arr = JSONArray(ipsJson)
            for (i in 0 until arr.length().coerceAtMost(8)) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty() && !parsedIps.contains(s)) parsedIps.add(s)
            }
        } catch (_: Exception) {
            return false
        }
        if (parsedIps.isEmpty()) return false

        val gen = udpSessionGen.incrementAndGet()
        udpKeyBytes = keyBytes
        udpPort = port
        udpCandidateIps = parsedIps
        udpTargetAddr.set(null)
        udpConfirmed.set(false)
        udpConfirmedHost.set("")
        udpLastPongNs = 0L
        udpSeq.set(0)
        synchronized(udpWakeLock) {
            udpPendingEventQueue.clear()
            udpPendingGamepadBody = null
            udpPendingRelease = false
            udpPendingMoveDx = 0
            udpPendingMoveDy = 0
            udpPendingScrollDx = 0
            udpPendingScrollDy = 0
            udpPendingZoomDelta = 0
            udpPendingPacketQueue.clear()
            udpPendingLaserQueue.clear()
            udpPendingLaserDx = 0
            udpPendingLaserDy = 0
            udpLastButtonSig = 0
            udpLastSentBody = null
            udpEchoRemaining = 0
            udpLastTxNs = 0L
        }

        val sock = try {
            DatagramSocket().apply { soTimeout = 1000 }
        } catch (_: Exception) {
            return false
        }
        udpSocket = sock
        udpActive.set(true)
        acquireRemotePowerLocks()

        val recvThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {
            }
            val recvMac = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(keyBytes, "HmacSHA256"))
            }
            val buf = ByteArray(128)
            while (udpActive.get() && udpSessionGen.get() == gen) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    if (pkt.length != 17) continue
                    if (buf[0] != 'M'.code.toByte() || buf[1] != 'S'.code.toByte() || buf[2] != 'P'.code.toByte() || buf[3] != 'A'.code.toByte()) continue
                    recvMac.reset()
                    recvMac.update(buf, 0, 9)
                    val digest = recvMac.doFinal()
                    val gotTag = buf.copyOfRange(9, 17)
                    val expTag = digest.copyOfRange(0, 8)
                    if (!MessageDigest.isEqual(gotTag, expTag)) continue
                    val addr = pkt.address ?: continue
                    udpTargetAddr.set(addr)
                    udpConfirmedHost.set(addr.hostAddress ?: "")
                    udpLastPongNs = System.nanoTime()
                    udpConfirmed.set(true)
                } catch (_: java.net.SocketTimeoutException) {
                    val last = udpLastPongNs
                    if (udpConfirmed.get() && last > 0L && (System.nanoTime() - last) > 6_000_000_000L) {
                        udpConfirmed.set(false)
                    }
                } catch (_: Exception) {
                    if (!udpActive.get() || udpSessionGen.get() != gen) break
                }
            }
        }, "MyServerDirectUdpRecv")
        recvThread.isDaemon = true
        udpRecvThread = recvThread
        recvThread.start()

        val sendThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {
            }
            val sendMac = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(keyBytes, "HmacSHA256"))
            }
            val resolvedAddrs = parsedIps.mapNotNull { ipStr ->
                try { InetAddress.getByName(ipStr) } catch (_: Exception) { null }
            }
            if (resolvedAddrs.isEmpty()) {
                stopDirectRemoteUdp()
                return@Thread
            }
            var lastProbeNs = 0L
            while (udpActive.get() && udpSessionGen.get() == gen) {
                var eventBody: ByteArray? = null
                var analogBody: ByteArray? = null
                var doRelease = false
                var echoBody: ByteArray? = null
                var moveDx = 0
                var moveDy = 0
                var scrollDx = 0
                var scrollDy = 0
                var zoomDelta = 0
                var orderedPackets: MutableList<Pair<Byte, ByteArray>>? = null
                var laserCtrlMode: Int? = null
                var laserDx = 0
                var laserDy = 0
                synchronized(udpWakeLock) {
                    eventBody = udpPendingEventQueue.pollFirst()
                    analogBody = udpPendingGamepadBody
                    udpPendingGamepadBody = null
                    doRelease = udpPendingRelease
                    udpPendingRelease = false
                    if (!udpPendingPacketQueue.isEmpty()) {
                        orderedPackets = ArrayList(udpPendingPacketQueue.size)
                        while (true) {
                            val pkt = udpPendingPacketQueue.pollFirst() ?: break
                            orderedPackets!!.add(pkt)
                        }
                    }
                    moveDx = udpPendingMoveDx
                    moveDy = udpPendingMoveDy
                    udpPendingMoveDx = 0
                    udpPendingMoveDy = 0
                    scrollDx = udpPendingScrollDx
                    scrollDy = udpPendingScrollDy
                    udpPendingScrollDx = 0
                    udpPendingScrollDy = 0
                    zoomDelta = udpPendingZoomDelta
                    udpPendingZoomDelta = 0
                    laserCtrlMode = udpPendingLaserQueue.pollFirst()
                    laserDx = udpPendingLaserDx
                    laserDy = udpPendingLaserDy
                    udpPendingLaserDx = 0
                    udpPendingLaserDy = 0
                    if (
                        eventBody == null
                        && analogBody == null
                        && !doRelease
                        && orderedPackets == null
                        && moveDx == 0 && moveDy == 0
                        && scrollDx == 0 && scrollDy == 0
                        && zoomDelta == 0
                        && laserCtrlMode == null
                        && laserDx == 0 && laserDy == 0
                    ) {
                        val waitMs = when {
                            udpEchoRemaining > 0 -> 18L
                            udpLastButtonSig != 0 -> 80L
                            else -> 250L
                        }
                        try { udpWakeLock.wait(waitMs) } catch (_: InterruptedException) {}
                        eventBody = udpPendingEventQueue.pollFirst()
                        analogBody = udpPendingGamepadBody
                        udpPendingGamepadBody = null
                        doRelease = udpPendingRelease
                        udpPendingRelease = false
                        if (!udpPendingPacketQueue.isEmpty()) {
                            orderedPackets = ArrayList(udpPendingPacketQueue.size)
                            while (true) {
                                val pkt = udpPendingPacketQueue.pollFirst() ?: break
                                orderedPackets!!.add(pkt)
                            }
                        }
                        moveDx = udpPendingMoveDx
                        moveDy = udpPendingMoveDy
                        udpPendingMoveDx = 0
                        udpPendingMoveDy = 0
                        scrollDx = udpPendingScrollDx
                        scrollDy = udpPendingScrollDy
                        udpPendingScrollDx = 0
                        udpPendingScrollDy = 0
                        zoomDelta = udpPendingZoomDelta
                        udpPendingZoomDelta = 0
                        laserCtrlMode = udpPendingLaserQueue.pollFirst()
                        laserDx = udpPendingLaserDx
                        laserDy = udpPendingLaserDy
                        udpPendingLaserDx = 0
                        udpPendingLaserDy = 0
                        if (
                            eventBody == null
                            && analogBody == null
                            && !doRelease
                            && orderedPackets == null
                            && moveDx == 0 && moveDy == 0
                            && scrollDx == 0 && scrollDy == 0
                            && zoomDelta == 0
                            && laserCtrlMode == null
                            && laserDx == 0 && laserDy == 0
                        ) {
                            val nowIdleNs = System.nanoTime()
                            val lastBody = udpLastSentBody
                            if (lastBody != null) {
                                if (udpEchoRemaining > 0) {
                                    udpEchoRemaining -= 1
                                    echoBody = lastBody
                                } else if (udpLastButtonSig != 0 && (nowIdleNs - udpLastTxNs) >= 80_000_000L) {
                                    echoBody = lastBody
                                }
                            }
                        }
                    }
                }
                if (!udpActive.get() || udpSessionGen.get() != gen) break

                val curTarget = udpTargetAddr.get()
                if (doRelease && curTarget != null) {
                    val seq = udpSeq.incrementAndGet()
                    val pktBytes = buildSignedUdpPacket(4.toByte(), seq, null, keyBytes, sendMac)
                    try { sock.send(DatagramPacket(pktBytes, pktBytes.size, curTarget, port)) } catch (_: Exception) {}
                    udpLastTxNs = System.nanoTime()
                }
                val primaryBody = eventBody ?: analogBody
                if (primaryBody != null && curTarget != null) {
                    val seq = udpSeq.incrementAndGet()
                    val pktBytes = buildSignedUdpPacket(2.toByte(), seq, primaryBody, keyBytes, sendMac)
                    try { sock.send(DatagramPacket(pktBytes, pktBytes.size, curTarget, port)) } catch (_: Exception) {}
                    synchronized(udpWakeLock) {
                        udpLastSentBody = primaryBody
                        udpLastTxNs = System.nanoTime()
                    }
                }
                if (eventBody != null && analogBody != null && curTarget != null) {
                    val seq = udpSeq.incrementAndGet()
                    val pktBytes = buildSignedUdpPacket(2.toByte(), seq, analogBody, keyBytes, sendMac)
                    try { sock.send(DatagramPacket(pktBytes, pktBytes.size, curTarget, port)) } catch (_: Exception) {}
                    synchronized(udpWakeLock) {
                        udpLastSentBody = analogBody
                        udpLastTxNs = System.nanoTime()
                    }
                }
                if (echoBody != null && curTarget != null) {
                    val seq = udpSeq.incrementAndGet()
                    val pktBytes = buildSignedUdpPacket(2.toByte(), seq, echoBody, keyBytes, sendMac)
                    try { sock.send(DatagramPacket(pktBytes, pktBytes.size, curTarget, port)) } catch (_: Exception) {}
                    udpLastTxNs = System.nanoTime()
                }
                if (orderedPackets != null && curTarget != null) {
                    for ((pktType, pktBody) in orderedPackets!!) {
                        val seq = udpSeq.incrementAndGet()
                        val pktBytes = buildSignedUdpPacket(pktType, seq, pktBody, keyBytes, sendMac)
                        try { sock.send(DatagramPacket(pktBytes, pktBytes.size, curTarget, port)) } catch (_: Exception) {}
                        udpLastTxNs = System.nanoTime()
                    }
                }
                if ((moveDx != 0 || moveDy != 0) && curTarget != null) {
                    val bbMove = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                    bbMove.putShort(moveDx.coerceIn(-200, 200).toShort())
                    bbMove.putShort(moveDy.coerceIn(-200, 200).toShort())
                    val seq = udpSeq.incrementAndGet()
                    val pktBytes = buildSignedUdpPacket(3.toByte(), seq, bbMove.array(), keyBytes, sendMac)
                    try { sock.send(DatagramPacket(pktBytes, pktBytes.size, curTarget, port)) } catch (_: Exception) {}
                    udpLastTxNs = System.nanoTime()
                }
                if ((scrollDx != 0 || scrollDy != 0) && curTarget != null) {
                    val bbScroll = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                    bbScroll.putShort(scrollDx.coerceIn(-240, 240).toShort())
                    bbScroll.putShort(scrollDy.coerceIn(-240, 240).toShort())
                    val seq = udpSeq.incrementAndGet()
                    val pktBytes = buildSignedUdpPacket(8.toByte(), seq, bbScroll.array(), keyBytes, sendMac)
                    try { sock.send(DatagramPacket(pktBytes, pktBytes.size, curTarget, port)) } catch (_: Exception) {}
                    udpLastTxNs = System.nanoTime()
                }
                if (zoomDelta != 0 && curTarget != null) {
                    val bbZoom = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
                    bbZoom.putShort(zoomDelta.coerceIn(-240, 240).toShort())
                    val seq = udpSeq.incrementAndGet()
                    val pktBytes = buildSignedUdpPacket(7.toByte(), seq, bbZoom.array(), keyBytes, sendMac)
                    try { sock.send(DatagramPacket(pktBytes, pktBytes.size, curTarget, port)) } catch (_: Exception) {}
                    udpLastTxNs = System.nanoTime()
                }
                if (laserCtrlMode != null && curTarget != null) {
                    val bbLaser = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
                    bbLaser.put(laserCtrlMode!!.coerceIn(0, 4).toByte())
                    bbLaser.putShort(0.toShort())
                    bbLaser.putShort(0.toShort())
                    val seq = udpSeq.incrementAndGet()
                    val pktBytes = buildSignedUdpPacket(5.toByte(), seq, bbLaser.array(), keyBytes, sendMac)
                    try { sock.send(DatagramPacket(pktBytes, pktBytes.size, curTarget, port)) } catch (_: Exception) {}
                    udpLastTxNs = System.nanoTime()
                }
                if ((laserDx != 0 || laserDy != 0) && curTarget != null) {
                    val bbLaser = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
                    bbLaser.put(2.toByte())
                    bbLaser.putShort(laserDx.coerceIn(-250, 250).toShort())
                    bbLaser.putShort(laserDy.coerceIn(-250, 250).toShort())
                    val seq = udpSeq.incrementAndGet()
                    val pktBytes = buildSignedUdpPacket(5.toByte(), seq, bbLaser.array(), keyBytes, sendMac)
                    try { sock.send(DatagramPacket(pktBytes, pktBytes.size, curTarget, port)) } catch (_: Exception) {}
                    udpLastTxNs = System.nanoTime()
                }

                val nowNs = System.nanoTime()
                val probeIntervalNs = if (udpConfirmed.get()) 2_500_000_000L else 400_000_000L
                if (nowNs - lastProbeNs >= probeIntervalNs) {
                    lastProbeNs = nowNs
                    val targetsToPing = if (udpConfirmed.get() && curTarget != null) listOf(curTarget) else resolvedAddrs
                    for (tAddr in targetsToPing) {
                        val seq = udpSeq.incrementAndGet()
                        val pingPkt = buildSignedUdpPacket(1.toByte(), seq, null, keyBytes, sendMac)
                        try { sock.send(DatagramPacket(pingPkt, pingPkt.size, tAddr, port)) } catch (_: Exception) {}
                    }
                }
            }
        }, "MyServerDirectUdpSend")
        sendThread.isDaemon = true
        udpSenderThread = sendThread
        sendThread.start()
        return true
    }

    private fun stopDirectRemoteUdp() {
        udpSessionGen.incrementAndGet()
        udpActive.set(false)
        udpConfirmed.set(false)
        udpConfirmedHost.set("")
        udpTargetAddr.set(null)
        udpLastPongNs = 0L
        synchronized(udpWakeLock) {
            udpPendingEventQueue.clear()
            udpPendingGamepadBody = null
            udpPendingRelease = false
            udpPendingMoveDx = 0
            udpPendingMoveDy = 0
            udpPendingScrollDx = 0
            udpPendingScrollDy = 0
            udpPendingZoomDelta = 0
            udpPendingPacketQueue.clear()
            udpPendingLaserQueue.clear()
            udpPendingLaserDx = 0
            udpPendingLaserDy = 0
            udpLastButtonSig = 0
            udpLastSentBody = null
            udpEchoRemaining = 0
            udpLastTxNs = 0L
            udpWakeLock.notifyAll()
        }
        val s = udpSocket
        udpSocket = null
        if (s != null) {
            try { s.close() } catch (_: Exception) {}
        }
        udpRecvThread = null
        udpSenderThread = null
        releaseRemotePowerLocks()
    }

    private fun enqueueDirectGamepadUdp(buttons: Int, lt: Int, rt: Int, lx: Int, ly: Int, rx: Int, ry: Int): Boolean {
        if (!udpActive.get() || !udpConfirmed.get() || udpTargetAddr.get() == null) return false
        val bb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort((buttons and 0xFFFF).toShort())
        bb.put(lt.coerceIn(0, 255).toByte())
        bb.put(rt.coerceIn(0, 255).toByte())
        bb.putShort(lx.coerceIn(-32768, 32767).toShort())
        bb.putShort(ly.coerceIn(-32768, 32767).toShort())
        bb.putShort(rx.coerceIn(-32768, 32767).toShort())
        bb.putShort(ry.coerceIn(-32768, 32767).toShort())
        val payload = bb.array()
        val btnSig = (buttons and 0xFFFF) or ((lt and 0xFF) shl 16) or ((rt and 0xFF) shl 24)
        val zeroStick = (lx == 0 && ly == 0 && rx == 0 && ry == 0)
        synchronized(udpWakeLock) {
            if (btnSig != udpLastButtonSig) {
                udpLastButtonSig = btnSig
                while (udpPendingEventQueue.size >= 16) {
                    udpPendingEventQueue.pollFirst()
                }
                udpPendingEventQueue.addLast(payload)
                udpPendingGamepadBody = null
                udpEchoRemaining = 1
            } else {
                udpPendingGamepadBody = payload
                if (zeroStick) {
                    udpEchoRemaining = 1
                }
            }
            udpWakeLock.notify()
        }
        return true
    }

    private fun enqueueDirectReleaseUdp(): Boolean {
        if (!udpActive.get() || !udpConfirmed.get() || udpTargetAddr.get() == null) return false
        synchronized(udpWakeLock) {
            udpPendingEventQueue.clear()
            udpPendingGamepadBody = null
            udpLastButtonSig = 0
            udpLastSentBody = null
            udpEchoRemaining = 0
            udpPendingRelease = true
            udpWakeLock.notify()
        }
        return true
    }

    private fun enqueueDirectMouseMoveUdp(dx: Int, dy: Int): Boolean {
        if (!udpActive.get() || !udpConfirmed.get() || udpTargetAddr.get() == null) return false
        if (dx == 0 && dy == 0) return true
        synchronized(udpWakeLock) {
            udpPendingMoveDx = (udpPendingMoveDx + dx).coerceIn(-200, 200)
            udpPendingMoveDy = (udpPendingMoveDy + dy).coerceIn(-200, 200)
            udpWakeLock.notify()
        }
        return true
    }

    private fun enqueueDirectScrollUdp(dx: Int, dy: Int): Boolean {
        if (!udpActive.get() || !udpConfirmed.get() || udpTargetAddr.get() == null) return false
        if (dx == 0 && dy == 0) return true
        synchronized(udpWakeLock) {
            udpPendingScrollDx = (udpPendingScrollDx + dx).coerceIn(-240, 240)
            udpPendingScrollDy = (udpPendingScrollDy + dy).coerceIn(-240, 240)
            udpWakeLock.notify()
        }
        return true
    }

    private fun enqueueDirectZoomUdp(delta: Int): Boolean {
        if (!udpActive.get() || !udpConfirmed.get() || udpTargetAddr.get() == null) return false
        if (delta == 0) return true
        synchronized(udpWakeLock) {
            udpPendingZoomDelta = (udpPendingZoomDelta + delta).coerceIn(-240, 240)
            udpWakeLock.notify()
        }
        return true
    }

    private fun enqueueDirectClickUdp(btnIdx: Int, actIdx: Int): Boolean {
        if (!udpActive.get() || !udpConfirmed.get() || udpTargetAddr.get() == null) return false
        val cleanBtn = btnIdx.coerceIn(0, 2).toByte()
        val cleanAct = actIdx.coerceIn(0, 3).toByte()
        synchronized(udpWakeLock) {
            if (udpPendingMoveDx != 0 || udpPendingMoveDy != 0) {
                val bbMove = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                bbMove.putShort(udpPendingMoveDx.coerceIn(-200, 200).toShort())
                bbMove.putShort(udpPendingMoveDy.coerceIn(-200, 200).toShort())
                udpPendingMoveDx = 0
                udpPendingMoveDy = 0
                if (udpPendingPacketQueue.size >= 30) {
                    udpPendingPacketQueue.pollFirst()
                }
                udpPendingPacketQueue.addLast(Pair(3.toByte(), bbMove.array()))
            }
            while (udpPendingPacketQueue.size >= 30) {
                udpPendingPacketQueue.pollFirst()
            }
            udpPendingPacketQueue.addLast(Pair(6.toByte(), byteArrayOf(cleanBtn, cleanAct)))
            udpWakeLock.notify()
        }
        return true
    }

    private fun enqueueDirectKeyUdp(vk: Int, actCode: Int): Boolean {
        if (!udpActive.get() || !udpConfirmed.get() || udpTargetAddr.get() == null) return false
        val cleanAct = actCode.coerceIn(0, 3).toByte()
        val bb = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort((vk and 0xFFFF).toShort())
        bb.put(cleanAct)
        synchronized(udpWakeLock) {
            while (udpPendingPacketQueue.size >= 30) {
                udpPendingPacketQueue.pollFirst()
            }
            udpPendingPacketQueue.addLast(Pair(9.toByte(), bb.array()))
            udpWakeLock.notify()
        }
        return true
    }

    private fun enqueueDirectLaserModeUdp(mode: Int): Boolean {
        if (!udpActive.get() || !udpConfirmed.get() || udpTargetAddr.get() == null) return false
        val cleanMode = mode.coerceIn(0, 4)
        synchronized(udpWakeLock) {
            while (udpPendingLaserQueue.size >= 12) {
                udpPendingLaserQueue.pollFirst()
            }
            if (cleanMode == 0) {
                udpPendingLaserDx = 0
                udpPendingLaserDy = 0
            }
            udpPendingLaserQueue.addLast(cleanMode)
            udpWakeLock.notify()
        }
        return true
    }

    private fun enqueueDirectLaserStateUdp(active: Boolean): Boolean {
        return enqueueDirectLaserModeUdp(if (active) 1 else 0)
    }

    private fun enqueueDirectLaserScopeUdp(allDisplays: Boolean): Boolean {
        return enqueueDirectLaserModeUdp(if (allDisplays) 4 else 3)
    }

    private fun enqueueDirectLaserMoveUdp(dx: Int, dy: Int): Boolean {
        if (!udpActive.get() || !udpConfirmed.get() || udpTargetAddr.get() == null) return false
        if (dx == 0 && dy == 0) return true
        synchronized(udpWakeLock) {
            udpPendingLaserDx = (udpPendingLaserDx + dx).coerceIn(-250, 250)
            udpPendingLaserDy = (udpPendingLaserDy + dy).coerceIn(-250, 250)
            udpWakeLock.notify()
        }
        return true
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

    private fun openInstallUnknownAppsSettings() {
        runOnUiThread {
            try {
                Toast.makeText(applicationContext, "Enable 'Install unknown apps' for My-Server", Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {}
            try {
                val permIntent = Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                startActivity(permIntent)
            } catch (ex: Throwable) {
                android.util.Log.e(SelfUpdateReceiver.TAG, "open unknown apps settings failed", ex)
                try {
                    startActivity(
                        Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                } catch (_: Throwable) {}
            }
        }
    }

    private fun isAllowedSelfUpdateUrl(urlStr: String): Boolean {
        val parsed = try {
            java.net.URL(urlStr)
        } catch (_: Throwable) {
            return false
        }
        if (!"https".equals(parsed.protocol, ignoreCase = true)) return false
        val host = parsed.host?.lowercase(Locale.ROOT).orEmpty()
        return host == "github.com" || host.endsWith(".githubusercontent.com")
    }

    private fun startSelfUpdateDownload(rawUrl: String, filename: String, expectedSha256Raw: String) {
        val cleanUrl = rawUrl.trim()
        if (!isAllowedSelfUpdateUrl(cleanUrl)) {
            SelfUpdateReceiver.emitStateToJs("error", 0, 0L, 0L, "Update URL must be an HTTPS GitHub release URL")
            return
        }
        val expectedHash = expectedSha256Raw.trim()
            .removePrefix("sha256:")
            .removePrefix("SHA256:")
            .lowercase(Locale.ROOT)
        if (!Regex("^[0-9a-f]{64}$").matches(expectedHash)) {
            SelfUpdateReceiver.emitStateToJs("error", 0, 0L, 0L, "Missing or invalid update SHA-256 checksum")
            return
        }
        if (selfUpdateInFlight) {
            SelfUpdateReceiver.emitStateToJs("downloading", 0, 0L, 0L, "Update download already in progress")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val allowed = try { packageManager.canRequestPackageInstalls() } catch (_: Throwable) { false }
            if (!allowed) {
                pendingSelfUpdateArgs = Triple(cleanUrl, filename, expectedHash)
                pendingSelfUpdateWaitingPerm = true
                SelfUpdateReceiver.emitStateToJs("needs_permission", 0, 0L, 0L, "Enable 'Install unknown apps' to continue")
                openInstallUnknownAppsSettings()
                return
            }
        }
        pendingSelfUpdateWaitingPerm = false
        pendingSelfUpdateArgs = null
        selfUpdateCancelRequested = false
        selfUpdateInFlight = true
        SelfUpdateReceiver.emitStateToJs("starting", 0, 0L, 0L, "Connecting to release server...")

        val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "myserver-update.apk" }
            .let { if (it.lowercase(Locale.ROOT).endsWith(".apk")) it else "$it.apk" }
        val appCtx = applicationContext

        Thread {
            val notifMgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notifMgr != null) {
                try {
                    if (notifMgr.getNotificationChannel(SelfUpdateReceiver.CHANNEL_ID) == null) {
                        notifMgr.createNotificationChannel(
                            NotificationChannel(SelfUpdateReceiver.CHANNEL_ID, "My-Server Downloads", NotificationManager.IMPORTANCE_LOW)
                        )
                    }
                } catch (_: Throwable) {}
            }
            var conn: HttpURLConnection? = null
            var session: android.content.pm.PackageInstaller.Session? = null
            val updateDir = File(cacheDir, SelfUpdateReceiver.CACHE_SUBDIR).apply { mkdirs() }
            val partFile = File(updateDir, "self-update.apk.part")
            try {
                SelfUpdateReceiver.cleanupCache(appCtx)
                updateDir.mkdirs()

                // Manually follow HTTPS-only redirects (max 5 hops) to prevent downgrade redirects
                var targetUrl = cleanUrl
                var hops = 0
                while (true) {
                    if (selfUpdateCancelRequested) {
                        SelfUpdateReceiver.emitStateToJs("cancelled", 0, 0L, 0L, "Update cancelled")
                        return@Thread
                    }
                    if (!isAllowedSelfUpdateUrl(targetUrl)) {
                        throw java.io.IOException("Redirect blocked: untrusted update host")
                    }
                    val c = (java.net.URL(targetUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15000
                        readTimeout = 30000
                        instanceFollowRedirects = false
                        setRequestProperty("Accept", "application/octet-stream, application/vnd.android.package-archive, */*")
                        setRequestProperty("User-Agent", "MyServer-Android-Updater")
                    }
                    activeSelfUpdateConn = c
                    conn = c
                    c.connect()
                    val code = c.responseCode
                    if (code in 300..399) {
                        val loc = c.getHeaderField("Location").orEmpty().trim()
                        c.disconnect()
                        if (loc.isEmpty() || hops >= 5) {
                            throw java.io.IOException("Too many redirects (HTTP $code)")
                        }
                        targetUrl = java.net.URL(java.net.URL(targetUrl), loc).toString()
                        hops++
                        continue
                    }
                    if (code !in 200..299) {
                        throw java.io.IOException("Download failed (HTTP $code)")
                    }
                    break
                }

                val activeConn = conn ?: throw java.io.IOException("Connection lost")
                val totalBytes = activeConn.contentLengthLong
                var copied = 0L
                var lastEmitMs = 0L
                var lastPct = -1
                var firstB0 = -1
                var firstB1 = -1
                val md = MessageDigest.getInstance("SHA-256")

                activeConn.inputStream.use { inp ->
                    FileOutputStream(partFile).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (selfUpdateCancelRequested) {
                                SelfUpdateReceiver.emitStateToJs("cancelled", 0, copied, totalBytes, "Update cancelled")
                                return@Thread
                            }
                            val n = inp.read(buf)
                            if (n <= 0) break
                            if (copied == 0L && n >= 1) firstB0 = buf[0].toInt() and 0xFF
                            if (copied == 0L && n >= 2) firstB1 = buf[1].toInt() and 0xFF
                            if (copied == 1L && n >= 1 && firstB1 < 0) firstB1 = buf[0].toInt() and 0xFF
                            out.write(buf, 0, n)
                            md.update(buf, 0, n)
                            copied += n
                            val pct = if (totalBytes > 0L) ((copied * 100L) / totalBytes).toInt().coerceIn(0, 99) else 0
                            val nowMs = System.currentTimeMillis()
                            if (pct != lastPct || (nowMs - lastEmitMs) >= 160L) {
                                lastPct = pct
                                lastEmitMs = nowMs
                                val label = if (totalBytes > 0L) "Downloading update ($pct%)..." else "Downloading update..."
                                SelfUpdateReceiver.emitStateToJs("downloading", pct, copied, totalBytes, label)
                                try {
                                    val nb = NotificationCompat.Builder(this@MainActivity, SelfUpdateReceiver.CHANNEL_ID)
                                        .setSmallIcon(android.R.drawable.stat_sys_download)
                                        .setContentTitle("Downloading My-Server update")
                                        .setContentText(if (totalBytes > 0L) "$safeName · $pct%" else safeName)
                                        .setOnlyAlertOnce(true)
                                        .setOngoing(true)
                                        .setProgress(100, pct, totalBytes <= 0L)
                                    notifMgr?.notify(SelfUpdateReceiver.NOTIF_ID, nb.build())
                                } catch (_: Throwable) {}
                            }
                        }
                        out.flush()
                    }
                }

                if (selfUpdateCancelRequested) {
                    SelfUpdateReceiver.emitStateToJs("cancelled", 0, copied, totalBytes, "Update cancelled")
                    return@Thread
                }
                if (totalBytes > 0L && copied != totalBytes) {
                    throw java.io.IOException("Incomplete download ($copied / $totalBytes bytes)")
                }
                if (copied < 100L * 1024L || firstB0 != 0x50 || firstB1 != 0x4B) {
                    throw java.io.IOException("Downloaded file is not a valid APK")
                }

                SelfUpdateReceiver.emitStateToJs("verifying", 99, copied, totalBytes, "Verifying package...")
                if (!Regex("^[0-9a-f]{64}$").matches(expectedHash)) {
                    throw java.io.IOException("Missing or invalid update SHA-256 checksum")
                }
                val actualHash = md.digest().joinToString("") { "%02x".format(it) }
                if (!MessageDigest.isEqual(actualHash.toByteArray(Charsets.UTF_8), expectedHash.toByteArray(Charsets.UTF_8))) {
                    throw java.io.IOException("APK checksum verification failed (SHA-256 mismatch)")
                }

                val archInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getPackageArchiveInfo(
                        partFile.absolutePath,
                        PackageManager.PackageInfoFlags.of(0L)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getPackageArchiveInfo(partFile.absolutePath, 0)
                }
                if (archInfo == null || archInfo.packageName != packageName) {
                    throw java.io.IOException("Package ID mismatch or unreadable APK")
                }

                if (selfUpdateCancelRequested) {
                    SelfUpdateReceiver.emitStateToJs("cancelled", 0, copied, totalBytes, "Update cancelled")
                    return@Thread
                }

                SelfUpdateReceiver.emitStateToJs("staging", 100, copied, totalBytes, "Preparing installer...")
                val pi = packageManager.packageInstaller
                try {
                    for (info in pi.mySessions) {
                        if (info.installerPackageName == packageName && !info.isActive) {
                            try { pi.abandonSession(info.sessionId) } catch (_: Throwable) {}
                        }
                    }
                } catch (_: Throwable) {}

                val params = android.content.pm.PackageInstaller.SessionParams(
                    android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL
                ).apply {
                    setAppPackageName(packageName)
                    setSize(copied)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        setInstallReason(PackageManager.INSTALL_REASON_USER)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(android.content.pm.PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                    }
                }
                val sessionId = pi.createSession(params)
                activeSelfUpdateSessionId = sessionId
                val opened = pi.openSession(sessionId)
                session = opened

                FileInputStream(partFile).use { inp ->
                    opened.openWrite("self_update", 0L, copied).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (selfUpdateCancelRequested) {
                                try { opened.abandon() } catch (_: Throwable) {}
                                activeSelfUpdateSessionId = -1
                                SelfUpdateReceiver.emitStateToJs("cancelled", 0, copied, totalBytes, "Update cancelled")
                                return@Thread
                            }
                            val n = inp.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        opened.fsync(out)
                    }
                }

                try { partFile.delete() } catch (_: Throwable) {}

                val resultIntent = Intent(this@MainActivity, SelfUpdateReceiver::class.java).apply {
                    action = SelfUpdateReceiver.ACTION_INSTALL_RESULT
                }
                val piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) android.app.PendingIntent.FLAG_MUTABLE else 0)
                val pendingIntent = android.app.PendingIntent.getBroadcast(
                    this@MainActivity,
                    sessionId,
                    resultIntent,
                    piFlags
                )
                opened.commit(pendingIntent.intentSender)
                session = null
                activeSelfUpdateSessionId = -1
                SelfUpdateReceiver.emitStateToJs("confirming", 100, copied, totalBytes, "Opening system installer...")
            } catch (ex: Throwable) {
                try { session?.abandon() } catch (_: Throwable) {}
                activeSelfUpdateSessionId = -1
                try { notifMgr?.cancel(SelfUpdateReceiver.NOTIF_ID) } catch (_: Throwable) {}
                if (selfUpdateCancelRequested) {
                    SelfUpdateReceiver.emitStateToJs("cancelled", 0, 0L, 0L, "Update cancelled")
                } else {
                    val msg = ex.message ?: ex.javaClass.simpleName
                    android.util.Log.e(SelfUpdateReceiver.TAG, "Self-update error", ex)
                    SelfUpdateReceiver.emitStateToJs("error", 0, 0L, 0L, msg)
                    runOnUiThread {
                        try { Toast.makeText(appCtx, "Update failed: $msg", Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
                    }
                }
            } finally {
                try { conn?.disconnect() } catch (_: Throwable) {}
                activeSelfUpdateConn = null
                try { partFile.delete() } catch (_: Throwable) {}
                SelfUpdateReceiver.cleanupCache(appCtx)
                selfUpdateInFlight = false
            }
        }.start()
    }

    private fun cancelSelfUpdateInternal() {
        selfUpdateCancelRequested = true
        pendingSelfUpdateWaitingPerm = false
        pendingSelfUpdateArgs = null
        val appCtx = applicationContext
        Thread {
            try { activeSelfUpdateConn?.disconnect() } catch (_: Throwable) {}
            val sid = activeSelfUpdateSessionId
            if (sid >= 0) {
                try { packageManager.packageInstaller.abandonSession(sid) } catch (_: Throwable) {}
                activeSelfUpdateSessionId = -1
            }
            SelfUpdateReceiver.cleanupCache(appCtx)
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(SelfUpdateReceiver.NOTIF_ID)
            } catch (_: Throwable) {}
            SelfUpdateReceiver.emitStateToJs("cancelled", 0, 0L, 0L, "Update cancelled")
        }.start()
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

    fun shareWithExternalApp(url: String, filename: String, authToken: String) {
        val safeName = sanitizeDownloadFilename(filename)
        runOnUiThread {
            try {
                Toast.makeText(applicationContext, "Preparing share...", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
        Thread {
            var conn: HttpURLConnection? = null
            var tmpFile: File? = null
            try {
                val maxShareBytes = 256L * 1024L * 1024L
                val dir = File(cacheDir, "media_viewer_share")
                if (!dir.exists()) dir.mkdirs()
                val out = File(dir, safeName)
                val tmp = File(dir, ".share_${System.currentTimeMillis()}.part")
                tmpFile = tmp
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
                if (contentLen > maxShareBytes) {
                    runOnUiThread {
                        Toast.makeText(
                            applicationContext,
                            "File is too large (> 256 MB) to share directly. Use Share Link instead.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@Thread
                }
                val mimeType = guessMimeType(safeName, conn.contentType)
                val buf = ByteArray(65536)
                var written = 0L
                FileOutputStream(tmp).use { output ->
                    conn.inputStream.use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            written += n.toLong()
                            if (written > maxShareBytes) {
                                throw IllegalStateException("File exceeds 256 MB limit")
                            }
                            output.write(buf, 0, n)
                        }
                        output.flush()
                    }
                }
                if (out.exists()) {
                    try { out.delete() } catch (_: Exception) {}
                }
                if (!tmp.renameTo(out)) {
                    tmp.copyTo(out, overwrite = true)
                    tmp.delete()
                }
                tmpFile = null
                if (written <= 0L || !out.exists() || out.length() <= 0L) {
                    throw IllegalStateException("Downloaded file is empty")
                }
                val uri = FileProvider.getUriForFile(this, "${packageName}.myserverfileprovider", out)
                SelfShareUriGuard.authorize(uri)
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = mimeType
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri(safeName, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(sendIntent, "Share $safeName").apply {
                    clipData = ClipData.newRawUri(safeName, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runOnUiThread {
                    try {
                        startActivity(chooser)
                    } catch (_: Exception) {
                        Toast.makeText(applicationContext, "Unable to share $safeName", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                try { tmpFile?.delete() } catch (_: Exception) {}
                val detail = e.message?.take(60)?.let { " ($it)" } ?: ""
                runOnUiThread {
                    Toast.makeText(applicationContext, "Share failed$detail", Toast.LENGTH_SHORT).show()
                }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.start()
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
                val grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                runOnUiThread {
                    try {
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(targetUri, mimeType)
                            clipData = ClipData.newRawUri(safeName, targetUri)
                            addFlags(grantFlags or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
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

    private fun isAllowedExternalContentUri(uri: Uri): Boolean {
        if (!"content".equals(uri.scheme, ignoreCase = true)) return false
        val auth = uri.authority?.lowercase(Locale.ROOT).orEmpty()
        val ownPkg = packageName.lowercase(Locale.ROOT)
        if (auth.isEmpty()) return false
        if (auth == ownPkg || auth.startsWith("$ownPkg.")) {
            return SelfShareUriGuard.isAuthorizedSelfUri(this, uri)
        }
        return true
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
                if (uri != null && isAllowedExternalContentUri(uri)) {
                    ClipboardSyncClient.pushClipboardImageUriAsync(applicationContext, uri, force = true)
                }
            }
        } catch (_: Exception) {
        }
    }

    fun serveLocalMediaRequest(
        rawPath: String,
        requestHeaders: Map<String, String>? = null,
        method: String = "GET"
    ): WebResourceResponse? {
        if (rawPath.isBlank()) return null
        val isHead = method.equals("HEAD", ignoreCase = true)
        val errResp = { code: Int, reason: String ->
            WebResourceResponse(
                "text/plain",
                "utf-8",
                code,
                reason,
                mapOf("Cache-Control" to "no-store"),
                java.io.ByteArrayInputStream(reason.toByteArray(Charsets.UTF_8))
            )
        }
        return try {
            val hasPerm = hasMusicStoragePerm(this)
            if (!hasPerm) return errResp(403, "Storage permission required")
            val roots = collectAllowedLocalRoots(this)
            val target = File(rawPath).canonicalFile
            val allowed = roots.any { r ->
                target.absolutePath == r.absolutePath ||
                    target.absolutePath.startsWith(r.absolutePath.trimEnd('/') + "/")
            }
            if (!allowed || !target.exists() || !target.isFile) return errResp(404, "File not found")
            val ext = target.extension.lowercase(Locale.ROOT)
            val explicitMime = when (ext) {
                "mp3" -> "audio/mpeg"
                "flac" -> "audio/flac"
                "m4a", "m4b", "m4p" -> "audio/mp4"
                "aac" -> "audio/aac"
                "ogg", "oga" -> "audio/ogg"
                "opus" -> "audio/opus"
                "wav" -> "audio/wav"
                "wma" -> "audio/x-ms-wma"
                "aif", "aiff" -> "audio/aiff"
                "mp4" -> "video/mp4"
                "webm" -> "video/webm"
                "mkv" -> "video/x-matroska"
                else -> null
            }
            val mime = explicitMime ?: if (ext.isNotEmpty()) {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            } else {
                "application/octet-stream"
            }
            val fileLen = target.length()
            val etag = "\"${fileLen.toString(16)}-${target.lastModified().toString(16)}\""
            val rangeHeader = requestHeaders?.entries?.firstOrNull {
                it.key.equals("Range", ignoreCase = true)
            }?.value?.trim()
            if (!rangeHeader.isNullOrEmpty() && rangeHeader.lowercase(Locale.ROOT).startsWith("bytes=") && fileLen > 0L) {
                val rangeSpec = rangeHeader.substring(6).substringBefore(',').trim()
                val dashIdx = rangeSpec.indexOf('-')
                var validRange = dashIdx >= 0
                var start = 0L
                var end = fileLen - 1L
                if (validRange) {
                    val startStr = rangeSpec.substring(0, dashIdx).trim()
                    val endStr = rangeSpec.substring(dashIdx + 1).trim()
                    if (startStr.isEmpty() && endStr.isNotEmpty()) {
                        val suffixLen = endStr.toLongOrNull()
                        if (suffixLen == null || suffixLen <= 0L) {
                            validRange = false
                        } else {
                            start = if (suffixLen >= fileLen) 0L else (fileLen - suffixLen)
                            end = fileLen - 1L
                        }
                    } else if (startStr.isNotEmpty()) {
                        val parsedStart = startStr.toLongOrNull()
                        val parsedEnd = if (endStr.isEmpty()) (fileLen - 1L) else endStr.toLongOrNull()
                        if (parsedStart == null || parsedEnd == null || parsedStart < 0L || parsedEnd < parsedStart || parsedStart >= fileLen) {
                            validRange = false
                        } else {
                            start = parsedStart
                            end = if (parsedEnd >= fileLen) (fileLen - 1L) else parsedEnd
                        }
                    } else {
                        validRange = false
                    }
                }
                if (!validRange || start >= fileLen || end < start) {
                    val headers416 = mapOf(
                        "Accept-Ranges" to "bytes",
                        "Content-Range" to "bytes */$fileLen",
                        "ETag" to etag,
                        "Cache-Control" to "no-store",
                        "Access-Control-Allow-Origin" to "*",
                        "Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges, Content-Type"
                    )
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        416,
                        "Range Not Satisfiable",
                        headers416,
                        java.io.ByteArrayInputStream(ByteArray(0))
                    )
                }
                val contentLen = end - start + 1L
                val headers206 = mapOf(
                    "Accept-Ranges" to "bytes",
                    "Content-Range" to "bytes $start-$end/$fileLen",
                    "Content-Length" to contentLen.toString(),
                    "ETag" to etag,
                    "Cache-Control" to "no-store",
                    "Access-Control-Allow-Origin" to "*",
                    "Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges, Content-Type"
                )
                if (isHead) {
                    return WebResourceResponse(
                        mime,
                        null,
                        206,
                        "Partial Content",
                        headers206,
                        java.io.ByteArrayInputStream(ByteArray(0))
                    )
                }
                val raf = java.io.RandomAccessFile(target, "r")
                try {
                    raf.seek(start)
                } catch (e: Throwable) {
                    try { raf.close() } catch (_: Throwable) {}
                    throw e
                }
                val boundedStream = object : java.io.InputStream() {
                    private val lock = Any()
                    private var remaining = contentLen
                    @Volatile
                    private var closed = false
                    override fun read(): Int {
                        synchronized(lock) {
                            if (closed || remaining <= 0L) return -1
                            return try {
                                val b = raf.read()
                                if (b >= 0) remaining -= 1L
                                b
                            } catch (_: Throwable) {
                                -1
                            }
                        }
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        synchronized(lock) {
                            if (closed || remaining <= 0L) return -1
                            if (len <= 0) return 0
                            val toRead = if (len.toLong() > remaining) remaining.toInt() else len
                            return try {
                                val n = raf.read(b, off, toRead)
                                if (n > 0) remaining -= n.toLong()
                                n
                            } catch (_: Throwable) {
                                -1
                            }
                        }
                    }
                    override fun skip(n: Long): Long {
                        synchronized(lock) {
                            if (closed || n <= 0L || remaining <= 0L) return 0L
                            val toSkip = if (n > remaining) remaining else n
                            return try {
                                val cur = raf.filePointer
                                raf.seek(cur + toSkip)
                                remaining -= toSkip
                                toSkip
                            } catch (_: Throwable) {
                                0L
                            }
                        }
                    }
                    override fun available(): Int {
                        synchronized(lock) {
                            if (closed || remaining <= 0L) return 0
                            return if (remaining > Int.MAX_VALUE.toLong()) Int.MAX_VALUE else remaining.toInt()
                        }
                    }
                    override fun close() {
                        synchronized(lock) {
                            if (!closed) {
                                closed = true
                                try { raf.close() } catch (_: Throwable) {}
                            }
                        }
                    }
                }
                return WebResourceResponse(
                    mime,
                    null,
                    206,
                    "Partial Content",
                    headers206,
                    java.io.BufferedInputStream(boundedStream, 65536)
                )
            }
            val headers = mapOf(
                "Accept-Ranges" to "bytes",
                "Content-Length" to fileLen.toString(),
                "ETag" to etag,
                "Cache-Control" to "no-store",
                "Access-Control-Allow-Origin" to "*",
                "Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges, Content-Type"
            )
            if (isHead || fileLen <= 0L) {
                return WebResourceResponse(
                    mime,
                    null,
                    200,
                    "OK",
                    headers,
                    java.io.ByteArrayInputStream(ByteArray(0))
                )
            }
            val fis = java.io.FileInputStream(target)
            val safeStream = object : java.io.InputStream() {
                private val lock = Any()
                @Volatile
                private var closed = false
                override fun read(): Int {
                    synchronized(lock) {
                        if (closed) return -1
                        return try { fis.read() } catch (_: Throwable) { -1 }
                    }
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    synchronized(lock) {
                        if (closed) return -1
                        return try { fis.read(b, off, len) } catch (_: Throwable) { -1 }
                    }
                }
                override fun skip(n: Long): Long {
                    synchronized(lock) {
                        if (closed || n <= 0L) return 0L
                        return try { fis.skip(n) } catch (_: Throwable) { 0L }
                    }
                }
                override fun available(): Int {
                    synchronized(lock) {
                        if (closed) return 0
                        return try { fis.available() } catch (_: Throwable) { 0 }
                    }
                }
                override fun close() {
                    synchronized(lock) {
                        if (!closed) {
                            closed = true
                            try { fis.close() } catch (_: Throwable) {}
                        }
                    }
                }
            }
            WebResourceResponse(
                mime,
                null,
                200,
                "OK",
                headers,
                java.io.BufferedInputStream(safeStream, 65536)
            )
        } catch (_: Throwable) {
            errResp(500, "Unable to read local file")
        }
    }

    fun serveLocalAudioArtRequest(rawPath: String, requestHeaders: Map<String, String>? = null, maxSize: Int = 1280): WebResourceResponse? {
        if (rawPath.isBlank()) return null
        val errResp = { code: Int, reason: String, maxAge: Int ->
            WebResourceResponse(
                "text/plain",
                "utf-8",
                code,
                reason,
                mapOf(
                    "Cache-Control" to "private, max-age=$maxAge",
                    "Access-Control-Allow-Origin" to "*"
                ),
                java.io.ByteArrayInputStream(ByteArray(0))
            )
        }
        return try {
            val artFile = resolveOrBuildLocalAudioArtFile(this, rawPath, maxSize) ?: return errResp(404, "No artwork", 86400)
            val fileLen = artFile.length()
            val etag = "\"art-${fileLen.toString(16)}-${artFile.lastModified().toString(16)}\""
            val inm = requestHeaders?.entries?.firstOrNull {
                it.key.equals("If-None-Match", ignoreCase = true)
            }?.value?.trim()
            if (!inm.isNullOrEmpty() && inm.contains(etag)) {
                return WebResourceResponse(
                    "image/jpeg",
                    null,
                    304,
                    "Not Modified",
                    mapOf(
                        "ETag" to etag,
                        "Cache-Control" to "private, max-age=604800, immutable",
                        "Access-Control-Allow-Origin" to "*"
                    ),
                    java.io.ByteArrayInputStream(ByteArray(0))
                )
            }
            val headers = mapOf(
                "Content-Length" to fileLen.toString(),
                "ETag" to etag,
                "Cache-Control" to "private, max-age=604800, immutable",
                "Access-Control-Allow-Origin" to "*"
            )
            WebResourceResponse(
                "image/jpeg",
                null,
                200,
                "OK",
                headers,
                java.io.BufferedInputStream(java.io.FileInputStream(artFile), 16384)
            )
        } catch (_: Throwable) {
            errResp(404, "No artwork", 3600)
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
        private fun formatMlKitError(e: Throwable, prefix: String): String {
            val codePart = if (e is ApiException) " (code=${e.statusCode})" else ""
            val detail = (e.message ?: e.javaClass.simpleName).trim()
            return "$prefix$codePart: $detail"
        }

        @JavascriptInterface
        fun isNativeDocScannerAvailable(): Boolean {
            return try {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return false
                val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                if (am != null) {
                    val mi = android.app.ActivityManager.MemoryInfo()
                    am.getMemoryInfo(mi)
                    // ML Kit Document Scanner requires >= 1.7 GB total RAM
                    if (mi.totalMem in 1L..1_650_000_000L) return false
                }
                val gmsStatus = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(activity)
                if (gmsStatus == ConnectionResult.SERVICE_MISSING ||
                    gmsStatus == ConnectionResult.SERVICE_DISABLED ||
                    gmsStatus == ConnectionResult.SERVICE_INVALID
                ) {
                    return false
                }
                Class.forName("com.google.mlkit.vision.documentscanner.GmsDocumentScanning")
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun startNativeDocScanner(pageLimit: Int): Boolean {
            if (!isNativeDocScannerAvailable()) return false
            val limit = pageLimit.coerceIn(1, 30)
            activity.pruneStaleMlKitScanCache()
            activity.runOnUiThread {
                try {
                    val gmsAvail = GoogleApiAvailability.getInstance()
                    val gmsStatus = gmsAvail.isGooglePlayServicesAvailable(activity)
                    if (gmsStatus != ConnectionResult.SUCCESS) {
                        val reason = gmsAvail.getErrorString(gmsStatus)
                        activity.dispatchNativeDocScanResult(
                            JSONObject()
                                .put("status", "error")
                                .put("message", "Google Play Services unavailable ($reason, code=$gmsStatus)")
                                .put("fallback", false)
                        )
                        return@runOnUiThread
                    }
                    val options = GmsDocumentScannerOptions.Builder()
                        .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                        .setGalleryImportAllowed(true)
                        .setPageLimit(limit)
                        .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                        .build()
                    val scanner = GmsDocumentScanning.getClient(options)
                    val launchScannerIntent = {
                        try {
                            scanner.getStartScanIntent(activity)
                                .addOnSuccessListener { intentSender ->
                                    try {
                                        @Suppress("DEPRECATION")
                                        activity.startIntentSenderForResult(
                                            intentSender,
                                            REQ_MLKIT_DOC_SCANNER,
                                            null,
                                            0,
                                            0,
                                            0
                                        )
                                    } catch (e: Throwable) {
                                        activity.dispatchNativeDocScanResult(
                                            JSONObject()
                                                .put("status", "error")
                                                .put("message", formatMlKitError(e, "Could not launch ML Kit"))
                                                .put("fallback", false)
                                        )
                                    }
                                }
                                .addOnFailureListener { e ->
                                    activity.dispatchNativeDocScanResult(
                                        JSONObject()
                                            .put("status", "error")
                                            .put("message", formatMlKitError(e, "ML Kit error"))
                                            .put("fallback", false)
                                    )
                                }
                        } catch (e: Throwable) {
                            activity.dispatchNativeDocScanResult(
                                JSONObject()
                                    .put("status", "error")
                                    .put("message", formatMlKitError(e, "ML Kit init failed"))
                                    .put("fallback", false)
                            )
                        }
                    }

                    val moduleInstallClient = ModuleInstall.getClient(activity)
                    moduleInstallClient.areModulesAvailable(scanner)
                        .addOnSuccessListener { availResp ->
                            if (availResp.areModulesAvailable()) {
                                launchScannerIntent()
                            } else {
                                activity.dispatchNativeDocScanResult(
                                    JSONObject()
                                        .put("status", "downloading")
                                        .put("message", "Downloading Google ML Kit scanner module...")
                                )
                                val launchedOnce = AtomicBoolean(false)
                                val listener = object : InstallStatusListener {
                                    override fun onInstallStatusUpdated(update: ModuleInstallStatusUpdate) {
                                        when (update.installState) {
                                            ModuleInstallStatusUpdate.InstallState.STATE_COMPLETED -> {
                                                moduleInstallClient.unregisterListener(this)
                                                if (launchedOnce.compareAndSet(false, true)) {
                                                    launchScannerIntent()
                                                }
                                            }
                                            ModuleInstallStatusUpdate.InstallState.STATE_FAILED -> {
                                                moduleInstallClient.unregisterListener(this)
                                                activity.dispatchNativeDocScanResult(
                                                    JSONObject()
                                                        .put("status", "error")
                                                        .put("message", "ML Kit module download failed (code=${update.errorCode})")
                                                        .put("fallback", false)
                                                )
                                            }
                                            ModuleInstallStatusUpdate.InstallState.STATE_CANCELED -> {
                                                moduleInstallClient.unregisterListener(this)
                                                activity.dispatchNativeDocScanResult(
                                                    JSONObject()
                                                        .put("status", "error")
                                                        .put("message", "ML Kit module download cancelled")
                                                        .put("fallback", false)
                                                )
                                            }
                                        }
                                    }
                                }
                                val req = ModuleInstallRequest.newBuilder()
                                    .addApi(scanner)
                                    .setListener(listener)
                                    .build()
                                moduleInstallClient.installModules(req)
                                    .addOnSuccessListener { installResp ->
                                        if (installResp.areModulesAlreadyInstalled()) {
                                            moduleInstallClient.unregisterListener(listener)
                                            if (launchedOnce.compareAndSet(false, true)) {
                                                launchScannerIntent()
                                            }
                                        }
                                    }
                                    .addOnFailureListener { e ->
                                        moduleInstallClient.unregisterListener(listener)
                                        activity.dispatchNativeDocScanResult(
                                            JSONObject()
                                                .put("status", "error")
                                                .put("message", formatMlKitError(e, "ML Kit module install failed"))
                                                .put("fallback", false)
                                        )
                                    }
                            }
                        }
                        .addOnFailureListener {
                            // Fall back to direct intent request if ModuleInstall query itself is unsupported on this ROM
                            launchScannerIntent()
                        }
                } catch (e: Throwable) {
                    activity.dispatchNativeDocScanResult(
                        JSONObject()
                            .put("status", "error")
                            .put("message", formatMlKitError(e, "ML Kit initialization failed"))
                            .put("fallback", false)
                    )
                }
            }
            return true
        }

        @JavascriptInterface
        fun readNativeDocScanFileBase64(path: String): String {
            return try {
                val f = activity.resolveAllowedMlKitScanFile(path) ?: return ""
                val bytes = f.readBytes()
                if (bytes.isEmpty()) return ""
                Base64.encodeToString(bytes, Base64.NO_WRAP)
            } catch (_: Throwable) {
                ""
            }
        }

        @JavascriptInterface
        fun cleanupNativeDocScanFile(path: String): Boolean {
            return try {
                val f = activity.resolveAllowedMlKitScanFile(path) ?: return false
                f.delete()
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun updateMusicNotification(payloadJson: String) {
            if (payloadJson.isBlank()) return
            val obj = try {
                JSONObject(payloadJson)
            } catch (_: Throwable) {
                return
            }
            val playing = obj.optBoolean("playing", false)
            val hasTrack = obj.optBoolean("hasTrack", false)
            val keepForeground = obj.optBoolean("keepForeground", false)
            val ctx = activity.applicationContext
            if (!hasTrack) {
                clearMusicNotification()
                return
            }
            if (playing || keepForeground) {
                MusicPlaybackService.isKeepAliveActive = true
            }
            val svcIntent = Intent(ctx, MusicPlaybackService::class.java).apply {
                action = MusicPlaybackService.ACTION_UPDATE
                putExtra(MusicPlaybackService.EXTRA_PAYLOAD_JSON, payloadJson)
            }
            try {
                if (MusicPlaybackService.isRunning) {
                    ctx.startService(svcIntent)
                } else if ((playing || keepForeground) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    svcIntent.putExtra(MusicPlaybackService.EXTRA_STARTED_AS_FOREGROUND, true)
                    ctx.startForegroundService(svcIntent)
                } else {
                    ctx.startService(svcIntent)
                }
            } catch (_: Throwable) {}
        }

        @JavascriptInterface
        fun clearMusicNotification() {
            val ctx = activity.applicationContext
            try {
                val stopIntent = Intent(ctx, MusicPlaybackService::class.java).apply {
                    action = MusicPlaybackService.ACTION_STOP
                }
                if (MusicPlaybackService.isRunning) {
                    ctx.startService(stopIntent)
                } else {
                    ctx.stopService(Intent(ctx, MusicPlaybackService::class.java))
                }
            } catch (_: Throwable) {}
        }

        @JavascriptInterface
        fun setSystemBarTheme(isLight: Boolean) {
            activity.applySystemBarAppearance(isLight)
        }

        @JavascriptInterface
        fun getLocalMediaServerConfig(): String {
            return try {
                val pair = LocalMediaHttpServer.ensureStarted(activity.applicationContext) ?: return "{}"
                JSONObject()
                    .put("baseUrl", pair.first)
                    .put("token", pair.second)
                    .toString()
            } catch (_: Throwable) {
                "{}"
            }
        }

        @JavascriptInterface
        fun getAudioOutputInfo(): String {
            return activity.buildAudioOutputInfoJson()
        }

        @JavascriptInterface
        fun hasRecordAudioPermission(): Boolean {
            return ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        }

        @JavascriptInterface
        fun requestRecordAudioPermission() {
            val hasPerm = ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (hasPerm) {
                activity.runOnUiThread {
                    try {
                        activity.activeWebView?.evaluateJavascript(
                            "window.MusicPlayerUI && window.MusicPlayerUI.onMicPermissionResult && window.MusicPlayerUI.onMicPermissionResult(true);",
                            null
                        )
                    } catch (_: Throwable) {}
                }
                return
            }
            activity.runOnUiThread {
                try {
                    ActivityCompat.requestPermissions(
                        activity,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        REQ_AUDIO_RECORD_PERM
                    )
                } catch (_: Throwable) {
                    try {
                        activity.activeWebView?.evaluateJavascript(
                            "window.MusicPlayerUI && window.MusicPlayerUI.onMicPermissionResult && window.MusicPlayerUI.onMicPermissionResult(false);",
                            null
                        )
                    } catch (_: Throwable) {}
                }
            }
        }

        @JavascriptInterface
        fun startNativeCalCapture(calId: String, durationMs: Int): Boolean {
            return activity.startNativeCalCaptureInternal(calId, durationMs)
        }

        @JavascriptInterface
        fun stopNativeCalCapture() {
            activity.stopNativeCalCaptureInternal()
        }

        @JavascriptInterface
        fun takeNativeCalAudioPayload(): String {
            val p = activity.lastNativeCalPayloadJson
            activity.lastNativeCalPayloadJson = ""
            return p
        }

        @JavascriptInterface
        fun getMaterialYouColors(): String {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val toHex = { resId: Int ->
                        String.format("#%06X", 0xFFFFFF and activity.getColor(resId))
                    }
                    JSONObject().apply {
                        put("supported", true)
                        put("darkPri", toHex(android.R.color.system_accent1_200))
                        put("lightPri", toHex(android.R.color.system_accent1_600))
                        put("darkPc", toHex(android.R.color.system_accent2_700))
                        put("lightPc", toHex(android.R.color.system_accent2_100))
                    }.toString()
                } else {
                    "{\"supported\":false}"
                }
            } catch (_: Throwable) {
                "{\"supported\":false}"
            }
        }

        @JavascriptInterface
        fun vibrate(durationMs: Long) {
            activity.performHaptic(durationMs)
        }

        @JavascriptInterface
        fun enterGamepadLandscape() {
            activity.setRemoteKeepAwake(true)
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
        fun setRemoteKeepAwake(enabled: Boolean) {
            activity.setRemoteKeepAwake(enabled)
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
        fun setGyroFilterParams(smoothingNorm: Float) {
            activity.setGyroFilterSmoothing(smoothingNorm)
        }

        @JavascriptInterface
        fun startDirectRemoteUdp(ipsJson: String, port: Int, keyBase64: String): Boolean {
            return activity.startDirectRemoteUdp(ipsJson, port, keyBase64)
        }

        @JavascriptInterface
        fun stopDirectRemoteUdp() {
            activity.stopDirectRemoteUdp()
        }

        @JavascriptInterface
        fun isDirectRemoteUdpActive(): Boolean {
            return activity.udpActive.get() && activity.udpConfirmed.get()
        }

        @JavascriptInterface
        fun getDirectRemoteUdpHost(): String {
            return activity.udpConfirmedHost.get() ?: ""
        }

        @JavascriptInterface
        fun sendDirectGamepadUdp(buttons: Int, lt: Int, rt: Int, lx: Int, ly: Int, rx: Int, ry: Int): Boolean {
            return activity.enqueueDirectGamepadUdp(buttons, lt, rt, lx, ly, rx, ry)
        }

        @JavascriptInterface
        fun sendDirectReleaseUdp(): Boolean {
            return activity.enqueueDirectReleaseUdp()
        }

        @JavascriptInterface
        fun sendDirectMouseMoveUdp(dx: Int, dy: Int): Boolean {
            return activity.enqueueDirectMouseMoveUdp(dx, dy)
        }

        @JavascriptInterface
        fun sendDirectScrollUdp(dx: Int, dy: Int): Boolean {
            return activity.enqueueDirectScrollUdp(dx, dy)
        }

        @JavascriptInterface
        fun sendDirectZoomUdp(delta: Int): Boolean {
            return activity.enqueueDirectZoomUdp(delta)
        }

        @JavascriptInterface
        fun sendDirectClickUdp(btnIdx: Int, actIdx: Int): Boolean {
            return activity.enqueueDirectClickUdp(btnIdx, actIdx)
        }

        @JavascriptInterface
        fun sendDirectKeyUdp(vk: Int, actCode: Int): Boolean {
            return activity.enqueueDirectKeyUdp(vk, actCode)
        }

        @JavascriptInterface
        fun sendDirectLaserStateUdp(active: Boolean): Boolean {
            return activity.enqueueDirectLaserStateUdp(active)
        }

        @JavascriptInterface
        fun sendDirectLaserScopeUdp(allDisplays: Boolean): Boolean {
            return activity.enqueueDirectLaserScopeUdp(allDisplays)
        }

        @JavascriptInterface
        fun hasAirMouse(): Boolean {
            return activity.hasAirMouseHardware()
        }

        @JavascriptInterface
        fun startAirMouse(mode: Int, sensitivity: Float): Boolean {
            return activity.startAirMouseSensor(mode, sensitivity)
        }

        @JavascriptInterface
        fun stopAirMouse() {
            activity.stopAirMouseSensor()
        }

        @JavascriptInterface
        fun setAirMouseSensitivity(sensitivity: Float) {
            activity.airMouseSensitivity = sensitivity.coerceIn(0.5f, 3.0f)
        }

        @JavascriptInterface
        fun freezeAirMouseMs(durationMs: Long) {
            activity.freezeAirMouseMs(durationMs)
        }

        @JavascriptInterface
        fun consumeAirMouseDelta(): String {
            return activity.consumeAirMouseWsDelta()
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
            configureClipboardSyncV3(
                backendUrl,
                authToken,
                username = "",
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
            configureClipboardSyncV3(
                backendUrl,
                authToken,
                username = "",
                sendText = sendText,
                receiveText = receiveText,
                sendImage = sendImage,
                receiveImage = receiveImage
            )
        }

        @JavascriptInterface
        fun configureClipboardSyncV3(
            backendUrl: String,
            authToken: String,
            username: String,
            sendText: Boolean,
            receiveText: Boolean,
            sendImage: Boolean,
            receiveImage: Boolean
        ) {
            if (authToken.trim().isEmpty()) {
                clearClipboardSyncSession()
                return
            }
            val changed = ClipboardSyncClient.saveGranularConfig(
                activity,
                backendUrl,
                authToken,
                sendText,
                receiveText,
                sendImage,
                receiveImage,
                username = username
            )
            val shouldRun = sendText || receiveText || sendImage || receiveImage ||
                ClipboardSyncClient.isMobileShareEnabled(activity)
            if (shouldRun) {
                val targetAction = if (!ClipboardSyncService.isRunning) {
                    ClipboardSyncService.ACTION_START
                } else if (changed) {
                    ClipboardSyncService.ACTION_RECONNECT
                } else {
                    ""
                }
                if (targetAction.isNotEmpty()) {
                    val svcIntent = Intent(activity, ClipboardSyncService::class.java).apply {
                        action = targetAction
                    }
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && targetAction == ClipboardSyncService.ACTION_START) {
                            svcIntent.putExtra(ClipboardSyncService.EXTRA_STARTED_AS_FOREGROUND, true)
                            activity.startForegroundService(svcIntent)
                        } else {
                            activity.startService(svcIntent)
                        }
                    } catch (_: Exception) {
                    }
                }
            } else if (ClipboardSyncService.isRunning) {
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
        fun clearClipboardSyncSession() {
            ClipboardSyncClient.clearAuthSession(activity)
            if (ClipboardSyncService.isRunning) {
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
        fun shareWithExternalApp(url: String, filename: String, authToken: String) {
            activity.shareWithExternalApp(url = url, filename = filename, authToken = authToken)
        }

        private fun emitApkToast(title: String, message: String, @Suppress("UNUSED_PARAMETER") variant: String = "ok") {
            val fullMsg = if (message.isNotBlank()) "$title: $message" else title
            android.util.Log.i("MyServerAPK", fullMsg)
            activity.runOnUiThread {
                try {
                    Toast.makeText(activity, fullMsg, Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {}
            }
        }

        private fun ensureCanInstallPackages(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
            val allowed = try {
                activity.packageManager.canRequestPackageInstalls()
            } catch (ex: Throwable) {
                android.util.Log.e("MyServerAPK", "canRequestPackageInstalls failed", ex)
                return false
            }
            if (allowed) return true
            emitApkToast("Izin Install Diperlukan", "Aktifkan 'Install unknown apps' untuk My-Server", "warn")
            activity.runOnUiThread {
                try {
                    val permIntent = Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(permIntent)
                } catch (ex: Throwable) {
                    android.util.Log.e("MyServerAPK", "open unknown apps settings failed", ex)
                    try {
                        activity.startActivity(
                            Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                    } catch (ex2: Throwable) {
                        emitApkToast("Gagal buka pengaturan", ex2.message ?: "error", "err")
                    }
                }
            }
            return false
        }

        private fun resolveApkContentUri(apkFile: File): Pair<Uri, Boolean>? {
            // Prefer MediaStore content:// URI (accepted by system & 3rd-party installers like Solid Explorer)
            val msUri = resolveMediaStoreContentUri(apkFile, "application/vnd.android.package-archive")
            if (msUri != null) return msUri to true
            return try {
                val fpUri = FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.myserverfileprovider",
                    apkFile
                )
                fpUri to false
            } catch (ex: Throwable) {
                emitApkToast("APK URI Error", "${ex.javaClass.simpleName}: ${ex.message}", "err")
                null
            }
        }

        private fun isValidZipHeader(file: File): Boolean {
            return try {
                if (!file.exists() || !file.isFile || file.length() < 4L) return false
                FileInputStream(file).use { inp ->
                    val b0 = inp.read()
                    val b1 = inp.read()
                    b0 == 0x50 && b1 == 0x4B // 'P' 'K'
                }
            } catch (_: Throwable) {
                false
            }
        }

        private fun launchApkInstaller(apkFile: File): String {
            if (!ensureCanInstallPackages()) {
                return JSONObject().put("ok", true).put("needs_permission", true).toString()
            }
            if (!apkFile.exists() || !apkFile.isFile || apkFile.length() <= 0L) {
                emitApkToast("APK Install", "File not found or empty", "err")
                return JSONObject().put("ok", false).put("error", "APK file not found or empty").toString()
            }
            if (!isValidZipHeader(apkFile)) {
                emitApkToast("APK Tidak Valid", "Header file bukan ZIP/APK valid (${apkFile.name})", "err")
                return JSONObject().put("ok", false).put("error", "Invalid APK header").toString()
            }
            val uriPair = resolveApkContentUri(apkFile)
                ?: return JSONObject().put("ok", false).put("error", "Unable to resolve APK URI").toString()
            val apkUri = uriPair.first
            val isMediaStore = uriPair.second
            val grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            activity.runOnUiThread {
                try {
                    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(apkUri, "application/vnd.android.package-archive")
                        clipData = ClipData.newRawUri(apkFile.name, apkUri)
                        addFlags(grantFlags)
                    }
                    val chooser = Intent.createChooser(viewIntent, "Install ${apkFile.name}").apply {
                        clipData = ClipData.newRawUri(apkFile.name, apkUri)
                        addFlags(grantFlags or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(chooser)
                } catch (ex: Throwable) {
                    android.util.Log.e("MyServerAPK", "ACTION_VIEW chooser APK failed", ex)
                    emitApkToast("Gagal install APK", "${ex.javaClass.simpleName}: ${ex.message}", "err")
                }
            }
            return JSONObject().put("ok", true).toString()
        }

        @JavascriptInterface
        fun downloadAndInstallSelfUpdate(url: String, filename: String, expectedSha256: String) {
            this@MainActivity.startSelfUpdateDownload(url, filename, expectedSha256)
        }

        @JavascriptInterface
        fun cancelSelfUpdate() {
            this@MainActivity.cancelSelfUpdateInternal()
        }

        @JavascriptInterface
        fun downloadAndInstallApk(url: String, filename: String, authToken: String) {
            if (url.isBlank()) return
            Thread {
                if (!ensureCanInstallPackages()) return@Thread
            val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "app.apk" }
                .let { if (it.lowercase(Locale.ROOT).endsWith(".apk")) it else "$it.apk" }
            val notifId = (System.currentTimeMillis() and 0x7FFFFFFF).toInt()
            val notifMgr = activity.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val channelId = "myserver_downloads"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notifMgr != null) {
                try {
                    if (notifMgr.getNotificationChannel(channelId) == null) {
                        notifMgr.createNotificationChannel(
                            NotificationChannel(channelId, "My-Server Downloads", NotificationManager.IMPORTANCE_LOW)
                        )
                    }
                } catch (_: Throwable) {}
            }
            emitApkToast("Mengunduh APK", safeName, "ok")
                var conn: java.net.HttpURLConnection? = null
                try {
                    val dir = File(activity.cacheDir, "open_cache").apply { mkdirs() }
                    val outFile = File(dir, safeName)
                    if (outFile.exists()) outFile.delete()
                    conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 15000
                        readTimeout = 30000
                        instanceFollowRedirects = true
                        if (authToken.isNotBlank()) {
                            setRequestProperty("Authorization", "Bearer $authToken")
                        }
                    }
                    conn.connect()
                    if (conn.responseCode !in 200..299) {
                        emitApkToast("Gagal unduh APK", "HTTP ${conn.responseCode}", "err")
                        return@Thread
                    }
                    val total = conn.contentLengthLong
                    var copied = 0L
                    var lastPct = -1

                    // Download directly into MediaStore.Downloads on Android 10+ so the installer gets a real
                    // MediaStore content:// URI (exact same URI type that works for Phone APKs).
                    val useMediaStore = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    var msUri: Uri? = null
                    var fallbackFile: File? = null
                    val outStream: java.io.OutputStream = if (useMediaStore) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                            put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/My-Server")
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val inserted = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: throw java.io.IOException("Failed to create MediaStore download entry")
                        msUri = inserted
                        activity.contentResolver.openOutputStream(inserted)
                            ?: throw java.io.IOException("Failed to open MediaStore output stream")
                    } else {
                        val dlDir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                            "My-Server"
                        ).apply { mkdirs() }
                        val f = File(dlDir, safeName)
                        if (f.exists()) f.delete()
                        fallbackFile = f
                        FileOutputStream(f)
                    }

                    var firstB0 = -1
                    var firstB1 = -1
                    try {
                        conn.inputStream.use { inp ->
                            outStream.use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = inp.read(buf)
                                    if (n <= 0) break
                                    if (copied == 0L && n >= 1) firstB0 = buf[0].toInt() and 0xFF
                                    if (copied == 0L && n >= 2) firstB1 = buf[1].toInt() and 0xFF
                                    if (copied == 1L && n >= 1 && firstB1 < 0) firstB1 = buf[0].toInt() and 0xFF
                                    out.write(buf, 0, n)
                                    copied += n
                                    if (notifMgr != null && total > 0) {
                                        val pct = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                                        if (pct != lastPct && (pct % 5 == 0 || pct == 100)) {
                                            lastPct = pct
                                            try {
                                                val nb = NotificationCompat.Builder(activity, channelId)
                                                    .setSmallIcon(android.R.drawable.stat_sys_download)
                                                    .setContentTitle("Downloading $safeName")
                                                    .setContentText("$pct%")
                                                    .setProgress(100, pct, false)
                                                    .setOngoing(pct < 100)
                                                    .setOnlyAlertOnce(true)
                                                    .build()
                                                notifMgr.notify(notifId, nb)
                                            } catch (_: Throwable) {}
                                        }
                                    }
                                }
                            }
                        }
                    } catch (ioEx: Throwable) {
                        if (msUri != null) {
                            try { activity.contentResolver.delete(msUri, null, null) } catch (_: Throwable) {}
                        }
                        if (fallbackFile != null) {
                            try { fallbackFile.delete() } catch (_: Throwable) {}
                        }
                        throw ioEx
                    }
                    try { notifMgr?.cancel(notifId) } catch (_: Throwable) {}

                    if (copied < 4L || firstB0 != 0x50 || firstB1 != 0x4B) {
                        if (msUri != null) {
                            try { activity.contentResolver.delete(msUri, null, null) } catch (_: Throwable) {}
                        }
                        if (fallbackFile != null) {
                            try { fallbackFile.delete() } catch (_: Throwable) {}
                        }
                        emitApkToast("APK Tidak Valid", "Header file bukan ZIP/APK valid ($safeName)", "err")
                        return@Thread
                    }

                    if (msUri != null) {
                        val doneValues = ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }
                        try { activity.contentResolver.update(msUri, doneValues, null, null) } catch (_: Throwable) {}
                        val finalUri = msUri
                        activity.runOnUiThread {
                            try {
                                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(finalUri, "application/vnd.android.package-archive")
                                    clipData = ClipData.newRawUri(safeName, finalUri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                val chooser = Intent.createChooser(viewIntent, "Install $safeName").apply {
                                    clipData = ClipData.newRawUri(safeName, finalUri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                activity.startActivity(chooser)
                            } catch (ex: Throwable) {
                                android.util.Log.e("MyServerAPK", "MediaStore APK launch failed", ex)
                                emitApkToast("Gagal install APK", "${ex.javaClass.simpleName}: ${ex.message}", "err")
                            }
                        }
                    } else if (fallbackFile != null) {
                        launchApkInstaller(fallbackFile)
                    }
                } catch (ex: Throwable) {
                    try { notifMgr?.cancel(notifId) } catch (_: Throwable) {}
                    emitApkToast("Gagal unduh APK", "${ex.javaClass.simpleName}: ${ex.message}", "err")
                } finally {
                    try { conn?.disconnect() } catch (_: Throwable) {}
                }
            }.start()
        }

        @JavascriptInterface
        fun openNativeVideoPlayer(
            backendOriginUrl: String,
            authToken: String,
            playlistJson: String,
            startIndex: Int
        ) {
            openNativeMediaViewer(backendOriginUrl, authToken, playlistJson, startIndex, "")
        }

        @JavascriptInterface
        fun openNativeMediaViewer(
            backendOriginUrl: String,
            authToken: String,
            itemsJson: String,
            startIndex: Int,
            sourceRectJson: String
        ) {
            activity.runOnUiThread {
                try {
                    val parsedItems = MediaViewerSessionStore.parseItemsJson(itemsJson, defaultKind = "image")
                    if (parsedItems.isEmpty()) return@runOnUiThread
                    val rect = MediaViewerSessionStore.parseSourceRectJson(sourceRectJson)
                    val sid = MediaViewerSessionStore.putSession(
                        backendOrigin = backendOriginUrl,
                        authToken = authToken,
                        items = parsedItems,
                        startIndex = startIndex,
                        sourceRect = rect
                    )
                    MediaViewerSessionStore.onViewerClosedListener = { lastPath, lastIdx ->
                        activity.runOnUiThread {
                            try {
                                val escapedPath = org.json.JSONObject.quote(lastPath)
                                val js = "window.dispatchEvent(new CustomEvent('myserver:native-viewer-closed',{detail:{path:$escapedPath,index:$lastIdx}}));"
                                activity.activeWebView?.evaluateJavascript(js, null)
                            } catch (_: Exception) {
                            }
                        }
                    }
                    MediaViewerSessionStore.onItemDeletedListener = { deletedPath ->
                        activity.runOnUiThread {
                            try {
                                val escapedPath = org.json.JSONObject.quote(deletedPath)
                                val js = "window.dispatchEvent(new CustomEvent('myserver:native-viewer-deleted',{detail:{path:$escapedPath}}));"
                                activity.activeWebView?.evaluateJavascript(js, null)
                            } catch (_: Exception) {
                            }
                        }
                    }
                    val intent = Intent(activity, NativeVideoPlayerActivity::class.java).apply {
                        putExtra(NativeVideoPlayerActivity.EXTRA_SESSION_ID, sid)
                    }
                    activity.startActivity(intent)
                    activity.overridePendingTransition(android.R.anim.fade_in, 0)
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun openNativeRemoteScreen(configJson: String): Boolean {
            if (configJson.isBlank()) return false
            return try {
                val obj = JSONObject(configJson)
                val ipsArr = JSONArray()
                for (ip in ScreenStreamNativeBridge.collectLocalIpv4Addresses()) {
                    ipsArr.put(ip)
                }
                obj.put("localIps", ipsArr)
                val enriched = obj.toString()
                activity.runOnUiThread {
                    try {
                        NativeRemoteScreenActivity.onClosedListener = { reason ->
                            activity.runOnUiThread {
                                try {
                                    val escapedReason = JSONObject.quote(reason)
                                    val js = "window.dispatchEvent(new CustomEvent('myserver:native-screen-closed',{detail:{reason:$escapedReason}}));"
                                    activity.activeWebView?.evaluateJavascript(js, null)
                                } catch (_: Throwable) {
                                }
                            }
                        }
                        val intent = Intent(activity, NativeRemoteScreenActivity::class.java).apply {
                            putExtra(NativeRemoteScreenActivity.EXTRA_CONFIG_JSON, enriched)
                        }
                        activity.startActivity(intent)
                        activity.overridePendingTransition(android.R.anim.fade_in, 0)
                    } catch (_: Throwable) {
                    }
                }
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun getScreenHostStatusJson(): String {
            return try {
                val engine = when {
                    ScrcpyShizukuHost.isRunning() -> ScrcpyShizukuHost.activeMode
                    ScreenCaptureService.isRunning -> ScreenCaptureService.activeEngine
                    else -> if (ScrcpyShizukuHost.isTurboAvailable()) "turbo_ready" else "standard"
                }
                val running = ScrcpyShizukuHost.isRunning() || ScreenCaptureService.isRunning
                val hostStateObj = try {
                    JSONObject(ScreenStreamHostBridge.getHostStateJson())
                } catch (_: Throwable) {
                    JSONObject()
                }
                JSONObject().apply {
                    put("running", running)
                    put("engine", engine)
                    put("privacyPaused", ScrcpyShizukuHost.isPrivacyPaused || ScreenCaptureService.isPrivacyPaused || hostStateObj.optBoolean("privacy_paused", false))
                    put("screenOff", ScrcpyShizukuHost.isPhysicalScreenOff)
                    put("alwaysOn", ScrcpySessionManager.isAlwaysOnEnabled(activity))
                    put("alwaysOnSupported", ScrcpyShizukuHost.isTurboAvailable())
                    put("turboAvailable", ScrcpyShizukuHost.isTurboAvailable())
                    put("shizukuAuthorized", PrivilegedBridge.isShizukuAuthorized())
                    put("shizukuRunning", PrivilegedBridge.isShizukuRunning())
                    put("rootAvailable", PrivilegedBridge.isRootAvailable())
                    put("accessibilityEnabled", ScreenControlAccessibilityService.isEnabledInSettings(activity))
                    put("accessibilityConnected", ScreenControlAccessibilityService.isServiceConnected)
                    put("secureFlagWarning", ScreenCaptureService.secureFlagWarning)
                    put("thermalThrottled", ScreenCaptureService.thermalThrottled)
                    put("turboServiceRunning", TurboScreenHostService.isRunning)
                    put("activeScid", ScrcpyShizukuHost.activeScid)
                    put("activeStreamCount", ScrcpySessionManager.activeCount())
                    put("maxStreams", ScrcpySessionManager.MAX_CONCURRENT_STREAMS)
                    put("streams", JSONArray(ScrcpySessionManager.getStatusJson()))
                    put("audioStatus", ScrcpyShizukuHost.audioStatus)
                    put("controlStatus", ScrcpyShizukuHost.controlStatus)
                    put("keyboardMode", ScrcpyShizukuHost.keyboardMode)
                    put("uhidDisabled", ScrcpySessionManager.isUhidDisabledForDevice(activity.applicationContext, engine.takeIf { it == "shizuku" || it == "root" } ?: ScrcpySessionManager.currentPreferredExecMode(activity.applicationContext)))
                    put("uhidDisabledShizuku", ScrcpySessionManager.isUhidDisabledForDevice(activity.applicationContext, PrivilegedBridge.MODE_SHIZUKU))
                    put("uhidDisabledRoot", ScrcpySessionManager.isUhidDisabledForDevice(activity.applicationContext, PrivilegedBridge.MODE_ROOT))
                    put("uhidError", ScrcpySessionManager.lastUhidError)
                    put("audioError", ScrcpyShizukuHost.audioError)
                    put("controlError", ScrcpyShizukuHost.controlError)
                    val stopRsn = ScrcpyShizukuHost.lastStopReason
                    val displayErr = ScrcpyShizukuHost.lastError.ifEmpty {
                        if (!running && stopRsn.isNotEmpty() && stopRsn != "manual_stop" && stopRsn != "notification_stop" && stopRsn != "uhid_retry") {
                            "Stopped: $stopRsn"
                        } else {
                            ""
                        }
                    }
                    put("scrcpyLastError", displayErr)
                    put("lastStopReason", stopRsn)
                    put("hostState", hostStateObj)
                }.toString()
            } catch (_: Throwable) {
                "{}"
            }
        }

        @JavascriptInterface
        fun startScreenHost(configJson: String): Boolean {
            return try {
                val obj = if (configJson.isNotBlank()) JSONObject(configJson) else JSONObject()
                val ipsArr = JSONArray()
                for (ip in ScreenStreamNativeBridge.collectLocalIpv4Addresses()) {
                    ipsArr.put(ip)
                }
                obj.put("localIps", ipsArr)
                if (!obj.has("platform")) obj.put("platform", "android")
                val preferStandard = obj.optBoolean("forceStandard", false)
                ScreenCaptureService.onStateChanged = { notifyScreenHostStatusChanged() }

                if (!preferStandard && ScrcpyShizukuHost.isTurboAvailable()) {
                    val execMode = when {
                        PrivilegedBridge.isShizukuAuthorized() -> PrivilegedBridge.MODE_SHIZUKU
                        PrivilegedBridge.isRootAvailable() -> PrivilegedBridge.MODE_ROOT
                        else -> "standard"
                    }
                    obj.put("engine", execMode)
                    ScrcpySessionManager.saveHostConfigJson(activity.applicationContext, obj.toString())
                    ScrcpyShizukuHost.onStateChanged = { notifyScreenHostStatusChanged() }
                    val ok = ScrcpyShizukuHost.start(activity.applicationContext, obj.toString())
                    notifyScreenHostStatusChanged()
                    return ok
                }

                obj.put("engine", "standard")
                pendingScreenHostConfigJson = obj.toString()
                activity.runOnUiThread {
                    try {
                        val mpm = activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? android.media.projection.MediaProjectionManager
                        if (mpm != null) {
                            @Suppress("DEPRECATION")
                            activity.startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SCREEN_CAPTURE)
                        }
                    } catch (_: Throwable) {
                    }
                }
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun setScreenHostAlwaysOn(enabled: Boolean, configJson: String): Boolean {
            return try {
                val appCtx = activity.applicationContext
                if (configJson.isNotBlank()) {
                    val obj = JSONObject(configJson)
                    val ipsArr = JSONArray()
                    for (ip in ScreenStreamNativeBridge.collectLocalIpv4Addresses()) {
                        ipsArr.put(ip)
                    }
                    obj.put("localIps", ipsArr)
                    if (!obj.has("platform")) obj.put("platform", "android")
                    ScrcpySessionManager.saveHostConfigJson(appCtx, obj.toString())
                }
                if (enabled && !ScrcpyShizukuHost.isTurboAvailable()) {
                    ScrcpySessionManager.setAlwaysOnEnabled(appCtx, false)
                    notifyScreenHostStatusChanged()
                    return false
                }
                ScrcpySessionManager.setAlwaysOnEnabled(appCtx, enabled)
                if (enabled && !ScrcpyShizukuHost.isRunning() && ScrcpyShizukuHost.isTurboAvailable()) {
                    ScrcpyShizukuHost.onStateChanged = { notifyScreenHostStatusChanged() }
                    TurboScreenHostService.startAutoHost(appCtx)
                }
                notifyScreenHostStatusChanged()
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun stopScreenHost() {
            try {
                ScrcpySessionManager.stopAll()
            } catch (_: Throwable) {
            }
            try {
                val stopIntent = Intent(activity, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_STOP
                }
                activity.startService(stopIntent)
            } catch (_: Throwable) {
            }
            try {
                ScreenStreamHostBridge.stopHost()
            } catch (_: Throwable) {
            }
            notifyScreenHostStatusChanged()
        }

        @JavascriptInterface
        fun retryUhidKeyboard(): Boolean {
            return try {
                val appCtx = activity.applicationContext
                ScrcpySessionManager.resetUhidDisabled(appCtx)
                if (ScrcpyShizukuHost.isRunning() && ScrcpyShizukuHost.isTurboAvailable()) {
                    val savedCfg = ScrcpySessionManager.getSavedHostConfigJson(appCtx)
                    if (!savedCfg.isNullOrBlank()) {
                        Thread({
                            try {
                                ScrcpySessionManager.stopStream(ScrcpySessionManager.MAIN_STREAM_ID, fromService = false, reason = "uhid_retry")
                                Thread.sleep(220L)
                                ScrcpyShizukuHost.onStateChanged = { notifyScreenHostStatusChanged() }
                                ScrcpyShizukuHost.start(appCtx, savedCfg)
                            } catch (_: Throwable) {
                            } finally {
                                notifyScreenHostStatusChanged()
                            }
                        }, "MyServer-ManualUhidRetry").apply {
                            isDaemon = true
                            start()
                        }
                    }
                }
                notifyScreenHostStatusChanged()
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun getScreenHostLogsJson(): String {
            return try {
                val lines = ScrcpySessionManager.getLogsArray()
                val arr = JSONArray()
                for (ln in lines) arr.put(ln)
                val engine = when {
                    ScrcpyShizukuHost.isRunning() -> ScrcpyShizukuHost.activeMode
                    ScreenCaptureService.isRunning -> ScreenCaptureService.activeEngine
                    else -> if (ScrcpyShizukuHost.isTurboAvailable()) "turbo_ready" else "standard"
                }
                JSONObject().apply {
                    put("lines", arr)
                    put("text", lines.joinToString("\n"))
                    put("count", lines.size)
                    put("running", ScrcpyShizukuHost.isRunning() || ScreenCaptureService.isRunning)
                    put("engine", engine)
                    put("keyboardMode", ScrcpyShizukuHost.keyboardMode)
                    put("audioStatus", ScrcpyShizukuHost.audioStatus)
                    put("audioError", ScrcpyShizukuHost.audioError)
                    put("controlStatus", ScrcpyShizukuHost.controlStatus)
                    put("controlError", ScrcpyShizukuHost.controlError)
                    put("uhidError", ScrcpySessionManager.lastUhidError)
                    put("lastError", ScrcpyShizukuHost.lastError)
                    put("lastStopReason", ScrcpyShizukuHost.lastStopReason)
                    put("activeScid", ScrcpyShizukuHost.activeScid)
                }.toString()
            } catch (_: Throwable) {
                "{\"lines\":[],\"text\":\"\",\"count\":0}"
            }
        }

        @JavascriptInterface
        fun clearScreenHostLogs(): Boolean {
            return try {
                ScrcpySessionManager.clearLogs()
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun setScreenHostPrivacyPause(paused: Boolean) {
            try {
                ScreenStreamHostBridge.setPrivacyPaused(paused)
                if (ScrcpyShizukuHost.isRunning()) {
                    ScrcpyShizukuHost.setPrivacyPaused(paused)
                }
                if (ScreenCaptureService.isRunning && ScreenCaptureService.isPrivacyPaused != paused) {
                    val i = Intent(activity, ScreenCaptureService::class.java).apply {
                        action = ScreenCaptureService.ACTION_TOGGLE_PRIVACY
                    }
                    activity.startService(i)
                }
            } catch (_: Throwable) {
            }
            notifyScreenHostStatusChanged()
        }

        @JavascriptInterface
        fun decideScreenHostSession(sessionId: String, accepted: Boolean, reason: String): Boolean {
            return try {
                ScreenStreamHostBridge.decideHostSession(sessionId, accepted, reason)
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun openScreenControlAccessibilitySettings() {
            activity.runOnUiThread {
                try {
                    val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    activity.startActivity(intent)
                } catch (_: Throwable) {
                }
            }
        }

        @JavascriptInterface
        fun requestShizukuForScreenHost() {
            PrivilegedBridge.requestShizukuPermission { granted ->
                activity.runOnUiThread {
                    try {
                        Toast.makeText(
                            activity.applicationContext,
                            if (granted) "Shizuku authorized for Turbo mode" else "Shizuku not running or denied",
                            Toast.LENGTH_SHORT
                        ).show()
                    } catch (_: Throwable) {
                    }
                    notifyScreenHostStatusChanged()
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
                    put("accessibility_connected", ClipboardAccessibilityService.activeInstance != null)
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
        fun getCrashDiagnosticsJson(): String {
            return CrashDiagnosticsStore.getDiagnosticsPayloadJson(activity)
        }

        @JavascriptInterface
        fun clearCrashDiagnostics(): Boolean {
            return CrashDiagnosticsStore.clear(activity)
        }

        @JavascriptInterface
        fun recordJsCrashDiagnostic(summary: String, details: String) {
            val cleanSummary = summary.take(240)
            val cleanDetails = details.take(4096)
            Thread {
                CrashDiagnosticsStore.record(activity, "JS_ERROR", "error", cleanSummary, cleanDetails)
            }.start()
        }

        @JavascriptInterface
        fun shareCrashDiagnostics(): Boolean {
            return try {
                val report = CrashDiagnosticsStore.buildPlainTextReport(activity)
                val dir = File(activity.cacheDir, "crash_reports").apply { mkdirs() }
                val existing = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }.orEmpty()
                if (existing.size > 4) {
                    existing.drop(4).forEach { oldFile ->
                        try { oldFile.delete() } catch (_: Throwable) {}
                    }
                }
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())
                val outFile = File(dir, "myserver_crash_report_$stamp.txt")
                outFile.writeText(report, Charsets.UTF_8)
                if (!outFile.exists() || outFile.length() <= 0L) {
                    return false
                }
                val uri = FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.myserverfileprovider",
                    outFile
                )
                SelfShareUriGuard.authorize(uri)
                activity.runOnUiThread {
                    try {
                        val clip = try {
                            ClipData.newUri(activity.contentResolver, outFile.name, uri)
                        } catch (_: Throwable) {
                            ClipData.newRawUri(outFile.name, uri)
                        }
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            putExtra(Intent.EXTRA_SUBJECT, "My-Server Android Crash Report")
                            putExtra(Intent.EXTRA_TITLE, outFile.name)
                            clipData = clip
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        val chooser = Intent.createChooser(sendIntent, "Share Crash Log").apply {
                            clipData = clip
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        activity.startActivity(chooser)
                    } catch (_: Throwable) {
                        Toast.makeText(activity, "Unable to share crash log", Toast.LENGTH_SHORT).show()
                    }
                }
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun saveCrashDiagnostics(): String {
            var pendingUri: Uri? = null
            return try {
                val report = CrashDiagnosticsStore.buildPlainTextReport(activity)
                val bytes = report.toByteArray(Charsets.UTF_8)
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())
                val fileName = "myserver_crash_report_$stamp.txt"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MyServer/CrashLogs")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("MediaStore insert failed")
                    pendingUri = uri
                    val outStream = activity.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Unable to open output stream")
                    outStream.use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    activity.contentResolver.update(uri, doneValues, null, null)
                    pendingUri = null
                    JSONObject()
                        .put("ok", true)
                        .put("filename", fileName)
                        .put("location", "Downloads/MyServer/CrashLogs/$fileName")
                        .toString()
                } else {
                    try {
                        @Suppress("DEPRECATION")
                        val pubDir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                            "MyServer/CrashLogs"
                        )
                        if (!pubDir.exists()) pubDir.mkdirs()
                        val outFile = File(pubDir, fileName)
                        FileOutputStream(outFile).use { out ->
                            out.write(bytes)
                            out.flush()
                        }
                        JSONObject()
                            .put("ok", true)
                            .put("filename", fileName)
                            .put("location", "Downloads/MyServer/CrashLogs/$fileName")
                            .toString()
                    } catch (_: Throwable) {
                        val baseDir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: activity.filesDir
                        val fallbackDir = File(baseDir, "CrashLogs")
                        if (!fallbackDir.exists()) fallbackDir.mkdirs()
                        val outFile = File(fallbackDir, fileName)
                        FileOutputStream(outFile).use { out ->
                            out.write(bytes)
                            out.flush()
                        }
                        JSONObject()
                            .put("ok", true)
                            .put("filename", fileName)
                            .put("location", outFile.absolutePath)
                            .toString()
                    }
                }
            } catch (ex: Throwable) {
                val leftover = pendingUri
                if (leftover != null) {
                    try { activity.contentResolver.delete(leftover, null, null) } catch (_: Throwable) {}
                }
                JSONObject()
                    .put("ok", false)
                    .put("error", ex.message ?: "Unable to save crash log")
                    .toString()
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

        @JavascriptInterface
        fun getNativeBackupConfig(): String {
            return NativeBackupService.getConfigJson(activity).toString()
        }

        @JavascriptInterface
        fun saveNativeBackupConfig(configJson: String): String {
            val updated = NativeBackupService.saveConfigJson(activity, configJson)
            try {
                val svcIntent = Intent(activity, NativeBackupService::class.java).apply {
                    action = NativeBackupService.ACTION_SYNC_SCHEDULE
                }
                activity.startService(svcIntent)
            } catch (_: Exception) {
            }
            return updated.toString()
        }

        @JavascriptInterface
        fun syncNativeBackupAuth(serverUrl: String, fallbackUrl: String, authToken: String) {
            NativeBackupService.syncAuthContext(activity, serverUrl, fallbackUrl, authToken, "")
        }

        @JavascriptInterface
        fun syncNativeBackupAuthV2(profileKey: String, serverUrl: String, fallbackUrl: String, authToken: String) {
            NativeBackupService.syncAuthContext(activity, serverUrl, fallbackUrl, authToken, profileKey)
        }

        @JavascriptInterface
        fun clearNativeBackupSession() {
            NativeBackupService.clearActiveSession(activity)
        }

        @JavascriptInterface
        fun getNativeBackupStatus(): String {
            return NativeBackupService.getStatusJson(activity).toString()
        }

        @JavascriptInterface
        fun listLocalBackupFolders(): String {
            return NativeBackupService.getCachedLocalFoldersJson()
        }

        @JavascriptInterface
        fun refreshLocalBackupFoldersAsync() {
            NativeBackupService.refreshLocalFoldersAsync { jsonStr ->
                val quoted = JSONObject.quote(jsonStr)
                activity.runOnUiThread {
                    activity.activeWebView?.evaluateJavascript(
                        "if(typeof window.__onLocalBackupFoldersLoaded==='function'){window.__onLocalBackupFoldersLoaded(JSON.parse($quoted));}",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun getStableDeviceId(): String {
            return ClipboardSyncClient.getDeviceId(activity)
        }

        @JavascriptInterface
        fun getMobileShareFolder(): String {
            return JSONObject()
                .put("uri", ClipboardSyncClient.getMobileShareFolderUri(activity))
                .put("label", ClipboardSyncClient.getMobileShareFolderLabel(activity))
                .toString()
        }

        @JavascriptInterface
        @Suppress("DEPRECATION")
        fun pickMobileShareFolder() {
            activity.runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        )
                    }
                    activity.startActivityForResult(intent, REQ_MOBILE_SHARE_TREE_PICKER)
                } catch (_: Exception) {
                    Toast.makeText(activity, "Folder picker unavailable on this device", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun resetMobileShareFolder(): String {
            ClipboardSyncClient.resetMobileShareFolder(activity)
            return JSONObject()
                .put("uri", "")
                .put("label", ClipboardSyncClient.DEFAULT_MOBILE_SHARE_LABEL)
                .toString()
        }

        @JavascriptInterface
        fun getMobileShareConfig(): String {
            return JSONObject()
                .put("enabled", ClipboardSyncClient.isMobileShareEnabled(activity))
                .put("auto_extract", ClipboardSyncClient.isMobileShareAutoExtractEnabled(activity))
                .put("uri", ClipboardSyncClient.getMobileShareFolderUri(activity))
                .put("label", ClipboardSyncClient.getMobileShareFolderLabel(activity))
                .toString()
        }

        @JavascriptInterface
        fun setMobileShareConfig(enabled: Boolean, autoExtract: Boolean) {
            ClipboardSyncClient.setMobileShareEnabled(activity, enabled)
            ClipboardSyncClient.setMobileShareAutoExtractEnabled(activity, autoExtract)
            val shouldRun = ClipboardSyncClient.isAnyBackgroundServiceNeeded(activity) &&
                ClipboardSyncClient.getBackendUrl(activity).isNotEmpty() &&
                ClipboardSyncClient.getAuthToken(activity).isNotEmpty()
            val svcIntent = Intent(activity, ClipboardSyncService::class.java).apply {
                action = if (shouldRun) ClipboardSyncService.ACTION_START else ClipboardSyncService.ACTION_STOP
            }
            try {
                if (shouldRun && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ClipboardSyncService.isRunning) {
                    svcIntent.putExtra(ClipboardSyncService.EXTRA_STARTED_AS_FOREGROUND, true)
                    activity.startForegroundService(svcIntent)
                } else if (shouldRun || ClipboardSyncService.isRunning) {
                    activity.startService(svcIntent)
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun downloadMobileShareItem(jsonStr: String) {
            if (jsonStr.isBlank()) return
            val svcIntent = Intent(activity, ClipboardSyncService::class.java).apply {
                action = ClipboardSyncService.ACTION_DOWNLOAD_MOBILE_SHARE
                putExtra(ClipboardSyncService.EXTRA_MOBILE_SHARE_JSON, jsonStr)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ClipboardSyncService.isRunning) {
                    svcIntent.putExtra(ClipboardSyncService.EXTRA_STARTED_AS_FOREGROUND, true)
                    activity.startForegroundService(svcIntent)
                } else {
                    activity.startService(svcIntent)
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        @Suppress("DEPRECATION")
        fun pickLocalBackupFolder() {
            activity.runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    activity.startActivityForResult(intent, REQ_BACKUP_TREE_PICKER)
                } catch (_: Exception) {
                    Toast.makeText(activity, "Folder picker unavailable on this device", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun hasBackupStoragePermission(): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val imgOk = ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                val vidOk = ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
                return imgOk && vidOk
            }
            return ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

        @JavascriptInterface
        fun requestBackupStoragePermission() {
            activity.runOnUiThread {
                val perms = mutableListOf<String>()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    perms.add(Manifest.permission.READ_MEDIA_IMAGES)
                    perms.add(Manifest.permission.READ_MEDIA_VIDEO)
                    perms.add(Manifest.permission.READ_MEDIA_AUDIO)
                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    perms.add(Manifest.permission.ACCESS_MEDIA_LOCATION)
                }
                try {
                    ActivityCompat.requestPermissions(activity, perms.toTypedArray(), REQ_MEDIA_PERMS)
                } catch (_: Exception) {
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                    try {
                        val intent = Intent(
                            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:${activity.packageName}")
                        )
                        activity.startActivity(intent)
                    } catch (_: Exception) {
                        try {
                            activity.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        @JavascriptInterface
        fun startNativeBackupNow(serverUrl: String, fallbackUrl: String, authToken: String) {
            startNativeBackupNowV2("", serverUrl, fallbackUrl, authToken)
        }

        @JavascriptInterface
        fun startNativeBackupNowV2(profileKey: String, serverUrl: String, fallbackUrl: String, authToken: String) {
            NativeBackupService.syncAuthContext(activity, serverUrl, fallbackUrl, authToken, profileKey)
            val svcIntent = Intent(activity, NativeBackupService::class.java).apply {
                action = NativeBackupService.ACTION_START_NOW
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    svcIntent.putExtra(NativeBackupService.EXTRA_STARTED_AS_FOREGROUND, true)
                    activity.startForegroundService(svcIntent)
                } else {
                    activity.startService(svcIntent)
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun pauseNativeBackup() {
            val svcIntent = Intent(activity, NativeBackupService::class.java).apply {
                action = NativeBackupService.ACTION_PAUSE
            }
            try { activity.startService(svcIntent) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun resumeNativeBackup() {
            val svcIntent = Intent(activity, NativeBackupService::class.java).apply {
                action = NativeBackupService.ACTION_RESUME
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    svcIntent.putExtra(NativeBackupService.EXTRA_STARTED_AS_FOREGROUND, true)
                    activity.startForegroundService(svcIntent)
                } else {
                    activity.startService(svcIntent)
                }
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun stopNativeBackup() {
            val svcIntent = Intent(activity, NativeBackupService::class.java).apply {
                action = NativeBackupService.ACTION_STOP
            }
            try { activity.startService(svcIntent) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun retryFailedNativeBackup(serverUrl: String, fallbackUrl: String, authToken: String) {
            retryFailedNativeBackupV2("", serverUrl, fallbackUrl, authToken)
        }

        @JavascriptInterface
        fun retryFailedNativeBackupV2(profileKey: String, serverUrl: String, fallbackUrl: String, authToken: String) {
            NativeBackupService.syncAuthContext(activity, serverUrl, fallbackUrl, authToken, profileKey)
            val svcIntent = Intent(activity, NativeBackupService::class.java).apply {
                action = NativeBackupService.ACTION_RETRY_FAILED
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    svcIntent.putExtra(NativeBackupService.EXTRA_STARTED_AS_FOREGROUND, true)
                    activity.startForegroundService(svcIntent)
                } else {
                    activity.startService(svcIntent)
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun clearFailedNativeBackup() {
            NativeBackupService.clearFailedItems(activity)
            val svcIntent = Intent(activity, NativeBackupService::class.java).apply {
                action = NativeBackupService.ACTION_CLEAR_FAILED
            }
            try { activity.startService(svcIntent) } catch (_: Exception) {}
        }

        // ---- Local Mobile File Manager (Server | Phone) ----

        private fun collectLocalStorageRoots(): List<Pair<String, File>> {
            val out = mutableListOf<Pair<String, File>>()
            val seen = mutableSetOf<String>()
            try {
                val primary = Environment.getExternalStorageDirectory()
                if (primary != null) {
                    val canon = primary.canonicalFile
                    if (seen.add(canon.absolutePath)) {
                        out.add("Internal Storage" to canon)
                    }
                }
            } catch (_: Exception) {}
            try {
                val extDirs = activity.getExternalFilesDirs(null)
                var sdIndex = 1
                for (dir in extDirs) {
                    if (dir == null) continue
                    val raw = dir.absolutePath
                    val marker = raw.indexOf("/Android/data")
                    if (marker <= 0) continue
                    val rootDir = File(raw.substring(0, marker))
                    if (!rootDir.exists() || !rootDir.isDirectory) continue
                    val canon = try { rootDir.canonicalFile } catch (_: Exception) { continue }
                    if (seen.add(canon.absolutePath)) {
                        val label = if (sdIndex == 1) "SD Card" else "SD Card $sdIndex"
                        sdIndex++
                        out.add(label to canon)
                    }
                }
            } catch (_: Exception) {}
            return out
        }

        private fun resolveAllowedLocalPath(rawPath: String, requireExists: Boolean = true): Triple<File, File, String>? {
            val roots = collectLocalStorageRoots()
            if (roots.isEmpty()) return null
            val target = try {
                val f = if (rawPath.isBlank()) roots[0].second else File(rawPath)
                f.canonicalFile
            } catch (_: Exception) {
                return null
            }
            val matched = roots.firstOrNull { (_, r) ->
                target.absolutePath == r.absolutePath ||
                    target.absolutePath.startsWith(r.absolutePath.trimEnd('/') + "/")
            } ?: return null
            if (requireExists && !target.exists()) return null
            return Triple(target, matched.second, matched.first)
        }

        private fun sanitizeLocalItemName(rawName: String): String {
            val trimmed = rawName.trim()
            if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return ""
            if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains('\u0000')) return ""
            return trimmed
        }

        private fun resolveMimeTypeForFile(file: File): String {
            val ext = file.extension.lowercase(Locale.ROOT)
            if (ext.isNotEmpty()) {
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                if (!mime.isNullOrBlank()) return mime
            }
            return "*/*"
        }

        @JavascriptInterface
        fun hasLocalFileManagerPermission(): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return Environment.isExternalStorageManager()
            }
            val readOk = ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                val writeOk = ContextCompat.checkSelfPermission(
                    activity,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
                return readOk && writeOk
            }
            return readOk
        }

        @JavascriptInterface
        fun requestLocalFileManagerPermission() {
            activity.runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (!Environment.isExternalStorageManager()) {
                        try {
                            val intent = Intent(
                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:${activity.packageName}")
                            )
                            activity.startActivity(intent)
                        } catch (_: Exception) {
                            try {
                                activity.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                            } catch (_: Exception) {
                                Toast.makeText(activity, "Storage access settings unavailable", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                } else {
                    val perms = mutableListOf(Manifest.permission.READ_EXTERNAL_STORAGE)
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    }
                    try {
                        ActivityCompat.requestPermissions(activity, perms.toTypedArray(), REQ_MEDIA_PERMS)
                    } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun listLocalStorageRoots(): String {
            val arr = JSONArray()
            for ((label, root) in collectLocalStorageRoots()) {
                val obj = JSONObject()
                obj.put("name", label)
                obj.put("path", root.absolutePath)
                obj.put("is_primary", label == "Internal Storage")
                try {
                    val stat = StatFs(root.absolutePath)
                    obj.put("total_bytes", stat.totalBytes)
                    obj.put("free_bytes", stat.availableBytes)
                } catch (_: Exception) {
                    obj.put("total_bytes", 0L)
                    obj.put("free_bytes", 0L)
                }
                arr.put(obj)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun listLocalFiles(dirPath: String, showHidden: Boolean): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().apply {
                    put("ok", false)
                    put("needs_permission", true)
                    put("error", "Storage permission required")
                    put("items", JSONArray())
                }.toString()
            }
            val resolved = resolveAllowedLocalPath(dirPath, requireExists = true)
            if (resolved == null) {
                return JSONObject().apply {
                    put("ok", false)
                    put("error", "Folder not found or not accessible")
                    put("items", JSONArray())
                }.toString()
            }
            val (target, rootFile, rootName) = resolved
            if (!target.isDirectory) {
                return JSONObject().apply {
                    put("ok", false)
                    put("error", "Path is not a folder")
                    put("items", JSONArray())
                }.toString()
            }
            val names = try {
                target.list()
            } catch (_: Exception) {
                null
            } ?: return JSONObject().apply {
                put("ok", false)
                put("error", "Unable to read folder contents")
                put("items", JSONArray())
            }.toString()

            val baseDir = target.absolutePath.trimEnd('/')
            class LocalEntry(
                val name: String,
                val path: String,
                val nameLower: String,
                val isDir: Boolean,
                val size: Long,
                val mtime: Long
            )
            val entries = ArrayList<LocalEntry>(names.size)
            for (name in names) {
                if (!showHidden && name.startsWith(".")) continue
                val fullPath = "$baseDir/$name"
                var isDir = false
                var size = 0L
                var mtime = 0L
                try {
                    val st = Os.stat(fullPath)
                    isDir = OsConstants.S_ISDIR(st.st_mode)
                    size = if (isDir) 0L else st.st_size
                    mtime = st.st_mtime
                } catch (_: Exception) {
                    try {
                        val st = Os.lstat(fullPath)
                        isDir = OsConstants.S_ISDIR(st.st_mode)
                        size = if (isDir) 0L else st.st_size
                        mtime = st.st_mtime
                    } catch (_: Exception) {
                        val f = File(fullPath)
                        isDir = f.isDirectory
                        size = if (isDir) 0L else f.length()
                        mtime = f.lastModified() / 1000L
                    }
                }
                entries.add(LocalEntry(name, fullPath, name.lowercase(Locale.ROOT), isDir, size, mtime))
            }
            entries.sortWith(compareBy<LocalEntry>({ !it.isDir }, { it.nameLower }))
            val limit = 2000
            val truncated = entries.size > limit
            val itemsArr = JSONArray()
            val takeCount = minOf(entries.size, limit)
            for (i in 0 until takeCount) {
                val e = entries[i]
                val dot = if (e.isDir) -1 else e.name.lastIndexOf('.')
                val ext = if (!e.isDir && dot > 0 && dot < e.name.length - 1) {
                    e.name.substring(dot).lowercase(Locale.ROOT)
                } else ""
                itemsArr.put(JSONObject().apply {
                    put("name", e.name)
                    put("path", e.path)
                    put("is_dir", e.isDir)
                    put("size", e.size)
                    put("mtime", e.mtime)
                    put("extension", ext)
                    put("is_local", true)
                })
            }
            val parentPath = if (target.absolutePath == rootFile.absolutePath) {
                ""
            } else {
                target.parentFile?.absolutePath ?: ""
            }
            return JSONObject().apply {
                put("ok", true)
                put("path", target.absolutePath)
                put("parent_path", parentPath)
                put("root_path", rootFile.absolutePath)
                put("root_name", rootName)
                put("truncated", truncated)
                put("items", itemsArr)
            }.toString()
        }

        private fun resolveMediaStoreContentUri(file: File, mime: String): Uri? {
            return try {
                val collection = when {
                    mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    mime.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    else -> MediaStore.Files.getContentUri("external")
                }
                val projection = arrayOf(MediaStore.MediaColumns._ID)
                val selection = "${MediaStore.MediaColumns.DATA}=?"
                val args = arrayOf(file.absolutePath)
                activity.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                        if (idCol >= 0) {
                            val id = cursor.getLong(idCol)
                            if (id > 0L) return ContentUris.withAppendedId(collection, id)
                        }
                    }
                }
                null
            } catch (_: Throwable) {
                null
            }
        }

        @JavascriptInterface
        fun openLocalFile(filePath: String): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val resolved = resolveAllowedLocalPath(filePath, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "File not found").toString()
            val file = resolved.first
            if (!file.isFile) {
                return JSONObject().put("ok", false).put("error", "Not a file").toString()
            }
            return try {
                val isApk = file.name.lowercase(Locale.ROOT).endsWith(".apk")
                val mime = if (isApk) "application/vnd.android.package-archive" else resolveMimeTypeForFile(file)
                if (isApk) {
                    Thread {
                        launchApkInstaller(file)
                    }.start()
                    return JSONObject().put("ok", true).toString()
                }
                val mediaUri = resolveMediaStoreContentUri(file, mime)
                val targetUri = mediaUri ?: FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.myserverfileprovider",
                    file
                )
                val grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                activity.runOnUiThread {
                    try {
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(targetUri, mime)
                            clipData = ClipData.newRawUri(file.name, targetUri)
                            addFlags(grantFlags)
                        }
                        val chooser = Intent.createChooser(viewIntent, "Open with").apply {
                            clipData = ClipData.newRawUri(file.name, targetUri)
                            addFlags(grantFlags)
                        }
                        activity.startActivity(chooser)
                    } catch (_: Throwable) {
                        try {
                            val fallback = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(targetUri, "*/*")
                                clipData = ClipData.newRawUri(file.name, targetUri)
                                addFlags(grantFlags)
                            }
                            val fallbackChooser = Intent.createChooser(fallback, "Open with").apply {
                                clipData = ClipData.newRawUri(file.name, targetUri)
                                addFlags(grantFlags)
                            }
                            activity.startActivity(fallbackChooser)
                        } catch (_: Throwable) {
                            Toast.makeText(activity, "No app available to open this file", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                JSONObject().put("ok", true).toString()
            } catch (ex: Throwable) {
                JSONObject().put("ok", false).put("error", ex.message ?: "Unable to open file").toString()
            }
        }

        @JavascriptInterface
        fun shareLocalFile(filePath: String): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val resolved = resolveAllowedLocalPath(filePath, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "File not found").toString()
            val file = resolved.first
            if (!file.isFile) {
                return JSONObject().put("ok", false).put("error", "Only files can be shared").toString()
            }
            return try {
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.myserverfileprovider", file)
                SelfShareUriGuard.authorize(uri)
                val mime = resolveMimeTypeForFile(file)
                activity.runOnUiThread {
                    try {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = mime
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = ClipData.newRawUri(file.name, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        val chooser = Intent.createChooser(sendIntent, file.name).apply {
                            clipData = ClipData.newRawUri(file.name, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        activity.startActivity(chooser)
                    } catch (_: Throwable) {
                        Toast.makeText(activity, "Unable to share file", Toast.LENGTH_SHORT).show()
                    }
                }
                JSONObject().put("ok", true).toString()
            } catch (ex: Throwable) {
                JSONObject().put("ok", false).put("error", ex.message ?: "Unable to share file").toString()
            }
        }

        @JavascriptInterface
        fun saveLocalBase64File(dirPath: String, fileName: String, base64Data: String): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val cleanName = sanitizeLocalItemName(fileName)
            if (cleanName.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "Invalid file name").toString()
            }
            val trimmedDir = dirPath.trim().ifEmpty { "/storage/emulated/0/Documents/MyServer Scans" }
            val resolvedDir = resolveAllowedLocalPath(trimmedDir, requireExists = false)
                ?: return JSONObject().put("ok", false).put("error", "Folder path not allowed").toString()
            val targetDir = resolvedDir.first
            if (!targetDir.exists()) {
                if (!targetDir.mkdirs() && !targetDir.isDirectory) {
                    return JSONObject().put("ok", false).put("error", "Failed to create destination folder").toString()
                }
            }
            if (!targetDir.isDirectory) {
                return JSONObject().put("ok", false).put("error", "Destination is not a folder").toString()
            }
            val dotIdx = cleanName.lastIndexOf('.')
            val stem = if (dotIdx > 0) cleanName.substring(0, dotIdx) else cleanName
            val ext = if (dotIdx > 0) cleanName.substring(dotIdx) else ""
            var finalName = cleanName
            var dest = File(targetDir, finalName)
            var counter = 2
            while (dest.exists() && counter < 999) {
                finalName = "${stem}_${counter}${ext}"
                dest = File(targetDir, finalName)
                counter++
            }
            val payload = try {
                android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
            } catch (_: Throwable) {
                return JSONObject().put("ok", false).put("error", "Invalid file data").toString()
            }
            val tmpFile = File(targetDir, ".__ms_scan_${System.currentTimeMillis()}_${counter}.tmp")
            return try {
                tmpFile.outputStream().use { out ->
                    out.write(payload)
                    out.flush()
                }
                if (!tmpFile.renameTo(dest)) {
                    tmpFile.copyTo(dest, overwrite = false)
                    tmpFile.delete()
                }
                try {
                    android.media.MediaScannerConnection.scanFile(
                        activity,
                        arrayOf(dest.absolutePath),
                        null,
                        null
                    )
                } catch (_: Throwable) {}
                JSONObject()
                    .put("ok", true)
                    .put("path", dest.absolutePath)
                    .put("name", finalName)
                    .put("size", payload.size.toLong())
                    .toString()
            } catch (ex: Throwable) {
                try { tmpFile.delete() } catch (_: Throwable) {}
                JSONObject().put("ok", false).put("error", ex.message ?: "Failed to save file").toString()
            }
        }

        @JavascriptInterface
        fun createLocalFolder(parentPath: String, folderName: String): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val cleanName = sanitizeLocalItemName(folderName)
            if (cleanName.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "Invalid folder name").toString()
            }
            val resolved = resolveAllowedLocalPath(parentPath, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Parent folder not found").toString()
            val parent = resolved.first
            if (!parent.isDirectory) {
                return JSONObject().put("ok", false).put("error", "Parent is not a folder").toString()
            }
            val newDir = File(parent, cleanName)
            if (newDir.exists()) {
                return JSONObject().put("ok", false).put("error", "Folder already exists").toString()
            }
            return if (newDir.mkdir()) {
                JSONObject().put("ok", true).put("path", newDir.absolutePath).toString()
            } else {
                JSONObject().put("ok", false).put("error", "Failed to create folder").toString()
            }
        }

        @JavascriptInterface
        fun renameLocalItem(filePath: String, newName: String): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val cleanName = sanitizeLocalItemName(newName)
            if (cleanName.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "Invalid name").toString()
            }
            val resolved = resolveAllowedLocalPath(filePath, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Item not found").toString()
            val (item, rootFile, _) = resolved
            if (item.absolutePath == rootFile.absolutePath) {
                return JSONObject().put("ok", false).put("error", "Cannot rename storage root").toString()
            }
            val parent = item.parentFile
                ?: return JSONObject().put("ok", false).put("error", "Parent folder missing").toString()
            val dest = File(parent, cleanName)
            if (dest.exists()) {
                return JSONObject().put("ok", false).put("error", "An item with that name already exists").toString()
            }
            return if (item.renameTo(dest)) {
                JSONObject().put("ok", true).put("path", dest.absolutePath).toString()
            } else {
                JSONObject().put("ok", false).put("error", "Failed to rename item").toString()
            }
        }

        @JavascriptInterface
        fun deleteLocalItem(filePath: String): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val resolved = resolveAllowedLocalPath(filePath, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Item not found").toString()
            val (item, rootFile, _) = resolved
            if (item.absolutePath == rootFile.absolutePath) {
                return JSONObject().put("ok", false).put("error", "Cannot delete storage root").toString()
            }
            val ok = try {
                if (item.isDirectory) item.deleteRecursively() else item.delete()
            } catch (_: Exception) {
                false
            }
            return if (ok) {
                JSONObject().put("ok", true).toString()
            } else {
                JSONObject().put("ok", false).put("error", "Failed to delete item").toString()
            }
        }

        @JavascriptInterface
        fun finishAppFromBack() {
            activity.runOnUiThread {
                try {
                    activity.finish()
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun listLocalFilesAsync(reqId: String, dirPath: String, showHidden: Boolean) {
            sharedLocalFsExecutor.execute {
                val payload = try {
                    listLocalFiles(dirPath, showHidden)
                } catch (ex: Throwable) {
                    JSONObject().apply {
                        put("ok", false)
                        put("error", ex.message ?: "Unable to read folder contents")
                        put("items", JSONArray())
                    }.toString()
                }
                activity.runOnUiThread {
                    try {
                        val js = "window.__onLocalDirResult && window.__onLocalDirResult(${JSONObject.quote(reqId)}, ${JSONObject.quote(payload)});"
                        activity.activeWebView?.evaluateJavascript(js, null)
                    } catch (_: Throwable) {}
                }
            }
        }

        private fun parseLeadingInt(raw: String?): Int {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty()) return 0
            val head = s.substringBefore('/').trim()
            val m = Regex("(\\d+)").find(head) ?: return 0
            val n = m.groupValues[1].toIntOrNull() ?: 0
            return if (n in 1..9999) n else 0
        }

        private fun parseTagYear(raw: String?): Int {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty()) return 0
            val m = Regex("((?:1[0-9]|20|21)\\d{2})").find(s) ?: return 0
            return m.groupValues[1].toIntOrNull() ?: 0
        }

        @JavascriptInterface
        fun getLocalAudioMetaAsync(reqId: String, pathsJson: String) {
            sharedLocalFsExecutor.execute {
                val itemsObj = JSONObject()
                try {
                    if (hasLocalFileManagerPermission()) {
                        val arr = JSONArray(pathsJson)
                        val count = minOf(arr.length(), 200)
                        for (i in 0 until count) {
                            val rawPath = arr.optString(i, "").trim()
                            if (rawPath.isEmpty()) continue
                            val resolved = resolveAllowedLocalPath(rawPath, requireExists = true) ?: continue
                            val file = resolved.first
                            if (!file.isFile) continue
                            val mmr = MediaMetadataRetriever()
                            try {
                                mmr.setDataSource(file.absolutePath)
                                val title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim().orEmpty()
                                val artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim().orEmpty()
                                val album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim().orEmpty()
                                val albumArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)?.trim().orEmpty()
                                val trackNo = parseLeadingInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER))
                                val discNo = parseLeadingInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER))
                                val year = parseTagYear(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR))
                                    .let { y -> if (y > 0) y else parseTagYear(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)) }
                                val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                                val durSec = if (durMs > 0L) Math.round(durMs / 100.0) / 10.0 else 0.0
                                itemsObj.put(rawPath, JSONObject().apply {
                                    put("title", title.take(240))
                                    put("artist", artist.take(240))
                                    put("album", album.take(240))
                                    put("album_artist", albumArtist.take(240))
                                    put("track_no", trackNo)
                                    put("disc_no", discNo)
                                    put("year", year)
                                    put("duration", durSec)
                                })
                            } catch (_: Throwable) {
                            } finally {
                                try { mmr.release() } catch (_: Throwable) {}
                            }
                        }
                    }
                } catch (_: Throwable) {}
                val payload = JSONObject().apply { put("items", itemsObj) }.toString()
                activity.runOnUiThread {
                    try {
                        val js = "window.__onLocalAudioMetaResult && window.__onLocalAudioMetaResult(${JSONObject.quote(reqId)}, ${JSONObject.quote(payload)});"
                        activity.activeWebView?.evaluateJavascript(js, null)
                    } catch (_: Throwable) {}
                }
            }
        }

        private fun computeFastLocalThumbnailBase64(filePath: String, maxSize: Int): String {
            if (!hasLocalFileManagerPermission()) return ""
            val resolved = resolveAllowedLocalPath(filePath, requireExists = true) ?: return ""
            val file = resolved.first
            if (!file.isFile) return ""
            val cap = maxSize.coerceIn(64, 144)
            val cacheKey = "${file.absolutePath}|${file.lastModified()}|$cap"
            sharedLocalThumbCache.get(cacheKey)?.let { return it }
            val mime = resolveMimeTypeForFile(file)
            if (mime.startsWith("video/") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val fastBmp: Bitmap? = try {
                    ThumbnailUtils.createVideoThumbnail(file, Size(cap, cap), null)
                } catch (_: Throwable) {
                    null
                }
                if (fastBmp != null) {
                    return try {
                        val baos = ByteArrayOutputStream()
                        fastBmp.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                        val dataUri = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                        fastBmp.recycle()
                        sharedLocalThumbCache.put(cacheKey, dataUri)
                        dataUri
                    } catch (_: Throwable) {
                        try { fastBmp.recycle() } catch (_: Throwable) {}
                        ""
                    }
                }
            }
            return getLocalThumbnailBase64(filePath, cap)
        }

        @JavascriptInterface
        fun getLocalThumbnailAsync(reqId: String, filePath: String, maxSize: Int) {
            val cap = maxSize.coerceIn(64, 144)
            sharedLocalThumbExecutor.execute {
                val dataUri = try {
                    computeFastLocalThumbnailBase64(filePath, cap)
                } catch (_: Throwable) {
                    ""
                }
                activity.runOnUiThread {
                    try {
                        val js = "window.__onLocalThumbResult && window.__onLocalThumbResult(${JSONObject.quote(reqId)}, ${JSONObject.quote(dataUri)});"
                        activity.activeWebView?.evaluateJavascript(js, null)
                    } catch (_: Throwable) {}
                }
            }
        }

        private fun uniqueLocalDest(parent: File, baseName: String): File {
            val direct = File(parent, baseName)
            if (!direct.exists()) return direct
            val dot = baseName.lastIndexOf('.')
            val stem = if (dot > 0) baseName.substring(0, dot) else baseName
            val ext = if (dot > 0) baseName.substring(dot) else ""
            for (i in 1..999) {
                val cand = File(parent, "$stem ($i)$ext")
                if (!cand.exists()) return cand
            }
            return File(parent, "${stem}_${System.currentTimeMillis()}$ext")
        }

        private fun calcLocalBytes(file: File): Long {
            return try {
                if (!file.exists()) {
                    0L
                } else if (file.isDirectory) {
                    var total = 0L
                    val children = file.listFiles() ?: return 0L
                    for (child in children) {
                        total += calcLocalBytes(child)
                    }
                    total
                } else {
                    file.length().coerceAtLeast(0L)
                }
            } catch (_: Throwable) {
                0L
            }
        }

        private fun formatCompactTransferBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L).toDouble()
            if (safe < 1024.0) return "${safe.toLong()} B"
            val kb = safe / 1024.0
            if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
            val gb = mb / 1024.0
            return String.format(java.util.Locale.US, "%.2f GB", gb)
        }

        private fun copyFileOrDirRecursive(
            src: File,
            dest: File,
            onBytesCopied: ((Long) -> Unit)? = null,
            shouldCancel: (() -> Boolean)? = null
        ) {
            if (shouldCancel?.invoke() == true) throw InterruptedException("Cancelled")
            if (src.isDirectory) {
                if (!dest.exists()) dest.mkdirs()
                val children = src.listFiles() ?: return
                for (child in children) {
                    if (shouldCancel?.invoke() == true) throw InterruptedException("Cancelled")
                    copyFileOrDirRecursive(child, File(dest, child.name), onBytesCopied, shouldCancel)
                }
            } else {
                dest.parentFile?.mkdirs()
                var completed = false
                try {
                    FileInputStream(src).use { inp ->
                        FileOutputStream(dest).use { out ->
                            val buf = ByteArray(262144)
                            while (true) {
                                if (shouldCancel?.invoke() == true) throw InterruptedException("Cancelled")
                                val r = inp.read(buf)
                                if (r <= 0) break
                                out.write(buf, 0, r)
                                onBytesCopied?.invoke(r.toLong())
                            }
                        }
                    }
                    completed = true
                } finally {
                    if (!completed) {
                        try { if (dest.exists()) dest.delete() } catch (_: Throwable) {}
                    }
                }
            }
        }

        private fun addFileToZip(zos: ZipOutputStream, file: File, entryName: String) {
            if (file.isDirectory) {
                val dirEntryName = if (entryName.endsWith("/")) entryName else "$entryName/"
                zos.putNextEntry(ZipEntry(dirEntryName))
                zos.closeEntry()
                val children = file.listFiles() ?: return
                for (child in children) {
                    addFileToZip(zos, child, "$dirEntryName${child.name}")
                }
            } else {
                zos.putNextEntry(ZipEntry(entryName))
                BufferedInputStream(FileInputStream(file), 65536).use { bis ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = bis.read(buf)
                        if (n <= 0) break
                        zos.write(buf, 0, n)
                    }
                }
                zos.closeEntry()
            }
        }

        @JavascriptInterface
        fun copyLocalItems(pathsJson: String, destDir: String, move: Boolean): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val destResolved = resolveAllowedLocalPath(destDir, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Destination folder not found").toString()
            val targetDir = destResolved.first
            if (!targetDir.isDirectory) {
                return JSONObject().put("ok", false).put("error", "Destination is not a folder").toString()
            }
            return try {
                val arr = JSONArray(pathsJson)
                var done = 0
                var failed = 0
                for (i in 0 until arr.length()) {
                    val rawSrc = arr.optString(i, "")
                    val srcRes = resolveAllowedLocalPath(rawSrc, requireExists = true)
                    if (srcRes == null) {
                        failed++
                        continue
                    }
                    val (src, rootFile, _) = srcRes
                    if (move && src.absolutePath == rootFile.absolutePath) {
                        failed++
                        continue
                    }
                    if (src.isDirectory && (targetDir.absolutePath == src.absolutePath || targetDir.absolutePath.startsWith(src.absolutePath.trimEnd('/') + "/"))) {
                        failed++
                        continue
                    }
                    val dest = uniqueLocalDest(targetDir, src.name)
                    try {
                        if (move) {
                            if (!src.renameTo(dest)) {
                                copyFileOrDirRecursive(src, dest)
                                if (src.isDirectory) src.deleteRecursively() else src.delete()
                            }
                        } else {
                            copyFileOrDirRecursive(src, dest)
                        }
                        done++
                    } catch (_: Exception) {
                        failed++
                    }
                }
                JSONObject().put("ok", done > 0).put("done", done).put("failed", failed).toString()
            } catch (ex: Exception) {
                JSONObject().put("ok", false).put("error", ex.message ?: "Operation failed").toString()
            }
        }

        private fun postClipboardProgress(pct: Int, label: String, done: Boolean, ok: Boolean, cancelled: Boolean = false) {
            val safePct = pct.coerceIn(0, 100)
            activity.runOnUiThread {
                try {
                    val js = "window.__onExplorerClipboardProgress && window.__onExplorerClipboardProgress($safePct, ${JSONObject.quote(label)}, $done, $ok, $cancelled);"
                    activity.activeWebView?.evaluateJavascript(js, null)
                } catch (_: Throwable) {}
            }
        }

        @JavascriptInterface
        fun cancelClipboardTransfer(): String {
            val snapshot = synchronized(activeTransferSessions) { activeTransferSessions.toList() }
            for (session in snapshot) {
                session.cancelled.set(true)
                val conn = session.activeConn.get()
                if (conn != null) {
                    Thread {
                        try { conn.disconnect() } catch (_: Throwable) {}
                    }.start()
                }
            }
            return JSONObject().put("ok", true).put("cancelling", true).toString()
        }

        @JavascriptInterface
        fun copyLocalItemsAsync(pathsJson: String, destDir: String, move: Boolean): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val destResolved = resolveAllowedLocalPath(destDir, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Destination folder not found").toString()
            val targetDir = destResolved.first
            if (!targetDir.isDirectory) {
                return JSONObject().put("ok", false).put("error", "Destination is not a folder").toString()
            }
            val session = TransferSession()
            activeTransferSessions.add(session)
            sharedLocalFsExecutor.execute {
                var done = 0
                var failed = 0
                var cancelled = false
                val verb = if (move) "Moving" else "Copying"
                try {
                    val arr = JSONArray(pathsJson)
                    val entries = ArrayList<Triple<File, File, Long>>()
                    var totalBytes = 0L
                    for (i in 0 until arr.length()) {
                        val rawSrc = arr.optString(i, "")
                        val srcRes = resolveAllowedLocalPath(rawSrc, requireExists = true)
                        if (srcRes == null) { failed++; continue }
                        val (src, rootFile, _) = srcRes
                        if (move && src.absolutePath == rootFile.absolutePath) { failed++; continue }
                        if (src.isDirectory && (targetDir.absolutePath == src.absolutePath || targetDir.absolutePath.startsWith(src.absolutePath.trimEnd('/') + "/"))) {
                            failed++; continue
                        }
                        val itemBytes = calcLocalBytes(src)
                        totalBytes += itemBytes
                        entries.add(Triple(src, rootFile, itemBytes))
                    }
                    val denom = maxOf(1L, totalBytes)
                    var copiedBytes = 0L
                    var lastEmitMs = 0L
                    var lastPct = -1
                    val emitProgress = { force: Boolean ->
                        val now = System.currentTimeMillis()
                        val pct = if (totalBytes > 0L) {
                            ((copiedBytes.toDouble() / denom.toDouble()) * 100.0).toInt().coerceIn(0, 99)
                        } else {
                            ((done.toDouble() / maxOf(1, entries.size).toDouble()) * 100.0).toInt().coerceIn(0, 99)
                        }
                        if (force || now - lastEmitMs >= 120L || pct > lastPct) {
                            lastEmitMs = now
                            lastPct = pct
                            val label = if (totalBytes > 0L) {
                                "$verb ${formatCompactTransferBytes(minOf(copiedBytes, totalBytes))} / ${formatCompactTransferBytes(totalBytes)}"
                            } else {
                                "$verb $done/${entries.size} (Phone)"
                            }
                            postClipboardProgress(pct, label, false, true)
                        }
                    }
                    postClipboardProgress(0, "$verb 0% (Phone)...", false, true)
                    for ((src, _, itemBytes) in entries) {
                        if (session.cancelled.get()) {
                            cancelled = true
                            break
                        }
                        val dest = uniqueLocalDest(targetDir, src.name)
                        try {
                            if (move) {
                                if (src.renameTo(dest)) {
                                    copiedBytes += itemBytes
                                } else {
                                    copyFileOrDirRecursive(src, dest, { delta ->
                                        copiedBytes += delta
                                        emitProgress(false)
                                    }, { session.cancelled.get() })
                                    if (session.cancelled.get()) {
                                        try { if (dest.isDirectory) dest.deleteRecursively() else dest.delete() } catch (_: Throwable) {}
                                        cancelled = true
                                        break
                                    }
                                    if (src.isDirectory) src.deleteRecursively() else src.delete()
                                }
                            } else {
                                copyFileOrDirRecursive(src, dest, { delta ->
                                    copiedBytes += delta
                                    emitProgress(false)
                                }, { session.cancelled.get() })
                            }
                            done++
                        } catch (_: InterruptedException) {
                            try { if (dest.isDirectory) dest.deleteRecursively() else dest.delete() } catch (_: Throwable) {}
                            cancelled = true
                            break
                        } catch (_: Throwable) {
                            if (session.cancelled.get()) {
                                try { if (dest.isDirectory) dest.deleteRecursively() else dest.delete() } catch (_: Throwable) {}
                                cancelled = true
                                break
                            }
                            failed++
                        }
                        emitProgress(true)
                    }
                } catch (_: Throwable) {
                    if (session.cancelled.get()) cancelled = true else failed++
                } finally {
                    activeTransferSessions.remove(session)
                }
                val ok = !cancelled && done > 0 && failed == 0
                val label = when {
                    cancelled -> "Cancelled"
                    ok -> "${if (move) "Moved" else "Copied"} $done item(s)"
                    else -> "Finished: $done ok, $failed failed"
                }
                postClipboardProgress(if (ok) 100 else 0, label, true, ok, cancelled)
                activity.runOnUiThread {
                    try { Toast.makeText(activity, label, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
                }
            }
            return JSONObject().put("ok", true).put("started", true).toString()
        }

        @JavascriptInterface
        fun duplicateLocalItem(filePath: String): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val resolved = resolveAllowedLocalPath(filePath, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Item not found").toString()
            val (src, rootFile, _) = resolved
            if (src.absolutePath == rootFile.absolutePath) {
                return JSONObject().put("ok", false).put("error", "Cannot duplicate storage root").toString()
            }
            val parent = src.parentFile
                ?: return JSONObject().put("ok", false).put("error", "Parent folder missing").toString()
            return try {
                val baseName = if (src.isDirectory) "${src.name} (copy)" else {
                    val dot = src.name.lastIndexOf('.')
                    if (dot > 0) "${src.name.substring(0, dot)} (copy)${src.name.substring(dot)}" else "${src.name} (copy)"
                }
                val dest = uniqueLocalDest(parent, baseName)
                copyFileOrDirRecursive(src, dest)
                JSONObject().put("ok", true).put("path", dest.absolutePath).put("name", dest.name).toString()
            } catch (ex: Exception) {
                JSONObject().put("ok", false).put("error", ex.message ?: "Duplicate failed").toString()
            }
        }

        @JavascriptInterface
        fun compressLocalItems(pathsJson: String, zipName: String, destDir: String): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val destResolved = resolveAllowedLocalPath(destDir, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Destination folder not found").toString()
            val targetDir = destResolved.first
            if (!targetDir.isDirectory) {
                return JSONObject().put("ok", false).put("error", "Destination is not a folder").toString()
            }
            val rawZip = sanitizeLocalItemName(zipName).ifEmpty { "archive.zip" }
            val finalZipName = if (rawZip.lowercase(Locale.ROOT).endsWith(".zip")) rawZip else "$rawZip.zip"
            val outZip = uniqueLocalDest(targetDir, finalZipName)
            return try {
                val arr = JSONArray(pathsJson)
                var count = 0
                ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
                    for (i in 0 until arr.length()) {
                        val srcRes = resolveAllowedLocalPath(arr.optString(i, ""), requireExists = true) ?: continue
                        addFileToZip(zos, srcRes.first, srcRes.first.name)
                        count++
                    }
                }
                if (count == 0) {
                    outZip.delete()
                    return JSONObject().put("ok", false).put("error", "No valid items to compress").toString()
                }
                JSONObject().put("ok", true).put("path", outZip.absolutePath).put("name", outZip.name).toString()
            } catch (ex: Exception) {
                try { outZip.delete() } catch (_: Exception) {}
                JSONObject().put("ok", false).put("error", ex.message ?: "Compression failed").toString()
            }
        }

        @JavascriptInterface
        fun extractLocalZip(zipPath: String, destDir: String): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val zipRes = resolveAllowedLocalPath(zipPath, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Archive not found").toString()
            val zipFile = zipRes.first
            if (!zipFile.isFile) {
                return JSONObject().put("ok", false).put("error", "Not a zip file").toString()
            }
            val destBase = if (destDir.isNotBlank()) resolveAllowedLocalPath(destDir, requireExists = true)?.first else zipFile.parentFile
            if (destBase == null || !destBase.isDirectory) {
                return JSONObject().put("ok", false).put("error", "Destination folder not found").toString()
            }
            val folderStem = zipFile.nameWithoutExtension.ifBlank { "extracted" }
            val outRoot = uniqueLocalDest(destBase, folderStem)
            return try {
                outRoot.mkdirs()
                val rootCanon = outRoot.canonicalPath
                var extracted = 0
                ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                    val buf = ByteArray(65536)
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val norm = entry.name.replace('\\', '/').trimStart('/')
                        val parts = norm.split('/').filter { it.isNotEmpty() && it != "." }
                        if (parts.isNotEmpty() && parts.none { it == ".." } && !norm.contains('\u0000')) {
                            val outFile = File(outRoot, parts.joinToString("/"))
                            val outCanon = outFile.canonicalPath
                            if (outCanon == rootCanon || outCanon.startsWith(rootCanon + File.separator)) {
                                if (entry.isDirectory) {
                                    outFile.mkdirs()
                                } else {
                                    outFile.parentFile?.mkdirs()
                                    FileOutputStream(outFile).use { fos ->
                                        while (true) {
                                            val n = zis.read(buf)
                                            if (n <= 0) break
                                            fos.write(buf, 0, n)
                                        }
                                    }
                                    extracted++
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                JSONObject().put("ok", true).put("extracted", extracted).put("path", outRoot.absolutePath).put("name", outRoot.name).toString()
            } catch (ex: Exception) {
                JSONObject().put("ok", false).put("error", ex.message ?: "Extraction failed").toString()
            }
        }

        @JavascriptInterface
        fun getLocalItemDetails(filePath: String): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val resolved = resolveAllowedLocalPath(filePath, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Item not found").toString()
            val file = resolved.first
            val obj = JSONObject().apply {
                put("ok", true)
                put("name", file.name)
                put("path", file.absolutePath)
                put("is_dir", file.isDirectory)
                put("size", if (file.isDirectory) 0L else file.length())
                put("mtime", file.lastModified() / 1000L)
                put("mime", if (file.isDirectory) "inode/directory" else resolveMimeTypeForFile(file))
                put("can_write", file.canWrite())
            }
            if (file.isDirectory) {
                val children = try { file.listFiles() } catch (_: Exception) { null }
                obj.put("child_count", children?.size ?: 0)
            } else {
                val mime = resolveMimeTypeForFile(file)
                if (mime.startsWith("image/")) {
                    try {
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(file.absolutePath, opts)
                        if (opts.outWidth > 0 && opts.outHeight > 0) {
                            obj.put("width", opts.outWidth)
                            obj.put("height", opts.outHeight)
                        }
                    } catch (_: Exception) {}
                } else if (mime.startsWith("video/")) {
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(file.absolutePath)
                        val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                        val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                        val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                        if (w > 0 && h > 0) { obj.put("width", w); obj.put("height", h) }
                        if (dur > 0L) obj.put("duration_sec", dur / 1000L)
                    } catch (_: Exception) {
                    } finally {
                        try { mmr.release() } catch (_: Exception) {}
                    }
                }
            }
            return obj.toString()
        }

        @JavascriptInterface
        fun getLocalThumbnailBase64(filePath: String, maxSize: Int): String {
            if (!hasLocalFileManagerPermission()) return ""
            val resolved = resolveAllowedLocalPath(filePath, requireExists = true) ?: return ""
            val file = resolved.first
            if (!file.isFile) return ""
            val cap = maxSize.coerceIn(64, 144)
            val cacheKey = "${file.absolutePath}|${file.lastModified()}|$cap"
            sharedLocalThumbCache.get(cacheKey)?.let { return it }
            val mime = resolveMimeTypeForFile(file)
            val isApk = file.name.lowercase(Locale.ROOT).endsWith(".apk") ||
                mime == "application/vnd.android.package-archive"
            val bmp: Bitmap? = try {
                if (mime.startsWith("image/")) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > cap * 2 && bounds.outHeight / sample > cap * 2) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    BitmapFactory.decodeFile(file.absolutePath, opts)
                } else if (mime.startsWith("video/")) {
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(file.absolutePath)
                        mmr.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?: mmr.frameAtTime
                    } finally {
                        try { mmr.release() } catch (_: Throwable) {}
                    }
                } else if (mime.startsWith("audio/")) {
                    loadLocalAudioArtBitmap(activity.applicationContext, file.absolutePath, cap)
                } else if (isApk) {
                    loadLocalApkIconBitmap(activity.applicationContext, file.absolutePath, cap)
                } else null
            } catch (_: Throwable) {
                null
            }
            if (bmp == null) return ""
            return try {
                val scale = minOf(1f, cap.toFloat() / maxOf(bmp.width, bmp.height).toFloat())
                val outBmp = if (scale < 0.98f) {
                    Bitmap.createScaledBitmap(bmp, maxOf(1, (bmp.width * scale).toInt()), maxOf(1, (bmp.height * scale).toInt()), true)
                } else bmp
                val baos = ByteArrayOutputStream()
                val dataUri = if (isApk) {
                    outBmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                    "data:image/png;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                } else {
                    outBmp.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                    "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                }
                if (outBmp !== bmp) outBmp.recycle()
                bmp.recycle()
                sharedLocalThumbCache.put(cacheKey, dataUri)
                dataUri
            } catch (_: Throwable) {
                try { bmp.recycle() } catch (_: Throwable) {}
                ""
            }
        }

        private fun httpServerMkdir(baseUrl: String, token: String, relPath: String): Boolean {
            var conn: HttpURLConnection? = null
            return try {
                val payload = JSONObject().put("path", relPath).toString().toByteArray(Charsets.UTF_8)
                conn = (URL("$baseUrl/api/v1/storage/mkdir").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 15000
                    readTimeout = 20000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setFixedLengthStreamingMode(payload.size)
                    outputStream.use { it.write(payload) }
                }
                conn.responseCode in 200..299 || conn.responseCode == 409
            } catch (_: Exception) {
                false
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }

        private fun httpStreamUploadSingle(
            baseUrl: String,
            token: String,
            endpointPath: String,
            file: File,
            session: TransferSession? = null,
            destPath: String = "",
            onBytesSent: ((Long) -> Unit)? = null
        ): Pair<Boolean, String> {
            var conn: HttpURLConnection? = null
            return try {
                val boundary = "----MyServerNativeUp${System.currentTimeMillis()}"
                val url = URL("$baseUrl$endpointPath")
                val activeConn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    useCaches = false
                    connectTimeout = 20000
                    readTimeout = 300000
                    setChunkedStreamingMode(65536)
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                }
                conn = activeConn
                session?.activeConn?.set(activeConn)
                val safeName = file.name.replace("\"", "_")
                val mime = resolveMimeTypeForFile(file).let { if (it == "*/*") "application/octet-stream" else it }
                val head = buildString {
                    if (destPath.isNotEmpty()) {
                        append("--$boundary\r\n")
                        append("Content-Disposition: form-data; name=\"path\"\r\n\r\n")
                        append(destPath)
                        append("\r\n")
                    }
                    append("--$boundary\r\n")
                    append("Content-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\n")
                    append("Content-Type: $mime\r\n\r\n")
                }.toByteArray(Charsets.UTF_8)
                val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
                activeConn.outputStream.use { os ->
                    os.write(head)
                    FileInputStream(file).use { fis ->
                        val buf = ByteArray(65536)
                        while (true) {
                            if (session?.cancelled?.get() == true) {
                                try { activeConn.disconnect() } catch (_: Exception) {}
                                return false to "Cancelled"
                            }
                            val r = fis.read(buf)
                            if (r <= 0) break
                            os.write(buf, 0, r)
                            onBytesSent?.invoke(r.toLong())
                        }
                    }
                    os.write(tail)
                    os.flush()
                }
                val code = activeConn.responseCode
                val body = try {
                    val s = if (code in 200..299) activeConn.inputStream else activeConn.errorStream
                    s?.bufferedReader()?.use { it.readText() } ?: "{}"
                } catch (_: Exception) { "{}" }
                (code in 200..299) to body
            } catch (ex: Exception) {
                false to (if (session?.cancelled?.get() == true) "Cancelled" else (ex.message ?: "Upload failed"))
            } finally {
                session?.activeConn?.compareAndSet(conn, null)
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }

        private fun uploadDirRecursiveToServer(
            baseUrl: String,
            token: String,
            dir: File,
            serverDest: String,
            session: TransferSession,
            onBytesSent: ((Long) -> Unit)? = null
        ): Pair<Int, Int> {
            val cleanDest = serverDest.trim().replace('\\', '/').trim('/')
            val targetRel = if (cleanDest.isEmpty()) dir.name else "$cleanDest/${dir.name}"
            if (!httpServerMkdir(baseUrl, token, targetRel)) {
                return 0 to 1
            }
            var okCount = 0
            var errCount = 0
            val children = dir.listFiles() ?: return 0 to 1
            for (child in children) {
                if (session.cancelled.get()) {
                    return okCount to errCount
                }
                if (child.isDirectory) {
                    val (o, e) = uploadDirRecursiveToServer(baseUrl, token, child, targetRel, session, onBytesSent)
                    okCount += o; errCount += e
                } else {
                    val qPath = URLEncoder.encode(targetRel, "UTF-8")
                    val qName = URLEncoder.encode(child.name, "UTF-8")
                    val (ok, _) = httpStreamUploadSingle(baseUrl, token, "/api/v1/storage/upload?path=$qPath&filename=$qName", child, session, targetRel, onBytesSent)
                    if (ok) okCount++ else errCount++
                }
            }
            return okCount to errCount
        }

        @JavascriptInterface
        fun uploadLocalPathsToServer(
            pathsJson: String,
            serverDestPath: String,
            serverUrl: String,
            authToken: String,
            deleteSourceAfter: Boolean
        ): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val baseUrl = serverUrl.trim().trimEnd('/')
            val token = authToken.trim()
            if (baseUrl.isEmpty() || token.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "Missing server connection or auth token").toString()
            }
            val cleanDest = serverDestPath.trim().replace('\\', '/').trim('/')
            val session = TransferSession()
            activeTransferSessions.add(session)
            Thread {
                var okItems = 0
                var failItems = 0
                var cancelled = false
                val deletedSources = JSONArray()
                try {
                    val arr = JSONArray(pathsJson)
                    val entries = ArrayList<Pair<File, File>>()
                    var totalBytes = 0L
                    for (i in 0 until arr.length()) {
                        val res = resolveAllowedLocalPath(arr.optString(i, ""), requireExists = true)
                        if (res == null) { failItems++; continue }
                        val (src, rootFile, _) = res
                        totalBytes += calcLocalBytes(src)
                        entries.add(src to rootFile)
                    }
                    val verb = if (deleteSourceAfter) "Moving" else "Copying"
                    val denom = maxOf(1L, totalBytes)
                    var sentBytes = 0L
                    var lastEmitMs = 0L
                    var lastPct = -1
                    val emitProgress = { force: Boolean ->
                        val now = System.currentTimeMillis()
                        val pct = if (totalBytes > 0L) {
                            ((sentBytes.toDouble() / denom.toDouble()) * 100.0).toInt().coerceIn(0, 99)
                        } else {
                            ((okItems.toDouble() / maxOf(1, entries.size).toDouble()) * 100.0).toInt().coerceIn(0, 99)
                        }
                        if (force || now - lastEmitMs >= 120L || pct > lastPct) {
                            lastEmitMs = now
                            lastPct = pct
                            val label = if (totalBytes > 0L) {
                                "$verb ${formatCompactTransferBytes(minOf(sentBytes, totalBytes))} / ${formatCompactTransferBytes(totalBytes)}"
                            } else {
                                "$verb $okItems/${entries.size} to Server"
                            }
                            postClipboardProgress(pct, label, false, true)
                        }
                    }
                    postClipboardProgress(0, "$verb 0% to Server...", false, true)
                    for ((src, rootFile) in entries) {
                        if (session.cancelled.get()) {
                            cancelled = true
                            break
                        }
                        val success: Boolean
                        if (src.isDirectory) {
                            val (_, e) = uploadDirRecursiveToServer(baseUrl, token, src, cleanDest, session) { delta ->
                                sentBytes += delta
                                emitProgress(false)
                            }
                            success = !session.cancelled.get() && e == 0
                        } else {
                            val qPath = URLEncoder.encode(cleanDest, "UTF-8")
                            val qName = URLEncoder.encode(src.name, "UTF-8")
                            val (ok, _) = httpStreamUploadSingle(baseUrl, token, "/api/v1/storage/upload?path=$qPath&filename=$qName", src, session, cleanDest) { delta ->
                                sentBytes += delta
                                emitProgress(false)
                            }
                            success = ok
                        }
                        if (session.cancelled.get()) {
                            cancelled = true
                            break
                        }
                        if (success) {
                            okItems++
                            if (deleteSourceAfter && src.absolutePath != rootFile.absolutePath) {
                                val rmOk = try { if (src.isDirectory) src.deleteRecursively() else src.delete() } catch (_: Exception) { false }
                                if (rmOk) deletedSources.put(src.absolutePath)
                            }
                        } else {
                            failItems++
                        }
                        emitProgress(true)
                    }
                } catch (_: Exception) {
                    if (session.cancelled.get()) cancelled = true else failItems++
                } finally {
                    activeTransferSessions.remove(session)
                }
                val upOk = !cancelled && okItems > 0 && failItems == 0
                val upLabel = when {
                    cancelled -> "Cancelled"
                    upOk -> "${if (deleteSourceAfter) "Moved" else "Uploaded"} $okItems item(s)"
                    else -> "Failed: $failItems error(s)"
                }
                postClipboardProgress(if (upOk) 100 else 0, upLabel, true, upOk, cancelled)
                val detailJson = JSONObject().apply {
                    put("ok", upOk)
                    put("cancelled", cancelled)
                    put("direction", "phone_to_server")
                    put("done", okItems)
                    put("failed", failItems)
                    put("moved", deleteSourceAfter)
                    put("dest", cleanDest)
                    put("deleted_sources", deletedSources)
                }.toString()
                activity.runOnUiThread {
                    val msg = if (failItems == 0) {
                        "${if (deleteSourceAfter) "Moved" else "Uploaded"} $okItems item(s) to server"
                    } else {
                        "Transfer finished: $okItems succeeded, $failItems failed"
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    try {
                        activity.activeWebView?.evaluateJavascript(
                            "window.dispatchEvent(new CustomEvent('myserver-local-transfer-done',{detail:$detailJson}));",
                            null
                        )
                    } catch (_: Exception) {}
                }
            }.start()
            return JSONObject().put("ok", true).put("started", true).toString()
        }

        @JavascriptInterface
        fun downloadServerPathsToLocal(
            itemsJson: String,
            localDestDir: String,
            serverUrl: String,
            authToken: String
        ): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val destResolved = resolveAllowedLocalPath(localDestDir, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Local destination folder not found").toString()
            val targetDir = destResolved.first
            if (!targetDir.isDirectory) {
                return JSONObject().put("ok", false).put("error", "Destination is not a folder").toString()
            }
            val baseUrl = serverUrl.trim().trimEnd('/')
            val token = authToken.trim()
            if (baseUrl.isEmpty() || token.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "Missing server connection or auth token").toString()
            }
            val session = TransferSession()
            activeTransferSessions.add(session)
            Thread {
                var okItems = 0
                var failItems = 0
                var cancelled = false
                val downloadedPaths = JSONArray()
                try {
                    val arr = JSONArray(itemsJson)
                    var totalExpectedBytes = 0L
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val sz = obj.optLong("size", 0L)
                        if (sz > 0L) totalExpectedBytes += sz
                    }
                    var downloadedBytes = 0L
                    var lastEmitMs = 0L
                    var lastPct = -1
                    var dynamicDenom = totalExpectedBytes
                    val emitProgress = { force: Boolean ->
                        val now = System.currentTimeMillis()
                        val denom = dynamicDenom
                        val pct = if (denom > 0L) {
                            ((downloadedBytes.toDouble() / denom.toDouble()) * 100.0).toInt().coerceIn(0, 99)
                        } else {
                            ((okItems.toDouble() / maxOf(1, arr.length()).toDouble()) * 100.0).toInt().coerceIn(0, 99)
                        }
                        if (force || now - lastEmitMs >= 120L || pct > lastPct) {
                            lastEmitMs = now
                            lastPct = pct
                            val label = if (denom > 0L) {
                                "Copying ${formatCompactTransferBytes(minOf(downloadedBytes, denom))} / ${formatCompactTransferBytes(denom)} to Phone"
                            } else {
                                "Copying $okItems/${arr.length()} to Phone"
                            }
                            postClipboardProgress(pct, label, false, true)
                        }
                    }
                    postClipboardProgress(0, "Copying 0% to Phone...", false, true)
                    for (i in 0 until arr.length()) {
                        if (session.cancelled.get()) {
                            cancelled = true
                            break
                        }
                        val obj = arr.optJSONObject(i) ?: continue
                        val relPath = obj.optString("relative_path", "").trim()
                        val rawName = obj.optString("name", relPath.substringAfterLast('/')).trim()
                        if (relPath.isEmpty()) { failItems++; continue }
                        val safeName = sanitizeLocalItemName(rawName).ifEmpty { "file" }
                        val destFile = uniqueLocalDest(targetDir, safeName)
                        val tmpFile = File(targetDir, ".${destFile.name}.part")
                        var conn: HttpURLConnection? = null
                        try {
                            val qPath = URLEncoder.encode(relPath, "UTF-8")
                            conn = (URL("$baseUrl/api/v1/storage/download?path=$qPath").openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                connectTimeout = 20000
                                readTimeout = 300000
                                setRequestProperty("Authorization", "Bearer $token")
                            }
                            session.activeConn.set(conn)
                            if (conn.responseCode in 200..299) {
                                if (totalExpectedBytes <= 0L && conn.contentLengthLong > 0L) {
                                    dynamicDenom = maxOf(dynamicDenom, downloadedBytes + conn.contentLengthLong)
                                }
                                conn.inputStream.use { inp ->
                                    FileOutputStream(tmpFile).use { out ->
                                        val buf = ByteArray(65536)
                                        while (true) {
                                            if (session.cancelled.get()) {
                                                throw InterruptedException("Cancelled")
                                            }
                                            val r = inp.read(buf)
                                            if (r <= 0) break
                                            out.write(buf, 0, r)
                                            downloadedBytes += r.toLong()
                                            emitProgress(false)
                                        }
                                    }
                                }
                                if (session.cancelled.get()) {
                                    try { tmpFile.delete() } catch (_: Exception) {}
                                    cancelled = true
                                    break
                                }
                                if (tmpFile.renameTo(destFile)) {
                                    okItems++
                                    downloadedPaths.put(relPath)
                                } else {
                                    failItems++
                                    try { tmpFile.delete() } catch (_: Exception) {}
                                }
                            } else {
                                failItems++
                            }
                        } catch (_: InterruptedException) {
                            cancelled = true
                            try { tmpFile.delete() } catch (_: Exception) {}
                            break
                        } catch (_: Exception) {
                            try { tmpFile.delete() } catch (_: Exception) {}
                            if (session.cancelled.get()) {
                                cancelled = true
                                break
                            }
                            failItems++
                        } finally {
                            session.activeConn.compareAndSet(conn, null)
                            try { conn?.disconnect() } catch (_: Exception) {}
                        }
                        emitProgress(true)
                    }
                } catch (_: Exception) {
                    if (session.cancelled.get()) cancelled = true else failItems++
                } finally {
                    activeTransferSessions.remove(session)
                }
                val dlOk = !cancelled && okItems > 0 && failItems == 0
                val dlLabel = when {
                    cancelled -> "Cancelled"
                    dlOk -> "Saved $okItems item(s) to Phone"
                    else -> "Failed: $failItems error(s)"
                }
                postClipboardProgress(if (dlOk) 100 else 0, dlLabel, true, dlOk, cancelled)
                val detailJson = JSONObject().apply {
                    put("ok", dlOk)
                    put("cancelled", cancelled)
                    put("direction", "server_to_phone")
                    put("done", okItems)
                    put("failed", failItems)
                    put("downloaded_paths", downloadedPaths)
                    put("dest", targetDir.absolutePath)
                }.toString()
                activity.runOnUiThread {
                    val msg = if (failItems == 0) "Saved $okItems item(s) to phone" else "Download finished: $okItems succeeded, $failItems failed"
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    try {
                        activity.activeWebView?.evaluateJavascript(
                            "window.dispatchEvent(new CustomEvent('myserver-local-transfer-done',{detail:$detailJson}));",
                            null
                        )
                    } catch (_: Exception) {}
                }
            }.start()
            return JSONObject().put("ok", true).put("started", true).toString()
        }

        @JavascriptInterface
        fun relayLocalItemToDesktop(
            localPath: String,
            mode: String,
            deviceId: String,
            targetUsername: String,
            serverUrl: String,
            authToken: String
        ): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val resolved = resolveAllowedLocalPath(localPath, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Item not found").toString()
            val item = resolved.first
            val isOpenMode = mode.lowercase(Locale.ROOT) == "open"
            val isMobileMode = mode.lowercase(Locale.ROOT) == "mobile"
            if (isOpenMode && item.isDirectory) {
                return JSONObject().put("ok", false).put("error", "Use Send to Device for folders").toString()
            }
            val baseUrl = serverUrl.trim().trimEnd('/')
            val token = authToken.trim()
            if (baseUrl.isEmpty() || token.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "Missing server connection or auth token").toString()
            }
            Thread {
                var tmpZip: File? = null
                var ok = false
                var errMsg = ""
                try {
                    val isFolderArchive = item.isDirectory
                    val uploadFile: File = if (isFolderArchive) {
                        val z = File.createTempFile("myserver_desk_", ".zip", activity.cacheDir)
                        tmpZip = z
                        ZipOutputStream(BufferedOutputStream(FileOutputStream(z))).use { zos ->
                            addFileToZip(zos, item, item.name)
                        }
                        z
                    } else item
                    val uploadName = if (isFolderArchive) "${item.name}.zip" else item.name
                    if (isMobileMode) {
                        val boundary = "----MyServerMob${System.currentTimeMillis()}"
                        val selfDevId = ClipboardSyncClient.getDeviceId(activity)
                        val selfDevName = ClipboardSyncClient.getDeviceName()
                        val targetDevId = deviceId.trim().let { if (it == "__mobile_inbox__") "" else it }
                        var conn: HttpURLConnection? = null
                        try {
                            conn = (URL("$baseUrl/api/v1/mobile-share/upload").openConnection() as HttpURLConnection).apply {
                                requestMethod = "POST"
                                doOutput = true
                                connectTimeout = 15000
                                readTimeout = 120000
                                setRequestProperty("Authorization", "Bearer $token")
                                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                                setChunkedStreamingMode(65536)
                            }
                            conn.outputStream.use { rawOut ->
                                fun writeField(name: String, value: String) {
                                    val part = "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n"
                                    rawOut.write(part.toByteArray(Charsets.UTF_8))
                                }
                                writeField("original_name", item.name)
                                writeField("device_name", selfDevName)
                                writeField("device_id", selfDevId)
                                if (targetDevId.isNotEmpty()) writeField("target_device_id", targetDevId)
                                if (isFolderArchive) writeField("is_folder_archive", "true")
                                val safeName = uploadName.replace("\"", "_")
                                val header = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\nContent-Type: application/octet-stream\r\n\r\n"
                                rawOut.write(header.toByteArray(Charsets.UTF_8))
                                uploadFile.inputStream().use { inp ->
                                    val buf = ByteArray(65536)
                                    while (true) {
                                        val n = inp.read(buf)
                                        if (n <= 0) break
                                        rawOut.write(buf, 0, n)
                                    }
                                }
                                rawOut.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                                rawOut.flush()
                            }
                            val code = conn.responseCode
                            if (code in 200..299) {
                                ok = true
                            } else {
                                val errStr = try { conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "" } catch (_: Exception) { "" }
                                errMsg = try { JSONObject(errStr).optString("detail", "HTTP $code") } catch (_: Exception) { "HTTP $code" }
                            }
                        } finally {
                            try { conn?.disconnect() } catch (_: Exception) {}
                        }
                    } else {
                    val qName = URLEncoder.encode(uploadName, "UTF-8")
                    val (upOk, upBody) = httpStreamUploadSingle(baseUrl, token, "/api/v1/storage/share-relay/upload?filename=$qName", uploadFile)
                    if (!upOk) throw IllegalStateException("Relay upload failed")
                    val relayId = JSONObject(upBody).optString("relay_id", "").trim()
                    if (relayId.isEmpty()) throw IllegalStateException("Missing relay_id")

                    val endpoint = if (isOpenMode) "/api/v1/storage/open-on-desktop" else "/api/v1/storage/share-to-desktop"
                    val payload = JSONObject().apply {
                        put("relay_id", relayId)
                        put("device_id", deviceId.trim())
                        if (targetUsername.isNotBlank()) put("target_username", targetUsername.trim())
                        if (!isOpenMode && isFolderArchive) put("is_folder_archive", true)
                    }.toString().toByteArray(Charsets.UTF_8)
                    var conn: HttpURLConnection? = null
                    try {
                        conn = (URL("$baseUrl$endpoint").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 10000
                            readTimeout = 20000
                            setRequestProperty("Authorization", "Bearer $token")
                            setRequestProperty("Content-Type", "application/json; charset=utf-8")
                            setFixedLengthStreamingMode(payload.size)
                            outputStream.use { it.write(payload) }
                        }
                        val code = conn.responseCode
                        if (code in 200..299) {
                            ok = true
                        } else {
                            val errStr = try { conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "" } catch (_: Exception) { "" }
                            errMsg = try { JSONObject(errStr).optString("detail", "HTTP $code") } catch (_: Exception) { "HTTP $code" }
                        }
                    } finally {
                        try { conn?.disconnect() } catch (_: Exception) {}
                    }
                    }
                } catch (ex: Exception) {
                    errMsg = ex.message ?: "Relay failed"
                } finally {
                    try { tmpZip?.delete() } catch (_: Exception) {}
                }
                val detailJson = JSONObject().apply {
                    put("ok", ok)
                    put("mode", mode)
                    put("name", item.name)
                    put("error", errMsg)
                }.toString()
                activity.runOnUiThread {
                    val toastTxt = if (ok) {
                        if (isOpenMode) "Opening ${item.name} on Desktop..." else if (isMobileMode) "Sent ${item.name} to phone" else "Sent ${item.name} to device"
                    } else {
                        "Failed: $errMsg"
                    }
                    Toast.makeText(activity, toastTxt, Toast.LENGTH_SHORT).show()
                    try {
                        activity.activeWebView?.evaluateJavascript(
                            "window.dispatchEvent(new CustomEvent('myserver-local-relay-done',{detail:$detailJson}));",
                            null
                        )
                    } catch (_: Exception) {}
                }
            }.start()
            return JSONObject().put("ok", true).put("started", true).toString()
        }

        @JavascriptInterface
        fun uploadLocalFileToServer(
            localPath: String,
            serverDestPath: String,
            serverUrl: String,
            authToken: String
        ): String {
            if (!hasLocalFileManagerPermission()) {
                return JSONObject().put("ok", false).put("error", "Storage permission required").toString()
            }
            val resolved = resolveAllowedLocalPath(localPath, requireExists = true)
                ?: return JSONObject().put("ok", false).put("error", "Local file not found").toString()
            val file = resolved.first
            if (!file.isFile) {
                return JSONObject().put("ok", false).put("error", "Only files can be uploaded").toString()
            }
            val baseUrl = serverUrl.trim().trimEnd('/')
            val token = authToken.trim()
            if (baseUrl.isEmpty() || token.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "Missing server connection or auth token").toString()
            }
            val cleanDest = serverDestPath.trim().replace('\\', '/').trim('/')
            Thread {
                var conn: HttpURLConnection? = null
                var ok = false
                var errMsg = ""
                try {
                    val qPath = URLEncoder.encode(cleanDest, "UTF-8")
                    val qName = URLEncoder.encode(file.name, "UTF-8")
                    val url = URL("$baseUrl/api/v1/storage/upload?path=$qPath&filename=$qName")
                    val boundary = "----MyServerLocalUpload${System.currentTimeMillis()}"
                    val activeConn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        useCaches = false
                        connectTimeout = 20000
                        readTimeout = 300000
                        setChunkedStreamingMode(65536)
                        setRequestProperty("Authorization", "Bearer $token")
                        setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    }
                    conn = activeConn
                    val safeHeaderName = file.name.replace("\"", "_")
                    val mime = resolveMimeTypeForFile(file).let { if (it == "*/*") "application/octet-stream" else it }
                    val header = buildString {
                        append("--$boundary\r\n")
                        append("Content-Disposition: form-data; name=\"path\"\r\n\r\n")
                        append(cleanDest)
                        append("\r\n--$boundary\r\n")
                        append("Content-Disposition: form-data; name=\"file\"; filename=\"$safeHeaderName\"\r\n")
                        append("Content-Type: $mime\r\n\r\n")
                    }.toByteArray(Charsets.UTF_8)
                    val footer = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
                    activeConn.outputStream.use { os ->
                        os.write(header)
                        FileInputStream(file).use { fis ->
                            val buf = ByteArray(65536)
                            while (true) {
                                val read = fis.read(buf)
                                if (read <= 0) break
                                os.write(buf, 0, read)
                            }
                        }
                        os.write(footer)
                        os.flush()
                    }
                    val code = activeConn.responseCode
                    if (code in 200..299) {
                        ok = true
                    } else {
                        val errBody = try {
                            activeConn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                        } catch (_: Exception) { "" }
                        errMsg = try {
                            JSONObject(errBody).optString("detail", "Upload failed ($code)")
                        } catch (_: Exception) {
                            "Upload failed ($code)"
                        }
                    }
                } catch (ex: Exception) {
                    errMsg = ex.message ?: "Upload failed"
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
                val detailJson = JSONObject().apply {
                    put("ok", ok)
                    put("name", file.name)
                    put("path", file.absolutePath)
                    put("dest", cleanDest)
                    put("error", errMsg)
                }.toString()
                activity.runOnUiThread {
                    val toastText = if (ok) "Uploaded ${file.name} to server" else "Upload failed: $errMsg"
                    Toast.makeText(activity, toastText, Toast.LENGTH_SHORT).show()
                    try {
                        activity.activeWebView?.evaluateJavascript(
                            "window.dispatchEvent(new CustomEvent('myserver-local-upload-done',{detail:$detailJson}));",
                            null
                        )
                    } catch (_: Exception) {}
                }
            }.start()
            return JSONObject().put("ok", true).put("started", true).toString()
        }
    }
}
