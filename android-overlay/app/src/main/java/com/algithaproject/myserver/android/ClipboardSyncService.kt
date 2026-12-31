package com.algithaproject.myserver.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground Service for multi-device Clipboard and Screenshot Sync.
 * Uses streaming MediaStore I/O, ConnectivityManager NetworkCallback,
 * SSE-aware fallback polling, and downsampled RGB_565 notification thumbnails.
 */
class ClipboardSyncService : Service() {

    companion object {
        const val ACTION_START = "com.algithaproject.myserver.android.CLIP_SYNC_START"
        const val ACTION_RECONNECT = "com.algithaproject.myserver.android.CLIP_SYNC_RECONNECT"
        const val ACTION_STOP = "com.algithaproject.myserver.android.CLIP_SYNC_STOP"
        const val ACTION_PAUSE_ACCESS = "com.algithaproject.myserver.android.CLIP_PAUSE_ACCESS"
        const val ACTION_RESUME_SYNC = "com.algithaproject.myserver.android.CLIP_RESUME_SYNC"
        const val ACTION_REENABLE_ACCESS = "com.algithaproject.myserver.android.CLIP_REENABLE_ACCESS"
        const val ACTION_REFRESH_NOTIFICATION = "com.algithaproject.myserver.android.CLIP_REFRESH_NOTIF"
        const val ACTION_DOWNLOAD_MOBILE_SHARE = "com.algithaproject.myserver.android.DOWNLOAD_MOBILE_SHARE"
        const val EXTRA_MOBILE_SHARE_JSON = "mobile_share_json"
        const val EXTRA_STARTED_AS_FOREGROUND = "com.algithaproject.myserver.android.CLIP_STARTED_AS_FOREGROUND"
        private const val CHANNEL_ID = "myserver_clipboard_sync_channel"
        private const val ALERT_CHANNEL_ID = "myserver_clipboard_alerts"
        private const val NOTIFICATION_ID = 4109
        private const val NOTIFICATION_ID_IMAGE = 4110
        private const val NOTIFICATION_ID_MOBILE_SHARE = 4112
        private const val MAX_IMAGE_BYTES = 25 * 1024 * 1024

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var isSseConnected: Boolean = false

        @Volatile
        var isNetworkAvailable: Boolean = true
    }

    private var screenshotObserver: ContentObserver? = null
    private var clipChangedListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val uploadedMediaIds = LinkedHashSet<Long>()
    private val scanHandler = Handler(Looper.getMainLooper())
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    private val sseConnected = AtomicBoolean(false)
    private val activeTransientDownloads = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var isInForeground: Boolean = false
    private var sseThread: Thread? = null
    private var pollThread: Thread? = null
    private var shizukuClipThread: Thread? = null
    private var autoReenableThread: Thread? = null
    private val privThreadsLock = Any()
    @Volatile
    private var currentSseConn: HttpURLConnection? = null
    @Volatile
    private var lastClipId: String = ""
    @Volatile
    private var lastPruneMs: Long = 0L
    private var serviceStartSec: Long = 0L

    private val scanTask700 = Runnable {
        if (!scanExecutor.isShutdown) {
            scanExecutor.execute { scanRecentScreenshots() }
        }
    }
    private val scanTask1800 = Runnable {
        if (!scanExecutor.isShutdown) {
            scanExecutor.execute { scanRecentScreenshots() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceStartSec = System.currentTimeMillis() / 1000L
        lastClipId = ClipboardSyncClient.getLastClipId(this)
        ensureChannels()
        registerNetworkCallback()
    }

    private fun registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || networkCallback != null) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    isNetworkAvailable = true
                    if (running.get() && !sseConnected.get()) {
                        sseThread?.interrupt()
                    }
                }

                override fun onLost(network: Network) {
                    isNetworkAvailable = false
                    sseConnected.set(false)
                    isSseConnected = false
                    try { currentSseConn?.disconnect() } catch (_: Exception) {}
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun refreshForegroundNotification() {
        if (!isRunning) return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    private fun stopForegroundAndFlag() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        isInForeground = false
    }

    private fun startForegroundSafe(): Boolean {
        return try {
            val notif = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            isInForeground = true
            true
        } catch (_: Exception) {
            isInForeground = false
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedAsForeground = intent?.getBooleanExtra(EXTRA_STARTED_AS_FOREGROUND, false) == true
        val action = intent?.action
        if (startedAsForeground && !isInForeground) {
            if (!startForegroundSafe()) {
                stopEverything()
                stopForegroundAndFlag()
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        if (action == ACTION_STOP) {
            stopEverything()
            stopForegroundAndFlag()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (intent == null) {
            val shouldRestart = ClipboardSyncClient.isAnyBackgroundServiceNeeded(this) &&
                ClipboardSyncClient.getCandidateBackendUrls(this).isNotEmpty() &&
                ClipboardSyncClient.getAuthToken(this).isNotEmpty()
            if (!shouldRestart) {
                stopEverything()
                stopForegroundAndFlag()
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        if (action == ACTION_PAUSE_ACCESS) {
            ClipboardAccessibilityService.requestDisableSelf(this)
            refreshForegroundNotification()
            if (!isRunning && isInForeground && activeTransientDownloads.get() <= 0) {
                stopForegroundAndFlag()
                stopSelf(startId)
            }
            return if (isRunning) START_STICKY else START_NOT_STICKY
        }

        if (action == ACTION_RESUME_SYNC) {
            ClipboardSyncClient.setSyncPaused(this, false)
            ClipboardSyncClient.setProtectedAppActive(false)
            ClipboardSyncClient.setAutoReenablePending(this, false)
            ClipboardSyncClient.setSawProtectedAfterPause(this, false)
            ClipboardSyncClient.cancelAccessPausedNotification(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                ClipboardAccessTileService.requestTileRefresh(this)
            }
            refreshForegroundNotification()
            ensurePrivilegedThreadsIfNeeded()
            if (!isRunning && isInForeground && activeTransientDownloads.get() <= 0) {
                stopForegroundAndFlag()
                stopSelf(startId)
            }
            return if (isRunning) START_STICKY else START_NOT_STICKY
        }

        if (action == ACTION_REENABLE_ACCESS) {
            val ok = PrivilegedBridge.setAccessibilityEnabledDirect(this, true)
            if (ok) {
                Handler(Looper.getMainLooper()).post {
                    try {
                        Toast.makeText(applicationContext, "Clipboard access enabled", Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                    }
                }
            } else {
                try {
                    startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                } catch (_: Exception) {
                }
            }
            refreshForegroundNotification()
            ensurePrivilegedThreadsIfNeeded()
            if (!isRunning && isInForeground && activeTransientDownloads.get() <= 0) {
                stopForegroundAndFlag()
                stopSelf(startId)
            }
            return if (isRunning) START_STICKY else START_NOT_STICKY
        }

        if (action == ACTION_REFRESH_NOTIFICATION) {
            refreshForegroundNotification()
            ensurePrivilegedThreadsIfNeeded()
            if (!isRunning && isInForeground && activeTransientDownloads.get() <= 0) {
                stopForegroundAndFlag()
                stopSelf(startId)
            }
            return if (isRunning) START_STICKY else START_NOT_STICKY
        }

        if (action == ACTION_DOWNLOAD_MOBILE_SHARE) {
            val rawJson = intent?.getStringExtra(EXTRA_MOBILE_SHARE_JSON).orEmpty()
            val candidates = ClipboardSyncClient.getCandidateBackendUrls(this)
            val baseUrl = candidates.firstOrNull() ?: ""
            val token = ClipboardSyncClient.getAuthToken(this)
            var launchedTransient = false
            if (rawJson.isNotEmpty() && baseUrl.isNotEmpty() && token.isNotEmpty()) {
                try {
                    val itemObj = JSONObject(rawJson)
                    if (!isRunning) {
                        launchedTransient = true
                        activeTransientDownloads.incrementAndGet()
                        handleIncomingMobileFile(baseUrl, token, itemObj, forceDownload = true) {
                            if (activeTransientDownloads.decrementAndGet() <= 0 && !isRunning) {
                                stopForegroundAndFlag()
                                try { stopSelf() } catch (_: Exception) {}
                            }
                        }
                    } else {
                        handleIncomingMobileFile(baseUrl, token, itemObj, forceDownload = true)
                    }
                } catch (_: Exception) {
                    if (launchedTransient) {
                        activeTransientDownloads.decrementAndGet()
                        launchedTransient = false
                    }
                }
            }
            if (!isRunning && !launchedTransient && activeTransientDownloads.get() <= 0) {
                stopForegroundAndFlag()
                stopSelf(startId)
            }
            return if (isRunning) START_STICKY else START_NOT_STICKY
        }

        if (action == ACTION_RECONNECT) {
            serviceStartSec = System.currentTimeMillis() / 1000L
            lastClipId = ClipboardSyncClient.getLastClipId(this)
            sseConnected.set(false)
            isSseConnected = false
            try { currentSseConn?.disconnect() } catch (_: Exception) {}
            currentSseConn = null
            sseThread?.interrupt()
            pollThread?.interrupt()
            refreshForegroundNotification()
            ensurePrivilegedThreadsIfNeeded()
            if (!isRunning && isInForeground && activeTransientDownloads.get() <= 0) {
                stopForegroundAndFlag()
                stopSelf(startId)
            }
            return if (isRunning) START_STICKY else START_NOT_STICKY
        }

        if (!isInForeground && !startForegroundSafe()) {
            stopEverything()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        isRunning = true
        registerNetworkCallback()
        registerScreenshotObserver()
        registerClipboardListener()
        startSyncLoops()
        if (!scanExecutor.isShutdown) {
            scanExecutor.execute {
                PrivilegedBridge.ensureBackgroundSurvivalGrantsOnce(this)
                lastPruneMs = System.currentTimeMillis()
                ClipboardSyncClient.pruneExpiredOwnedImages(this)
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        stopEverything()
        stopForegroundAndFlag()
        stopSelf(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopEverything()
        stopForegroundAndFlag()
        stopSelf(startId)
    }

    override fun onDestroy() {
        stopEverything()
        stopForegroundAndFlag()
        scanExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun stopEverything() {
        isRunning = false
        running.set(false)
        sseConnected.set(false)
        isSseConnected = false
        scanHandler.removeCallbacksAndMessages(null)
        unregisterNetworkCallback()
        try { currentSseConn?.disconnect() } catch (_: Exception) {}
        currentSseConn = null
        sseThread?.interrupt()
        sseThread = null
        pollThread?.interrupt()
        pollThread = null
        shizukuClipThread?.interrupt()
        shizukuClipThread = null
        autoReenableThread?.interrupt()
        autoReenableThread = null
        unregisterClipboardListener()
        screenshotObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {
            }
        }
        screenshotObserver = null
    }

    private fun registerClipboardListener() {
        if (clipChangedListener != null) return
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val listener = ClipboardManager.OnPrimaryClipChangedListener {
                if (!running.get()) return@OnPrimaryClipChangedListener
                tryReadAndPushLocalClipboard()
            }
            cm.addPrimaryClipChangedListener(listener)
            clipChangedListener = listener
        } catch (_: Exception) {
        }
    }

    private fun unregisterClipboardListener() {
        val listener = clipChangedListener ?: return
        clipChangedListener = null
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.removePrimaryClipChangedListener(listener)
        } catch (_: Exception) {
        }
    }

    private fun tryReadAndPushLocalClipboard(): Boolean {
        if (ClipboardSyncClient.isSyncPaused(this) ||
            ClipboardSyncClient.isProtectedAppActive()
        ) {
            return false
        }
        if (System.currentTimeMillis() - ClipboardSyncClient.getLastRemoteWriteMs(this) < 4000L) {
            return false
        }
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            val clip = cm.primaryClip ?: return false
            if (ClipboardSyncClient.isSensitiveClip(clip)) return false
            if (clip.itemCount <= 0) return false
            val item = clip.getItemAt(0)
            val uri = item.uri
            val uriMime = if (uri != null) (contentResolver.getType(uri) ?: "") else ""
            if (uri != null && (uriMime.startsWith("image/", true) || clip.description?.hasMimeType("image/*") == true)) {
                if (ClipboardSyncClient.isSendImageEnabled(this)) {
                    ClipboardSyncClient.pushClipboardImageUriAsync(this, uri, force = false)
                    return true
                }
                return false
            }
            if (!ClipboardSyncClient.isSendTextEnabled(this)) return false
            val text = item.coerceToText(this)?.toString()?.trim() ?: return false
            if (text.isNotEmpty() && !text.startsWith("content://")) {
                ClipboardSyncClient.pushTextAsync(this, text, force = false)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun registerScreenshotObserver() {
        if (screenshotObserver != null) return
        val observer = object : ContentObserver(scanHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                if (!ClipboardSyncClient.isSendImageEnabled(this@ClipboardSyncService) ||
                    ClipboardSyncClient.isSyncPaused(this@ClipboardSyncService) ||
                    ClipboardSyncClient.isProtectedAppActive()
                ) {
                    return
                }
                scanHandler.removeCallbacks(scanTask700)
                scanHandler.removeCallbacks(scanTask1800)
                scanHandler.postDelayed(scanTask700, 700L)
                scanHandler.postDelayed(scanTask1800, 1800L)
            }
        }
        screenshotObserver = observer
        contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            observer
        )
    }

    private fun scanRecentScreenshots() {
        if (!ClipboardSyncClient.isSendImageEnabled(this) ||
            ClipboardSyncClient.isSyncPaused(this) ||
            ClipboardSyncClient.isProtectedAppActive()
        ) {
            return
        }
        try {
            val nowSec = System.currentTimeMillis() / 1000L
            val proj = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.MIME_TYPE,
                    MediaStore.Images.Media.DATE_ADDED,
                    MediaStore.Images.Media.RELATIVE_PATH,
                    MediaStore.Images.Media.IS_PENDING
                )
            } else {
                @Suppress("DEPRECATION")
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.MIME_TYPE,
                    MediaStore.Images.Media.DATE_ADDED,
                    MediaStore.Images.Media.DATA
                )
            }

            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                proj,
                null,
                null,
                "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { c ->
                var inspected = 0
                while (c.moveToNext() && inspected < 5) {
                    inspected++
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: ""
                    val mime = c.getString(2) ?: "image/png"
                    val dateAdded = c.getLong(3)
                    val pathOrRel = c.getString(4) ?: ""
                    val isPending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) c.getInt(5) else 0

                    if (isPending == 1) continue
                    if (nowSec - dateAdded > 30L) continue
                    if (pathOrRel.contains("MyServer", ignoreCase = true)) continue
                    val isScreenshot = pathOrRel.contains("Screenshots", ignoreCase = true) ||
                        name.contains("screenshot", ignoreCase = true)
                    if (!isScreenshot) continue

                    val alreadySent = synchronized(uploadedMediaIds) { uploadedMediaIds.contains(id) }
                    if (alreadySent) continue

                    synchronized(uploadedMediaIds) {
                        uploadedMediaIds.add(id)
                        while (uploadedMediaIds.size > 64) {
                            val first = uploadedMediaIds.firstOrNull() ?: break
                            uploadedMediaIds.remove(first)
                        }
                    }
                    val itemUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    ClipboardSyncClient.pushImageUriStreamAsync(
                        this,
                        itemUri,
                        filename = name.ifEmpty { "screenshot_${System.currentTimeMillis()}.png" },
                        mimeType = mime,
                        force = false
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun startSyncLoops() {
        if (!running.compareAndSet(false, true)) return
        sseThread = Thread {
            var backoffMs = 4000L
            var candidateIdx = 0
            while (running.get()) {
                val candidates = ClipboardSyncClient.getCandidateBackendUrls(this)
                val token = ClipboardSyncClient.getAuthToken(this)
                if (candidates.isEmpty() || token.isEmpty() || !isNetworkAvailable) {
                    sseConnected.set(false)
                    isSseConnected = false
                    try {
                        Thread.sleep(if (!isNetworkAvailable) 5000L else 10000L)
                    } catch (_: InterruptedException) {
                        if (!running.get()) break
                    }
                    continue
                }
                val baseUrl = candidates[candidateIdx % candidates.size]
                val selfDevId = ClipboardSyncClient.getDeviceId(this)
                val selfDevName = ClipboardSyncClient.getDeviceName().replace("\r", " ").replace("\n", " ").trim().take(64)
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL("$baseUrl/api/v1/events/stream").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 45000
                        instanceFollowRedirects = false
                        setRequestProperty("Authorization", "Bearer $token")
                        setRequestProperty("Accept", "text/event-stream")
                        setRequestProperty("X-MyServer-Channel", "mobile_agent")
                        setRequestProperty("X-MyServer-Platform", "android")
                        if (selfDevId.isNotEmpty()) setRequestProperty("X-MyServer-Device-Id", selfDevId)
                        if (selfDevName.isNotEmpty()) setRequestProperty("X-MyServer-Device-Name", selfDevName)
                    }
                    currentSseConn = conn
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw java.io.IOException("SSE HTTP $code")
                    }
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                        sseConnected.set(true)
                        isSseConnected = true
                        backoffMs = 4000L
                        if (ClipboardSyncClient.isMobileShareEnabled(this)) {
                            Thread({
                                try { syncMobileShareInbox(listOf(baseUrl), token) } catch (_: Exception) {}
                            }, "myserver-mobshare-catchup").apply {
                                isDaemon = true
                                start()
                            }
                        }
                        var eventType = ""
                        while (running.get()) {
                            if (ClipboardSyncClient.getAuthToken(this) != token ||
                                ClipboardSyncClient.getCandidateBackendUrls(this) != candidates
                            ) {
                                break
                            }
                            val line = reader.readLine() ?: break
                            val trimmed = line.trim()
                            if (trimmed.startsWith("event:")) {
                                eventType = trimmed.substring(6).trim()
                            } else if (trimmed.startsWith("data:") && eventType == "clipboard_updated") {
                                val rawJson = trimmed.substring(5).trim()
                                try {
                                    val obj = JSONObject(rawJson)
                                    val dataObj = obj.optJSONObject("data")
                                    val evUser = (dataObj?.optString("user", "") ?: obj.optString("user", ""))
                                        .trim().lowercase()
                                    val activeUser = ClipboardSyncClient.getActiveUsername(this)
                                    if (evUser.isNotEmpty() && activeUser.isNotEmpty() && evUser != activeUser) {
                                        ClipboardSyncClient.logDebug("SSE", "drop_cross_account evUser=$evUser active=$activeUser")
                                    } else {
                                        val item = dataObj?.optJSONObject("item") ?: obj.optJSONObject("item")
                                        if (item != null) {
                                            handleIncomingItem(baseUrl, token, item)
                                        }
                                    }
                                } catch (_: Exception) {
                                }
                                eventType = ""
                            } else if (trimmed.startsWith("data:") && eventType == "mobile_file_shared") {
                                val rawJson = trimmed.substring(5).trim()
                                try {
                                    val obj = JSONObject(rawJson)
                                    val dataObj = obj.optJSONObject("data")
                                    val evUser = (dataObj?.optString("user", "") ?: obj.optString("user", ""))
                                        .trim().lowercase()
                                    val activeUser = ClipboardSyncClient.getActiveUsername(this)
                                    if (evUser.isNotEmpty() && activeUser.isNotEmpty() && evUser != activeUser) {
                                        ClipboardSyncClient.logDebug("MOBSHARE", "drop_cross_account evUser=$evUser active=$activeUser")
                                    } else {
                                        val item = dataObj?.optJSONObject("item") ?: obj.optJSONObject("item")
                                        if (item != null) {
                                            val tgtDev = item.optString("target_device_id", "").trim()
                                            if (tgtDev.isEmpty() || selfDevId.isEmpty() || tgtDev == selfDevId) {
                                                handleIncomingMobileFile(baseUrl, token, item)
                                            }
                                        }
                                    }
                                } catch (_: Exception) {
                                }
                                eventType = ""
                            }
                        }
                    }
                } catch (_: Exception) {
                    sseConnected.set(false)
                    isSseConnected = false
                    candidateIdx++
                    if (!running.get()) break
                    try {
                        Thread.sleep(if (candidates.size > 1 && candidateIdx % candidates.size != 0) 1000L else backoffMs)
                    } catch (_: InterruptedException) {
                        if (!running.get()) break
                        backoffMs = 4000L
                        continue
                    }
                    if (candidates.size <= 1 || candidateIdx % candidates.size == 0) {
                        backoffMs = (backoffMs * 2L).coerceAtMost(30000L)
                    }
                } finally {
                    sseConnected.set(false)
                    isSseConnected = false
                    if (currentSseConn === conn) currentSseConn = null
                    conn?.disconnect()
                }
            }
        }.apply {
            isDaemon = true
            name = "myserver-android-clip-sse"
            start()
        }

        pollThread = Thread {
            var failStreak = 0
            while (running.get()) {
                val sleepMs = if (sseConnected.get() || !isNetworkAvailable) {
                    30000L
                } else if (failStreak > 0) {
                    (6000L * (1 shl failStreak.coerceAtMost(3))).coerceAtMost(60000L)
                } else {
                    6000L
                }
                try { Thread.sleep(sleepMs) } catch (_: InterruptedException) { break }
                if (!running.get()) break

                val nowMs = System.currentTimeMillis()
                if (ClipboardSyncClient.getAutoDeleteMinutes(this) > 0 && nowMs - lastPruneMs >= 60_000L) {
                    lastPruneMs = nowMs
                    ClipboardSyncClient.pruneExpiredOwnedImages(this)
                }

                // Pause HTTP fallback polling when SSE is healthy, offline, or sync is paused.
                if (sseConnected.get() ||
                    !isNetworkAvailable ||
                    ClipboardSyncClient.isSyncPaused(this) ||
                    ClipboardSyncClient.isProtectedAppActive()
                ) {
                    continue
                }

                val wantClipReceive = ClipboardSyncClient.isReceiveTextEnabled(this) ||
                    ClipboardSyncClient.isReceiveImageEnabled(this)
                val wantMobShare = ClipboardSyncClient.isMobileShareEnabled(this)
                if (!wantClipReceive && !wantMobShare) continue
                val candidates = ClipboardSyncClient.getCandidateBackendUrls(this)
                val token = ClipboardSyncClient.getAuthToken(this)
                if (candidates.isEmpty() || token.isEmpty()) continue
                if (wantClipReceive) {
                    var succeeded = false
                    for (baseUrl in candidates) {
                        var conn: HttpURLConnection? = null
                        try {
                            conn = (URL("$baseUrl/api/v1/clipboard/latest").openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                connectTimeout = 6000
                                readTimeout = 6000
                                instanceFollowRedirects = false
                                setRequestProperty("Authorization", "Bearer $token")
                            }
                            val code = conn.responseCode
                            if (code in 200..299) {
                                succeeded = true
                                failStreak = 0
                                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                                val obj = JSONObject(body)
                                val dataObj = obj.optJSONObject("data")
                                val item = dataObj?.optJSONObject("item") ?: obj.optJSONObject("item")
                                if (item != null) {
                                    handleIncomingItem(baseUrl, token, item)
                                }
                                break
                            }
                            if (code == 401 || code == 403) {
                                break
                            }
                        } catch (_: Exception) {
                        } finally {
                            conn?.disconnect()
                        }
                    }
                    if (!succeeded) {
                        failStreak = (failStreak + 1).coerceAtMost(6)
                    }
                }
                if (wantMobShare) {
                    syncMobileShareInbox(candidates, token)
                }
            }
        }.apply {
            isDaemon = true
            name = "myserver-android-clip-poll"
            start()
        }

        ensurePrivilegedThreadsIfNeeded()
    }

    private fun ensurePrivilegedThreadsIfNeeded() {
        if (!running.get()) return
        synchronized(privThreadsLock) {
            val privMode = PrivilegedBridge.getPrivilegedMode(this)
            val needPrivClip = privMode == PrivilegedBridge.MODE_SHIZUKU || privMode == PrivilegedBridge.MODE_ROOT
            if (needPrivClip && (shizukuClipThread == null || shizukuClipThread?.isAlive != true)) {
                shizukuClipThread = Thread {
                    while (running.get()) {
                        try { Thread.sleep(1500L) } catch (_: InterruptedException) { break }
                        if (!running.get()) break
                        val mode = PrivilegedBridge.getPrivilegedMode(this)
                        if (mode == PrivilegedBridge.MODE_SHIZUKU) {
                            if (!PrivilegedBridge.isShizukuAuthorized()) continue
                            if (!ClipboardSyncClient.isSendTextEnabled(this) ||
                                ClipboardSyncClient.isSyncPaused(this) ||
                                ClipboardSyncClient.isProtectedAppActive()
                            ) {
                                continue
                            }
                            if (System.currentTimeMillis() - ClipboardSyncClient.getLastRemoteWriteMs(this) < 4000L) continue
                            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                            if (pm != null && !pm.isInteractive) continue
                            try {
                                val clip = PrivilegedBridge.readClipboardViaShizuku(this) ?: continue
                                if (ClipboardSyncClient.isSensitiveClip(clip)) continue
                                if (clip.itemCount <= 0) continue
                                val text = clip.getItemAt(0).coerceToText(this)?.toString()?.trim() ?: ""
                                if (text.isNotEmpty() && !text.startsWith("content://")) {
                                    ClipboardSyncClient.pushTextAsync(this, text, force = false)
                                }
                            } catch (_: Exception) {
                            }
                        } else if (mode == PrivilegedBridge.MODE_ROOT) {
                            if (ClipboardSyncClient.isSyncPaused(this) ||
                                ClipboardSyncClient.isProtectedAppActive()
                            ) {
                                continue
                            }
                            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                            if (pm != null && !pm.isInteractive) continue
                            tryReadAndPushLocalClipboard()
                        } else {
                            break
                        }
                    }
                }.apply {
                    isDaemon = true
                    name = "myserver-android-shizuku-clip"
                    start()
                }
            }

            if (PrivilegedBridge.hasWriteSecureSettings(this) &&
                (autoReenableThread == null || autoReenableThread?.isAlive != true)
            ) {
                autoReenableThread = Thread {
                    var lastA11yRebindAttemptMs = 0L
                    while (running.get()) {
                        try { Thread.sleep(2500L) } catch (_: InterruptedException) { break }
                        if (!running.get()) break
                        if (!PrivilegedBridge.hasWriteSecureSettings(this)) break
                        if (!ClipboardSyncClient.isSyncPaused(this) &&
                            !ClipboardSyncClient.isProtectedAppActive() &&
                            !ClipboardSyncClient.isAutoReenablePending(this) &&
                            (ClipboardSyncClient.isSendTextEnabled(this) || ClipboardSyncClient.isSendImageEnabled(this)) &&
                            ClipboardAccessibilityService.isAccessibilityEnabled(this) &&
                            ClipboardAccessibilityService.activeInstance == null
                        ) {
                            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                            val nowMs = System.currentTimeMillis()
                            if ((pm == null || pm.isInteractive) &&
                                nowMs - (serviceStartSec * 1000L) >= 10_000L &&
                                nowMs - lastA11yRebindAttemptMs >= 45_000L
                            ) {
                                lastA11yRebindAttemptMs = nowMs
                                PrivilegedBridge.rebindAccessibilityServiceQuiet(this)
                            }
                        }
                        if (!ClipboardSyncClient.isAutoReenablePending(this)) continue
                        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                        if (pm != null && !pm.isInteractive) continue
                        try {
                            val fgPkg = PrivilegedBridge.getForegroundPackage(this) ?: continue
                            val lower = fgPkg.lowercase()
                            if (fgPkg == "com.android.systemui" ||
                                lower.contains("inputmethod") ||
                                lower.contains("keyboard") ||
                                lower.contains("gboard") ||
                                lower.contains("swiftkey")
                            ) {
                                continue
                            }
                            if (ClipboardSyncClient.isProtectedPackage(this, fgPkg)) {
                                ClipboardSyncClient.setSawProtectedAfterPause(this, true)
                            } else if (ClipboardSyncClient.hasSawProtectedAfterPause(this)) {
                                if (PrivilegedBridge.setAccessibilityEnabledDirect(this, true)) {
                                    ClipboardSyncClient.logDebug("PRIV", "auto_reenabled_after_exit fg=$fgPkg")
                                    Handler(Looper.getMainLooper()).post {
                                        try {
                                            Toast.makeText(applicationContext, "Clipboard access re-enabled", Toast.LENGTH_SHORT).show()
                                        } catch (_: Exception) {
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                }.apply {
                    isDaemon = true
                    name = "myserver-android-auto-reenable"
                    start()
                }
            }
        }
    }

    private fun isSameOrigin(targetUrl: String, baseUrl: String): Boolean {
        return try {
            val a = URL(targetUrl)
            val b = URL(baseUrl)
            val protoA = a.protocol.lowercase(Locale.ROOT)
            val protoB = b.protocol.lowercase(Locale.ROOT)
            if (protoA != protoB) return false
            if (protoA != "http" && protoA != "https") return false
            val hostA = a.host.lowercase(Locale.ROOT)
            val hostB = b.host.lowercase(Locale.ROOT)
            if (hostA.isEmpty() || hostA != hostB) return false
            val portA = if (a.port != -1) a.port else if (protoA == "https") 443 else 80
            val portB = if (b.port != -1) b.port else if (protoB == "https") 443 else 80
            portA == portB
        } catch (_: Exception) {
            false
        }
    }

    private fun sanitizeZipRelativeParts(rawEntryName: String): List<String>? {
        val norm = rawEntryName.replace('\\', '/').trimStart('/')
        if (norm.isEmpty() || norm.contains('\u0000')) return null
        val parts = norm.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts
    }

    private fun extractZipToLocalDir(zipFile: java.io.File, destRoot: java.io.File): Int {
        if (!destRoot.exists()) destRoot.mkdirs()
        val rootCanonical = destRoot.canonicalPath
        var extracted = 0
        java.util.zip.ZipInputStream(java.io.BufferedInputStream(java.io.FileInputStream(zipFile))).use { zis ->
            val buf = ByteArray(64 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val parts = sanitizeZipRelativeParts(entry.name)
                if (parts != null) {
                    val outFile = java.io.File(destRoot, parts.joinToString("/"))
                    val outCanonical = outFile.canonicalPath
                    if (outCanonical.startsWith(rootCanonical + java.io.File.separator) || outCanonical == rootCanonical) {
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            java.io.FileOutputStream(outFile).use { fos ->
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
        return extracted
    }

    private fun extractZipToSafTree(appCtx: Context, zipFile: java.io.File, treeUri: Uri, folderName: String): Int {
        val cr = appCtx.contentResolver
        val rootDocId = android.provider.DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val dirCache = HashMap<String, Uri>()
        dirCache[""] = rootDocUri

        fun ensureDir(relParts: List<String>): Uri {
            var curPath = ""
            var curUri = rootDocUri
            for (seg in relParts) {
                curPath = if (curPath.isEmpty()) seg else "$curPath/$seg"
                val cached = dirCache[curPath]
                if (cached != null) {
                    curUri = cached
                    continue
                }
                val created = android.provider.DocumentsContract.createDocument(
                    cr,
                    curUri,
                    android.provider.DocumentsContract.Document.MIME_TYPE_DIR,
                    seg
                ) ?: throw java.io.IOException("Failed to create folder $seg")
                dirCache[curPath] = created
                curUri = created
            }
            return curUri
        }

        val safeBaseParts = sanitizeZipRelativeParts(folderName) ?: listOf("SharedFolder")
        ensureDir(safeBaseParts)
        var extracted = 0
        java.util.zip.ZipInputStream(java.io.BufferedInputStream(java.io.FileInputStream(zipFile))).use { zis ->
            val buf = ByteArray(64 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val entryParts = sanitizeZipRelativeParts(entry.name)
                if (entryParts != null) {
                    val combined = if (entryParts.first().equals(safeBaseParts.first(), ignoreCase = true)) {
                        entryParts
                    } else {
                        safeBaseParts + entryParts
                    }
                    if (entry.isDirectory) {
                        ensureDir(combined)
                    } else {
                        val parentUri = ensureDir(combined.dropLast(1))
                        val fName = combined.last()
                        val ext = fName.substringAfterLast('.', "").lowercase()
                        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                            ?: "application/octet-stream"
                        val docUri = android.provider.DocumentsContract.createDocument(cr, parentUri, mime, fName)
                            ?: throw java.io.IOException("Failed to create file $fName")
                        cr.openOutputStream(docUri, "w")?.use { out ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        extracted++
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return extracted
    }

    private fun syncMobileShareInbox(candidates: List<String>, token: String) {
        if (!ClipboardSyncClient.isMobileShareEnabled(this)) return
        val selfDevId = try {
            java.net.URLEncoder.encode(ClipboardSyncClient.getDeviceId(this), "UTF-8")
        } catch (_: Exception) { "" }
        val inboxQuery = if (selfDevId.isNotEmpty()) "?device_id=$selfDevId" else ""
        for (baseUrl in candidates) {
            var msConn: HttpURLConnection? = null
            try {
                msConn = (URL("$baseUrl/api/v1/mobile-share/inbox$inboxQuery").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 6000
                    readTimeout = 6000
                    instanceFollowRedirects = false
                    setRequestProperty("Authorization", "Bearer $token")
                }
                val code = msConn.responseCode
                if (code in 200..299) {
                    val body = msConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val obj = JSONObject(body)
                    val arr = obj.optJSONArray("items")
                    if (arr != null && arr.length() > 0) {
                        // Process oldest -> newest so every unseen file auto-saves locally
                        for (i in (arr.length() - 1) downTo 0) {
                            val item = arr.optJSONObject(i) ?: continue
                            handleIncomingMobileFile(baseUrl, token, item, forceDownload = false)
                        }
                    }
                    break
                }
                if (code == 401 || code == 403) break
            } catch (_: Exception) {
            } finally {
                msConn?.disconnect()
            }
        }
    }

    private fun handleIncomingMobileFile(
        baseUrl: String,
        token: String,
        item: JSONObject,
        forceDownload: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        if (!forceDownload && !ClipboardSyncClient.isMobileShareEnabled(this)) {
            try { onComplete?.invoke() } catch (_: Throwable) {}
            return
        }
        val transferId = item.optString("transfer_id", item.optString("id", "")).trim()
        if (transferId.isEmpty()) {
            try { onComplete?.invoke() } catch (_: Throwable) {}
            return
        }
        if (!forceDownload && ClipboardSyncClient.hasSeenMobileFileId(this, transferId)) {
            try { onComplete?.invoke() } catch (_: Throwable) {}
            return
        }
        val fileName = item.optString("filename", "shared_file").trim().ifEmpty { "shared_file" }
        val originalName = item.optString("original_name", fileName).trim().ifEmpty { fileName }
        val isFolderArchive = item.optBoolean("is_folder_archive", false)
        val mimeType = item.optString("mime_type", "application/octet-stream").trim().ifEmpty { "application/octet-stream" }
        val devName = item.optString("device_name", "Desktop").trim().ifEmpty { "Desktop" }
        val declaredSize = item.optLong("size_bytes", -1L)
        val rawDlUrl = item.optString("download_url", "").trim()
        val resolvedDlUrl = when {
            rawDlUrl.startsWith("http://") || rawDlUrl.startsWith("https://") -> rawDlUrl
            rawDlUrl.startsWith("/") -> "${baseUrl.trimEnd('/')}$rawDlUrl"
            else -> "${baseUrl.trimEnd('/')}/api/v1/mobile-share/download/$transferId"
        }
        if (!forceDownload) {
            ClipboardSyncClient.setLastMobileFileId(this, transferId)
        }

        val appCtx = applicationContext
        Thread {
            val nm = appCtx.getSystemService(NotificationManager::class.java)
            val folderLabel = ClipboardSyncClient.getMobileShareFolderLabel(appCtx)
            val treeUriStr = ClipboardSyncClient.getMobileShareFolderUri(appCtx)
            val wantAutoExtract = isFolderArchive && ClipboardSyncClient.isMobileShareAutoExtractEnabled(appCtx)
            val notifBuilder = NotificationCompat.Builder(appCtx, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Receiving from $devName")
                .setContentText(originalName)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, 0, declaredSize <= 0L)
            nm?.notify(NOTIFICATION_ID_MOBILE_SHARE, notifBuilder.build())

            var conn: HttpURLConnection? = null
            var savedUri: Uri? = null
            var pendingMediaUri: Uri? = null
            var tempZipFile: java.io.File? = null
            try {
                if (!isSameOrigin(resolvedDlUrl, baseUrl)) {
                    throw SecurityException("Refusing cross-origin mobile share download")
                }
                conn = (URL(resolvedDlUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 180000
                    instanceFollowRedirects = false
                    setRequestProperty("Authorization", "Bearer $token")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw java.io.IOException("HTTP $code")
                }
                val totalBytes = if (conn.contentLengthLong > 0L) conn.contentLengthLong else declaredSize

                if (wantAutoExtract) {
                    val zFile = java.io.File.createTempFile("myserver_mobshare_", ".zip", appCtx.cacheDir)
                    tempZipFile = zFile
                    var downloaded = 0L
                    var lastUpdateMs = 0L
                    conn.inputStream.use { inp ->
                        java.io.FileOutputStream(zFile).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                downloaded += n.toLong()
                                val now = System.currentTimeMillis()
                                if (now - lastUpdateMs >= 250L) {
                                    lastUpdateMs = now
                                    val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99) else 0
                                    notifBuilder.setProgress(100, pct, totalBytes <= 0L)
                                        .setContentText("$originalName ($pct%)")
                                    nm?.notify(NOTIFICATION_ID_MOBILE_SHARE, notifBuilder.build())
                                }
                            }
                        }
                    }

                    notifBuilder.setProgress(0, 0, true).setContentText("Extracting $originalName...")
                    nm?.notify(NOTIFICATION_ID_MOBILE_SHARE, notifBuilder.build())

                    val extractedOk = try {
                        if (treeUriStr.isNotEmpty()) {
                            extractZipToSafTree(appCtx, zFile, Uri.parse(treeUriStr), originalName) > 0
                        } else {
                            @Suppress("DEPRECATION")
                            val dlRoot = java.io.File(
                                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                                "My-Server"
                            )
                            extractZipToLocalDir(zFile, dlRoot) > 0
                        }
                    } catch (_: Exception) {
                        false
                    }

                    if (extractedOk) {
                        val doneNotif = NotificationCompat.Builder(appCtx, ALERT_CHANNEL_ID)
                            .setSmallIcon(android.R.drawable.stat_sys_download_done)
                            .setContentTitle("Extracted to $folderLabel")
                            .setContentText(originalName)
                            .setOngoing(false)
                            .setAutoCancel(true)
                            .setProgress(0, 0, false)
                            .build()
                        nm?.notify(NOTIFICATION_ID_MOBILE_SHARE, doneNotif)
                        ClipboardSyncClient.logDebug("MOBSHARE", "extracted folder=$originalName bytes=$downloaded dir=$folderLabel")
                        return@Thread
                    }
                    // Fallback: save raw zip if extraction failed
                }

                val outStream: java.io.OutputStream
                if (treeUriStr.isNotEmpty()) {
                    val treeUri = Uri.parse(treeUriStr)
                    val docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri)
                    val parentDocUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val created = android.provider.DocumentsContract.createDocument(
                        appCtx.contentResolver,
                        parentDocUri,
                        mimeType,
                        fileName
                    ) ?: throw java.io.IOException("Could not create file in $folderLabel")
                    savedUri = created
                    outStream = appCtx.contentResolver.openOutputStream(created, "w")
                        ?: throw java.io.IOException("Could not open output stream")
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, mimeType)
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/My-Server")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val itemUri = appCtx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw java.io.IOException("Could not insert into Downloads/My-Server")
                    pendingMediaUri = itemUri
                    savedUri = itemUri
                    outStream = appCtx.contentResolver.openOutputStream(itemUri, "w")
                        ?: throw java.io.IOException("Could not open Downloads stream")
                } else {
                    @Suppress("DEPRECATION")
                    val dir = java.io.File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "My-Server"
                    )
                    if (!dir.exists()) dir.mkdirs()
                    val target = java.io.File(dir, fileName)
                    savedUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.myserverfileprovider", target)
                    } else {
                        Uri.fromFile(target)
                    }
                    outStream = java.io.FileOutputStream(target)
                }

                var downloaded = 0L
                var lastUpdateMs = 0L
                val cachedZip = tempZipFile
                val sourceStream: java.io.InputStream = if (cachedZip != null && cachedZip.isFile) {
                    java.io.FileInputStream(cachedZip)
                } else {
                    conn.inputStream
                }
                sourceStream.use { inp ->
                    outStream.use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            downloaded += n.toLong()
                            val now = System.currentTimeMillis()
                            if (now - lastUpdateMs >= 250L) {
                                lastUpdateMs = now
                                val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99) else 0
                                notifBuilder.setProgress(100, pct, totalBytes <= 0L)
                                    .setContentText("$fileName ($pct%)")
                                nm?.notify(NOTIFICATION_ID_MOBILE_SHARE, notifBuilder.build())
                            }
                        }
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pendingMediaUri != null) {
                    val doneVals = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    appCtx.contentResolver.update(pendingMediaUri, doneVals, null, null)
                }

                val openIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(savedUri, mimeType)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val tapPending = PendingIntent.getActivity(
                    appCtx,
                    NOTIFICATION_ID_MOBILE_SHARE,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val doneNotif = NotificationCompat.Builder(appCtx, ALERT_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Saved to $folderLabel")
                    .setContentText(fileName)
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setProgress(0, 0, false)
                    .setContentIntent(tapPending)
                    .build()
                nm?.notify(NOTIFICATION_ID_MOBILE_SHARE, doneNotif)
                ClipboardSyncClient.logDebug("MOBSHARE", "saved file=$fileName bytes=$downloaded dir=$folderLabel")
            } catch (exc: Exception) {
                if (pendingMediaUri != null) {
                    try { appCtx.contentResolver.delete(pendingMediaUri, null, null) } catch (_: Exception) {}
                }
                val errNotif = NotificationCompat.Builder(appCtx, ALERT_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle("Share to Mobile failed")
                    .setContentText("$fileName: ${exc.message ?: "Error"}")
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setProgress(0, 0, false)
                    .build()
                nm?.notify(NOTIFICATION_ID_MOBILE_SHARE, errNotif)
                ClipboardSyncClient.logDebug("MOBSHARE", "error file=$fileName err=${exc.message}")
            } finally {
                try { tempZipFile?.delete() } catch (_: Exception) {}
                conn?.disconnect()
                try { onComplete?.invoke() } catch (_: Throwable) {}
            }
        }.apply {
            isDaemon = true
            name = "myserver-mobile-share-dl"
            start()
        }
    }

    @Synchronized
    private fun handleIncomingItem(baseUrl: String, token: String, item: JSONObject) {
        if (ClipboardSyncClient.isSyncPaused(this) || ClipboardSyncClient.isProtectedAppActive()) return
        val id = item.optString("id", "")
        val dev = item.optString("device_name", "")
        val remoteDeviceId = item.optString("device_id", "")
        val remoteHash = item.optString("content_hash", "")
        val kind = item.optString("kind", "")
        if (id.isEmpty() || id == lastClipId) return

        val selfDeviceId = ClipboardSyncClient.getDeviceId(this)
        if (remoteDeviceId.isNotEmpty()) {
            if (remoteDeviceId == selfDeviceId) return
        } else if (dev.equals("Android", ignoreCase = true)) {
            return
        }

        if (lastClipId.isEmpty()) {
            val createdAt = item.optLong("created_at", 0L)
            if (createdAt > 0L && createdAt < serviceStartSec - 5L) {
                lastClipId = id
                ClipboardSyncClient.setLastClipId(this, id)
                return
            }
        }

        lastClipId = id
        ClipboardSyncClient.setLastClipId(this, id)

        if (kind == "text") {
            if (!ClipboardSyncClient.isReceiveTextEnabled(this)) return
            if (remoteHash.isNotEmpty() && remoteHash == ClipboardSyncClient.getLastSentTextHash(this)) return
            val text = item.optString("text", "")
            if (text.isNotEmpty() && !text.startsWith("content://")) {
                ClipboardSyncClient.setLastReceivedText(this, text)
                ClipboardSyncClient.markRemoteWriteNow(this)
                Handler(Looper.getMainLooper()).post {
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("My-Server", text))
                    } catch (_: Exception) {
                    }
                }
            }
        } else if (kind == "image") {
            if (!ClipboardSyncClient.isReceiveImageEnabled(this)) return
            if (remoteHash.isNotEmpty() && remoteHash == ClipboardSyncClient.getLastSentImageHash(this)) return
            val imageUrl = item.optString("image_url", "")
            val filename = item.optString("filename", "received_${System.currentTimeMillis()}.png")
            val mime = item.optString("mime_type", "image/png")
            if (imageUrl.isNotEmpty()) {
                downloadAndSaveRemoteImage(baseUrl, token, imageUrl, filename, mime)
            }
        }
    }

    private fun downloadAndSaveRemoteImage(
        baseUrl: String,
        token: String,
        imageUrl: String,
        filename: String,
        mime: String
    ) {
        var conn: HttpURLConnection? = null
        var savedUri: Uri? = null
        var committed = false
        try {
            val fullUrl = when {
                imageUrl.startsWith("http://") || imageUrl.startsWith("https://") -> imageUrl
                imageUrl.startsWith("/") && !imageUrl.startsWith("//") -> "${baseUrl.trimEnd('/')}$imageUrl"
                else -> "${baseUrl.trimEnd('/')}/${imageUrl.trimStart('/')}"
            }
            if (!isSameOrigin(fullUrl, baseUrl)) return
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 25000
                instanceFollowRedirects = false
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (conn.responseCode !in 200..299) return

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/MyServer")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            savedUri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return

            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            var totalBytes = 0L
            var exceeded = false
            conn.inputStream.use { inp ->
                contentResolver.openOutputStream(savedUri)?.use { out ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        totalBytes += n
                        if (totalBytes > MAX_IMAGE_BYTES.toLong()) {
                            exceeded = true
                            break
                        }
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                    out.flush()
                } ?: return
            }

            if (exceeded || totalBytes <= 0L) {
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                contentResolver.update(savedUri, done, null, null)
            }
            committed = true

            val digest = md.digest().joinToString("") { "%02x".format(it) }
            ClipboardSyncClient.setLastReceivedImageHash(this, digest)
            ClipboardSyncClient.recordOwnedReceivedImage(this, savedUri.toString(), filename)
            ClipboardSyncClient.pruneExpiredOwnedImages(this)
            ClipboardSyncClient.markRemoteWriteNow(this)
            showReceivedImageNotification(savedUri)
        } catch (_: Exception) {
        } finally {
            conn?.disconnect()
            if (!committed && savedUri != null) {
                try { contentResolver.delete(savedUri, null, null) } catch (_: Exception) {}
            }
        }
    }

    private fun decodeSafeNotificationThumbnail(savedUri: Uri, maxDim: Int = 512): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(savedUri)?.use { inp ->
                BitmapFactory.decodeStream(inp, null, bounds)
            }
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null

            var sample = 1
            while ((w / sample) > maxDim || (h / sample) > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = contentResolver.openInputStream(savedUri)?.use { inp ->
                BitmapFactory.decodeStream(inp, null, opts)
            } ?: return null
            if (decoded.width <= maxDim && decoded.height <= maxDim) {
                decoded
            } else {
                val ratio = minOf(maxDim.toFloat() / decoded.width, maxDim.toFloat() / decoded.height)
                val tw = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val th = (decoded.height * ratio).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, tw, th, true)
                if (scaled !== decoded) decoded.recycle()
                scaled
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun showReceivedImageNotification(savedUri: Uri) {
        var thumb: Bitmap? = null
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(savedUri, "image/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pending = PendingIntent.getActivity(
                this,
                3,
                viewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            thumb = decodeSafeNotificationThumbnail(savedUri, 512)
            val builder = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setContentTitle("Image received")
                .setContentText("Saved to Pictures/My-Server")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setAutoCancel(true)
                .setContentIntent(pending)
            if (thumb != null) {
                builder.setStyle(
                    NotificationCompat.BigPictureStyle()
                        .bigPicture(thumb)
                        .bigLargeIcon(null as Bitmap?)
                )
            }
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID_IMAGE, builder.build())
        } catch (_: Exception) {
        } finally {
            try { thumb?.recycle() } catch (_: Exception) {}
        }
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Clipboard Sync",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background clipboard and screenshot sync"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)

            val alertCh = NotificationChannel(
                ALERT_CHANNEL_ID,
                "Clipboard Alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifications for received screenshots and paused clipboard access"
            }
            nm.createNotificationChannel(alertCh)
        }
    }

    private fun buildNotification(): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = ClipboardSyncClient.buildServiceActionPendingIntent(
            this,
            2,
            ACTION_STOP
        )

        if (ClipboardSyncClient.isSyncPaused(this)) {
            val resumePending = ClipboardSyncClient.buildServiceActionPendingIntent(
                this,
                4,
                ACTION_RESUME_SYNC
            )
            val a11yPending = if (PrivilegedBridge.hasWriteSecureSettings(this)) {
                ClipboardSyncClient.buildServiceActionPendingIntent(
                    this,
                    5,
                    ACTION_REENABLE_ACCESS
                )
            } else {
                PendingIntent.getActivity(
                    this,
                    5,
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            return NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Clipboard Sync paused")
                .setContentText("Sync and background copy are paused")
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setOngoing(true)
                .setContentIntent(openPending)
                .addAction(0, "Resume", resumePending)
                .addAction(0, "Enable access", a11yPending)
                .addAction(0, "Stop", stopPending)
                .build()
        }

        val sendPending = PendingIntent.getActivity(
            this,
            1,
            Intent(this, ClipboardSilentReadActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pausePending = ClipboardSyncClient.buildServiceActionPendingIntent(
            this,
            6,
            ACTION_PAUSE_ACCESS
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Clipboard Sync")
            .setContentText("Syncing across devices")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "Send", sendPending)
            .addAction(0, "Pause access", pausePending)
            .addAction(0, "Stop", stopPending)
            .build()
    }
}
