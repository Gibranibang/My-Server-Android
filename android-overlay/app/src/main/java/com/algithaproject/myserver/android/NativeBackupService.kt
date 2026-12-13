package com.algithaproject.myserver.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Native Background Backup Engine for MyServer Android.
 *
 * Uses the native MyServer Backend backup protocol (/api/v1/tasks,
 * /api/v1/backup/check-hashes, init-upload, upload-chunk, commit-file)
 * with chunked streaming (2 MB), SHA-256 deduplication, resume support,
 * Wi-Fi / charging constraints, and raw byte + timestamp preservation so
 * EXIF DateTimeOriginal and GPS coordinates remain intact for Gallery.
 */
class NativeBackupService : Service() {

    companion object {
        const val ACTION_START_NOW = "com.algithaproject.myserver.BACKUP_START_NOW"
        const val ACTION_PAUSE = "com.algithaproject.myserver.BACKUP_PAUSE"
        const val ACTION_RESUME = "com.algithaproject.myserver.BACKUP_RESUME"
        const val ACTION_STOP = "com.algithaproject.myserver.BACKUP_STOP"
        const val ACTION_SYNC_SCHEDULE = "com.algithaproject.myserver.BACKUP_SYNC_SCHEDULE"

        private const val CHANNEL_ID = "myserver_native_backup"
        private const val NOTIF_ID = 4902
        private const val PREFS_NAME = "myserver_native_backup_prefs"
        private const val CHUNK_SIZE_BYTES = 2 * 1024 * 1024 // 2 MB
        private const val HASH_BATCH_SIZE = 50
        private const val MAX_LOG_LINES = 40

        private val VIDEO_EXTS = setOf("mp4", "mov", "m4v", "mkv", "avi", "webm", "3gp")
        private val SKIP_NAMES = setOf(".thumbnails", ".nomedia", ".ds_store", "thumbs.db")

        private val statusLock = Any()
        private var currentState = "idle" // idle, scanning, hashing, uploading, paused, waiting_wifi, waiting_charging, completed, error
        private var currentFile = ""
        private var filesScanned = 0
        private var filesTotal = 0
        private var filesUploaded = 0
        private var filesSkipped = 0
        private var filesFailed = 0
        private var bytesUploaded = AtomicLong(0L)
        private var bytesTotal = AtomicLong(0L)
        private var speedBps = AtomicLong(0L)
        private var lastError = ""
        private var lastRunAt = 0L
        private var lastSuccessAt = 0L
        private val logsQueue = ArrayDeque<String>(MAX_LOG_LINES)

        private val pauseRequested = AtomicBoolean(false)
        private val stopRequested = AtomicBoolean(false)
        private val runActive = AtomicBoolean(false)
        private val cachedLocalFoldersJson = AtomicReference<String>("[]")
        private val localScanExecutor = Executors.newSingleThreadExecutor()

        fun getOrCreateDeviceId(ctx: Context): String {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = prefs.getString("deviceId", "")?.trim().orEmpty()
            if (existing.isNotEmpty()) return existing
            val generated = "and_" + UUID.randomUUID().toString().replace("-", "").take(16)
            prefs.edit().putString("deviceId", generated).apply()
            return generated
        }

        private fun defaultTargetFolder(): String {
            val rawModel = (Build.MODEL ?: "Android").trim()
                .replace(Regex("[\\\\/:*?\"<>|]+"), "-")
                .replace(Regex("\\s+"), "-")
                .trim('-')
                .ifEmpty { "Android" }
            return "Backups/$rawModel"
        }

        private fun defaultSourceFoldersJson(): String {
            val arr = JSONArray()
            val extRoot = Environment.getExternalStorageDirectory()
            val camDir = File(extRoot, "DCIM/Camera")
            if (camDir.exists() && camDir.isDirectory) {
                arr.put(camDir.absolutePath)
            } else {
                val dcim = File(extRoot, "DCIM")
                arr.put(dcim.absolutePath)
            }
            return arr.toString()
        }

        fun getConfigJson(ctx: Context): JSONObject {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val deviceId = getOrCreateDeviceId(ctx)
            val rawSources = prefs.getString("sourceFolders", "")?.trim().orEmpty()
            val sourcesArr = try {
                if (rawSources.isNotEmpty()) JSONArray(rawSources) else JSONArray(defaultSourceFoldersJson())
            } catch (_: Exception) {
                JSONArray(defaultSourceFoldersJson())
            }
            val obj = JSONObject()
            obj.put("enabled", prefs.getBoolean("enabled", false))
            obj.put("intervalMinutes", prefs.getInt("intervalMinutes", 60))
            obj.put("wifiOnly", prefs.getBoolean("wifiOnly", true))
            obj.put("chargingOnly", prefs.getBoolean("chargingOnly", false))
            obj.put("preserveStructure", prefs.getBoolean("preserveStructure", true))
            obj.put("includeVideos", prefs.getBoolean("includeVideos", true))
            obj.put("targetFolder", prefs.getString("targetFolder", defaultTargetFolder()) ?: defaultTargetFolder())
            obj.put("sourceFolders", sourcesArr)
            obj.put("deviceId", deviceId)
            obj.put("serverUrl", prefs.getString("serverUrl", "") ?: "")
            obj.put("fallbackServerUrl", prefs.getString("fallbackServerUrl", "") ?: "")
            obj.put("hasAuthToken", !prefs.getString("authToken", "").isNullOrBlank())
            obj.put("lastRunAt", prefs.getLong("lastRunAt", 0L))
            obj.put("lastSuccessAt", prefs.getLong("lastSuccessAt", 0L))
            return obj
        }

        fun saveConfigJson(ctx: Context, jsonStr: String): JSONObject {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val incoming = JSONObject(jsonStr)
            val ed = prefs.edit()
            if (incoming.has("enabled")) ed.putBoolean("enabled", incoming.optBoolean("enabled", false))
            if (incoming.has("intervalMinutes")) {
                val iv = incoming.optInt("intervalMinutes", 60).coerceIn(15, 1440)
                ed.putInt("intervalMinutes", iv)
            }
            if (incoming.has("wifiOnly")) ed.putBoolean("wifiOnly", incoming.optBoolean("wifiOnly", true))
            if (incoming.has("chargingOnly")) ed.putBoolean("chargingOnly", incoming.optBoolean("chargingOnly", false))
            if (incoming.has("preserveStructure")) ed.putBoolean("preserveStructure", incoming.optBoolean("preserveStructure", true))
            if (incoming.has("includeVideos")) ed.putBoolean("includeVideos", incoming.optBoolean("includeVideos", true))
            if (incoming.has("targetFolder")) {
                val tf = incoming.optString("targetFolder", "").trim().trim('/', '\\')
                ed.putString("targetFolder", tf.ifEmpty { defaultTargetFolder() })
            }
            if (incoming.has("sourceFolders")) {
                val arr = incoming.optJSONArray("sourceFolders") ?: JSONArray()
                val clean = JSONArray()
                val seen = LinkedHashSet<String>()
                for (i in 0 until arr.length()) {
                    val p = arr.optString(i, "").trim()
                    if (p.isNotEmpty() && !seen.contains(p)) {
                        seen.add(p)
                        clean.put(p)
                    }
                }
                ed.putString("sourceFolders", clean.toString())
            }
            if (incoming.has("serverUrl")) {
                val su = incoming.optString("serverUrl", "").trim().trimEnd('/')
                if (su.startsWith("http://") || su.startsWith("https://")) {
                    ed.putString("serverUrl", su)
                }
            }
            if (incoming.has("fallbackServerUrl")) {
                val fu = incoming.optString("fallbackServerUrl", "").trim().trimEnd('/')
                ed.putString("fallbackServerUrl", if (fu.startsWith("http://") || fu.startsWith("https://")) fu else "")
            }
            if (incoming.has("authToken")) {
                val tok = incoming.optString("authToken", "").trim()
                if (tok.isNotEmpty()) ed.putString("authToken", tok)
            }
            ed.apply()
            return getConfigJson(ctx)
        }

        fun syncAuthContext(ctx: Context, serverUrl: String, fallbackUrl: String, authToken: String) {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val ed = prefs.edit()
            val cleanPrimary = serverUrl.trim().trimEnd('/')
            val cleanFallback = fallbackUrl.trim().trimEnd('/')
            val cleanTok = authToken.trim()
            if (cleanPrimary.startsWith("http://") || cleanPrimary.startsWith("https://")) {
                ed.putString("serverUrl", cleanPrimary)
            }
            if (cleanFallback.startsWith("http://") || cleanFallback.startsWith("https://")) {
                ed.putString("fallbackServerUrl", cleanFallback)
            } else {
                ed.putString("fallbackServerUrl", "")
            }
            if (cleanTok.isNotEmpty()) {
                ed.putString("authToken", cleanTok)
            }
            ed.apply()
        }

        private fun appendLog(line: String) {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            synchronized(statusLock) {
                if (logsQueue.size >= MAX_LOG_LINES) logsQueue.removeFirst()
                logsQueue.addLast("$ts $line")
            }
        }

        fun getStatusJson(ctx: Context): JSONObject {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            synchronized(statusLock) {
                val totalB = bytesTotal.get()
                val upB = bytesUploaded.get()
                val pct = if (totalB > 0L) ((upB * 100L) / totalB).toInt().coerceIn(0, 100)
                else if (filesTotal > 0) (((filesUploaded + filesSkipped) * 100) / filesTotal).coerceIn(0, 100)
                else if (currentState == "completed") 100 else 0

                val arr = JSONArray()
                for (l in logsQueue) arr.put(l)

                return JSONObject().apply {
                    put("state", currentState)
                    put("running", runActive.get())
                    put("paused", pauseRequested.get())
                    put("currentFile", currentFile)
                    put("progressPct", pct)
                    put("filesScanned", filesScanned)
                    put("filesTotal", filesTotal)
                    put("filesUploaded", filesUploaded)
                    put("filesSkipped", filesSkipped)
                    put("filesFailed", filesFailed)
                    put("bytesUploaded", upB)
                    put("bytesTotal", totalB)
                    put("speedBps", speedBps.get())
                    put("lastError", lastError)
                    put("lastRunAt", if (lastRunAt > 0L) lastRunAt else prefs.getLong("lastRunAt", 0L))
                    put("lastSuccessAt", if (lastSuccessAt > 0L) lastSuccessAt else prefs.getLong("lastSuccessAt", 0L))
                    put("logs", arr)
                }
            }
        }

        fun listLocalFolders(): JSONArray {
            val extRoot = Environment.getExternalStorageDirectory()
            val candidates = listOf(
                File(extRoot, "DCIM/Camera") to "Camera (DCIM)",
                File(extRoot, "DCIM/Screenshots") to "Screenshots (DCIM)",
                File(extRoot, "Pictures/Screenshots") to "Screenshots (Pictures)",
                File(extRoot, "Pictures") to "Pictures",
                File(extRoot, "Movies") to "Movies",
                File(extRoot, "Download") to "Downloads",
                File(extRoot, "Documents") to "Documents",
                File(extRoot, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images") to "WhatsApp Images",
                File(extRoot, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video") to "WhatsApp Video",
                File(extRoot, "WhatsApp/Media/WhatsApp Images") to "WhatsApp Images (Legacy)",
                File(extRoot, "WhatsApp/Media/WhatsApp Documents") to "WhatsApp Documents"
            )
            val result = JSONArray()
            val seenPaths = HashSet<String>()
            for ((dir, label) in candidates) {
                val abs = dir.absolutePath
                if (seenPaths.contains(abs) || !dir.exists() || !dir.isDirectory) continue
                seenPaths.add(abs)
                var count = 0
                var sizeBytes = 0L
                try {
                    val children = dir.listFiles()
                    if (children != null) {
                        for (c in children) {
                            if (c.isFile && !isIgnoredFileName(c.name) && c.length() > 0L) {
                                count++
                                sizeBytes += c.length()
                            }
                        }
                    }
                } catch (_: Exception) {
                }
                result.put(JSONObject().apply {
                    put("path", abs)
                    put("name", label)
                    put("fileCount", count)
                    put("totalBytes", sizeBytes)
                })
            }
            cachedLocalFoldersJson.set(result.toString())
            return result
        }

        fun getCachedLocalFoldersJson(): String {
            return cachedLocalFoldersJson.get()
        }

        fun refreshLocalFoldersAsync(onDone: (String) -> Unit) {
            localScanExecutor.execute {
                try {
                    val jsonStr = listLocalFolders().toString()
                    onDone(jsonStr)
                } catch (_: Exception) {
                    onDone(cachedLocalFoldersJson.get())
                }
            }
        }

        private fun isIgnoredFileName(name: String): Boolean {
            val lower = name.lowercase(Locale.ROOT)
            if (lower.startsWith(".trashed") || lower.startsWith(".pending") || lower.startsWith(".tmp")) return true
            if (SKIP_NAMES.contains(lower)) return true
            return lower.endsWith(".tmp") || lower.endsWith(".part")
        }
    }

    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val progressExecutor = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var scheduledFuture: ScheduledFuture<*>? = null
    private val notifMgr by lazy { getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }
    private val activeRouteRef = AtomicReference<String>("")
    @Volatile private var lastProgressSentAt: Long = 0L
    @Volatile private var livePrimaryUrl: String = ""
    @Volatile private var liveFallbackUrl: String = ""
    @Volatile private var liveToken: String = ""
    @Volatile private var liveDeviceId: String = ""
    @Volatile private var liveTaskId: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onDestroy() {
        stopRequested.set(true)
        pauseRequested.set(false)
        try {
            scheduledFuture?.cancel(false)
        } catch (_: Exception) {
        }
        try {
            scheduler.shutdownNow()
            workerExecutor.shutdownNow()
            progressExecutor.shutdownNow()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_SYNC_SCHEDULE
        when (action) {
            ACTION_PAUSE -> {
                pauseRequested.set(true)
                synchronized(statusLock) {
                    if (runActive.get()) currentState = "paused"
                }
                appendLog("Backup paused by user")
                updateNotification("Backup paused", currentFile, true)
                reportLiveProgressAsync(force = true)
                return START_STICKY
            }
            ACTION_RESUME -> {
                pauseRequested.set(false)
                appendLog("Resuming backup...")
                if (runActive.get()) {
                    synchronized(statusLock) { currentState = "uploading" }
                    updateNotification("Resuming backup...", currentFile, false)
                    reportLiveProgressAsync(force = true)
                } else {
                    triggerBackupRun(manual = true)
                }
                return START_STICKY
            }
            ACTION_STOP -> {
                stopRequested.set(true)
                pauseRequested.set(false)
                appendLog("Backup stop requested")
                synchronized(statusLock) {
                    if (!runActive.get()) currentState = "idle"
                }
                reportLiveProgressAsync(force = true, overrideState = "idle")
                stopForegroundSafe()
                return START_NOT_STICKY
            }
            ACTION_START_NOW -> {
                stopRequested.set(false)
                pauseRequested.set(false)
                startForegroundCompat("Preparing native backup...", 0, 0)
                triggerBackupRun(manual = true)
                reschedulePeriodicIfEnabled()
                return START_STICKY
            }
            ACTION_SYNC_SCHEDULE -> {
                reschedulePeriodicIfEnabled()
                if (!getConfigJson(this).optBoolean("enabled", false) && !runActive.get()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "MyServer Native Backup",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background media and file backup progress"
                setShowBadge(false)
            }
            notifMgr.createNotificationChannel(ch)
        }
    }

    private fun startForegroundCompat(text: String, progress: Int, max: Int) {
        val notif = buildNotification("MyServer Backup", text, progress, max, pauseRequested.get())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun stopForegroundSafe() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(title: String, text: String, progress: Int, max: Int, isPaused: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val openPi = PendingIntent.getActivity(this, 10, openIntent, piFlags)

        val toggleIntent = Intent(this, NativeBackupService::class.java).apply {
            action = if (isPaused) ACTION_RESUME else ACTION_PAUSE
        }
        val togglePi = PendingIntent.getService(this, 11, toggleIntent, piFlags)

        val stopIntent = Intent(this, NativeBackupService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(this, 12, stopIntent, piFlags)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(runActive.get())
            .setOnlyAlertOnce(true)
            .addAction(0, if (isPaused) "Resume" else "Pause", togglePi)
            .addAction(0, "Stop", stopPi)

        if (max > 0) {
            builder.setProgress(max, progress.coerceIn(0, max), false)
        } else if (runActive.get() && !isPaused) {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun updateNotification(title: String, text: String, isPaused: Boolean, progress: Int = 0, max: Int = 0) {
        try {
            notifMgr.notify(NOTIF_ID, buildNotification(title, text, progress, max, isPaused))
        } catch (_: Exception) {
        }
    }

    private fun reschedulePeriodicIfEnabled() {
        try {
            scheduledFuture?.cancel(false)
            scheduledFuture = null
        } catch (_: Exception) {
        }
        val cfg = getConfigJson(this)
        if (!cfg.optBoolean("enabled", false)) return
        val intervalMin = cfg.optInt("intervalMinutes", 60).coerceIn(15, 1440).toLong()
        scheduledFuture = scheduler.scheduleAtFixedRate({
            val latest = getConfigJson(this)
            if (latest.optBoolean("enabled", false) && !runActive.get()) {
                triggerBackupRun(manual = false)
            }
        }, intervalMin, intervalMin, TimeUnit.MINUTES)
    }

    private fun triggerBackupRun(manual: Boolean) {
        if (!runActive.compareAndSet(false, true)) return
        workerExecutor.execute {
            try {
                executeBackupCycle(manual)
            } finally {
                runActive.set(false)
                if (!getConfigJson(this).optBoolean("enabled", false)) {
                    stopForegroundSafe()
                }
            }
        }
    }

    private fun isOnWifi(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val net = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(net) ?: return false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo
                @Suppress("DEPRECATION")
                info != null && info.isConnected && info.type == ConnectivityManager.TYPE_WIFI
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isCharging(): Boolean {
        return try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
            plugged == BatteryManager.BATTERY_PLUGGED_AC ||
                plugged == BatteryManager.BATTERY_PLUGGED_USB ||
                plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS
        } catch (_: Exception) {
            false
        }
    }

    private data class ScanItem(
        val file: File,
        val relativePath: String,
        val fileSize: Long,
        val mtimeSec: Long,
        var sha256: String = ""
    )

    private fun executeBackupCycle(manual: Boolean) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cfg = getConfigJson(this)
        val serverUrl = cfg.optString("serverUrl", "").trim().trimEnd('/')
        val fallbackUrl = cfg.optString("fallbackServerUrl", "").trim().trimEnd('/')
        val token = prefs.getString("authToken", "")?.trim().orEmpty()

        if (serverUrl.isEmpty() || token.isEmpty()) {
            synchronized(statusLock) {
                currentState = "error"
                lastError = "Sign in to a MyServer backend first."
            }
            appendLog("Skipped: missing server URL or session token")
            return
        }

        if (cfg.optBoolean("wifiOnly", true) && !isOnWifi()) {
            synchronized(statusLock) {
                currentState = "waiting_wifi"
                lastError = "Waiting for Wi-Fi connection (Wi-Fi only enabled)."
            }
            appendLog("Waiting for Wi-Fi network...")
            if (manual) updateNotification("MyServer Backup", "Waiting for Wi-Fi...", false)
            return
        }

        if (cfg.optBoolean("chargingOnly", false) && !isCharging()) {
            synchronized(statusLock) {
                currentState = "waiting_charging"
                lastError = "Waiting for device charger (Charging only enabled)."
            }
            appendLog("Waiting for charger...")
            if (manual) updateNotification("MyServer Backup", "Waiting for charger...", false)
            return
        }

        val sourcesArr = cfg.optJSONArray("sourceFolders") ?: JSONArray()
        val sourceDirs = mutableListOf<File>()
        for (i in 0 until sourcesArr.length()) {
            val p = sourcesArr.optString(i, "").trim()
            if (p.isNotEmpty()) {
                val f = File(p)
                if (f.exists() && f.isDirectory) sourceDirs.add(f)
            }
        }
        if (sourceDirs.isEmpty()) {
            synchronized(statusLock) {
                currentState = "error"
                lastError = "Select at least one valid phone folder."
            }
            appendLog("Error: no readable source folders configured")
            return
        }

        val nowMs = System.currentTimeMillis()
        lastRunAt = nowMs
        prefs.edit().putLong("lastRunAt", nowMs).apply()

        synchronized(statusLock) {
            currentState = "scanning"
            currentFile = ""
            filesScanned = 0
            filesTotal = 0
            filesUploaded = 0
            filesSkipped = 0
            filesFailed = 0
            bytesUploaded.set(0L)
            bytesTotal.set(0L)
            speedBps.set(0L)
            lastError = ""
        }
        startForegroundCompat("Scanning selected folders...", 0, 0)
        appendLog("Starting scan across ${sourceDirs.size} folder(s)")

        val initialRoute = resolveReachableBase(serverUrl, fallbackUrl, token)
        activeRouteRef.set(initialRoute)
        appendLog("Using route: $initialRoute")

        val preserveStructure = cfg.optBoolean("preserveStructure", true)
        val includeVideos = cfg.optBoolean("includeVideos", true)
        val targetFolder = cfg.optString("targetFolder", defaultTargetFolder()).ifEmpty { defaultTargetFolder() }
        val deviceId = cfg.optString("deviceId", getOrCreateDeviceId(this))
        val taskId = "android_backup_" + deviceId.replace(Regex("[^A-Za-z0-9_-]"), "").take(16)
        livePrimaryUrl = serverUrl
        liveFallbackUrl = fallbackUrl
        liveToken = token
        liveDeviceId = deviceId
        liveTaskId = taskId
        reportLiveProgress(force = true)

        val scanned = scanLocalFiles(sourceDirs, preserveStructure, includeVideos)
        if (stopRequested.get()) {
            synchronized(statusLock) { currentState = "idle" }
            reportLiveProgress(force = true, overrideState = "idle")
            return
        }

        synchronized(statusLock) {
            filesTotal = scanned.size
            bytesTotal.set(scanned.sumOf { it.fileSize })
        }
        appendLog("Found ${scanned.size} file(s) to verify")
        if (scanned.isEmpty()) {
            markRunComplete(prefs)
            return
        }

        val canonicalDeviceId = try {
            registerDeviceAndTask(serverUrl, fallbackUrl, token, deviceId, taskId, targetFolder)
        } catch (e: Exception) {
            synchronized(statusLock) {
                currentState = "error"
                lastError = e.message ?: "Failed to register backup task on server"
            }
            appendLog("Task setup failed: ${e.message}")
            reportLiveProgress(force = true)
            return
        }
        liveDeviceId = canonicalDeviceId
        reportLiveProgress(force = true)

        // Hash & deduplicate in batches so progress stays responsive
        val uploadQueue = mutableListOf<ScanItem>()
        synchronized(statusLock) { currentState = "hashing" }
        var idx = 0
        while (idx < scanned.size) {
            if (stopRequested.get()) {
                synchronized(statusLock) { currentState = "idle" }
                reportLiveProgress(force = true, overrideState = "idle")
                return
            }
            waitWhilePaused()
            if (stopRequested.get()) {
                synchronized(statusLock) { currentState = "idle" }
                reportLiveProgress(force = true, overrideState = "idle")
                return
            }
            val end = minOf(idx + HASH_BATCH_SIZE, scanned.size)
            val batch = scanned.subList(idx, end)
            for (item in batch) {
                if (stopRequested.get()) return
                synchronized(statusLock) { currentFile = item.file.name }
                reportLiveProgress(force = false)
                try {
                    item.sha256 = sha256File(item.file)
                } catch (e: Exception) {
                    synchronized(statusLock) { filesFailed++ }
                    appendLog("Hash error (${item.file.name}): ${e.message}")
                }
            }
            val validBatch = batch.filter { it.sha256.isNotEmpty() }
            if (validBatch.isNotEmpty()) {
                try {
                    val missingSet = checkHashesOnServer(serverUrl, fallbackUrl, token, taskId, validBatch)
                    for (item in validBatch) {
                        if (missingSet.contains(item.relativePath)) {
                            uploadQueue.add(item)
                        } else {
                            synchronized(statusLock) {
                                filesSkipped++
                                bytesUploaded.addAndGet(item.fileSize)
                            }
                        }
                    }
                } catch (e: Exception) {
                    appendLog("Dedup check failed: ${e.message}")
                    uploadQueue.addAll(validBatch)
                }
            }
            reportLiveProgress(force = false)
            idx = end
        }

        appendLog("${filesSkipped} unchanged file(s) skipped, ${uploadQueue.size} queued for upload")
        if (uploadQueue.isEmpty()) {
            markRunComplete(prefs)
            return
        }

        synchronized(statusLock) { currentState = "uploading" }
        reportLiveProgress(force = true)
        val totalUploadItems = scanned.size
        for (item in uploadQueue) {
            if (stopRequested.get()) {
                synchronized(statusLock) { currentState = "idle" }
                reportLiveProgress(force = true, overrideState = "idle")
                return
            }
            waitWhilePaused()
            if (stopRequested.get()) {
                synchronized(statusLock) { currentState = "idle" }
                reportLiveProgress(force = true, overrideState = "idle")
                return
            }
            if (cfg.optBoolean("wifiOnly", true) && !isOnWifi()) {
                synchronized(statusLock) {
                    currentState = "waiting_wifi"
                    lastError = "Wi-Fi lost; backup paused until Wi-Fi reconnects."
                }
                appendLog("Paused: Wi-Fi disconnected mid-transfer")
                reportLiveProgress(force = true)
                return
            }

            synchronized(statusLock) { currentFile = item.file.name }
            val doneCount = filesUploaded + filesSkipped + 1
            updateNotification(
                "Backing up ($doneCount/$totalUploadItems)",
                item.file.name,
                false,
                doneCount,
                totalUploadItems
            )
            reportLiveProgress(force = false)
            try {
                uploadItemChunked(serverUrl, fallbackUrl, token, taskId, item)
                synchronized(statusLock) { filesUploaded++ }
                appendLog("Uploaded: ${item.relativePath}")
                reportLiveProgress(force = false)
            } catch (e: Exception) {
                synchronized(statusLock) {
                    filesFailed++
                    lastError = e.message ?: "Upload failed"
                }
                appendLog("Failed (${item.file.name}): ${e.message}")
                reportLiveProgress(force = false)
            }
        }
        speedBps.set(0L)
        markRunComplete(prefs)
    }

    private fun markRunComplete(prefs: android.content.SharedPreferences) {
        val now = System.currentTimeMillis()
        lastSuccessAt = now
        prefs.edit().putLong("lastSuccessAt", now).apply()
        synchronized(statusLock) {
            currentState = if (filesFailed > 0 && filesUploaded == 0) "error" else "completed"
            currentFile = ""
            speedBps.set(0L)
        }
        val summary = "$filesUploaded uploaded, $filesSkipped skipped" + if (filesFailed > 0) ", $filesFailed failed" else ""
        appendLog("Backup finished: $summary")
        updateNotification("MyServer Backup Complete", summary, false, 100, 100)
        reportLiveProgress(force = true)
    }

    private fun reportLiveProgressAsync(force: Boolean = false, overrideState: String? = null) {
        try {
            progressExecutor.execute {
                reportLiveProgress(force = force, overrideState = overrideState)
            }
        } catch (_: Exception) {
        }
    }

    private fun reportLiveProgress(force: Boolean = false, overrideState: String? = null) {
        val primary = livePrimaryUrl.trim()
        val fallback = liveFallbackUrl.trim()
        val token = liveToken.trim()
        val devId = liveDeviceId.trim()
        if (primary.isEmpty() || token.isEmpty() || devId.isEmpty()) return
        val now = System.currentTimeMillis()
        if (!force && (now - lastProgressSentAt) < 2000L) return
        lastProgressSentAt = now

        val payload = synchronized(statusLock) {
            val totalB = bytesTotal.get()
            val upB = bytesUploaded.get()
            val pct = if (totalB > 0L) ((upB * 100L) / totalB).toInt().coerceIn(0, 100)
            else if (filesTotal > 0) (((filesUploaded + filesSkipped) * 100) / filesTotal).coerceIn(0, 100)
            else 0
            val st = overrideState ?: currentState
            val devName = (Build.MODEL ?: "Android Phone").trim().ifEmpty { "Android Phone" }
            JSONObject().apply {
                put("device_id", devId)
                put("device_name", devName)
                put("task_id", liveTaskId)
                put("state", st)
                put("progress_pct", pct)
                put("files_uploaded", filesUploaded)
                put("files_skipped", filesSkipped)
                put("files_failed", filesFailed)
                put("files_total", filesTotal)
                put("bytes_uploaded", upB)
                put("bytes_total", totalB)
                put("speed_bps", speedBps.get())
                put("current_file", currentFile)
            }
        }
        try {
            executeJsonRequest(primary, fallback, token, "POST", "/api/v1/backup/progress", payload)
        } catch (_: Exception) {
        }
    }

    private fun waitWhilePaused() {
        while (pauseRequested.get() && !stopRequested.get()) {
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun scanLocalFiles(sourceDirs: List<File>, preserveStructure: Boolean, includeVideos: Boolean): List<ScanItem> {
        val extRoot = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        val results = mutableListOf<ScanItem>()
        val seenPaths = HashSet<String>()

        fun walk(dir: File, rootBase: File) {
            if (stopRequested.get()) return
            val children = dir.listFiles() ?: return
            for (f in children) {
                if (stopRequested.get()) return
                val name = f.name
                if (isIgnoredFileName(name)) continue
                if (f.isDirectory) {
                    walk(f, rootBase)
                } else if (f.isFile) {
                    val abs = f.absolutePath
                    if (seenPaths.contains(abs) || f.length() <= 0L) continue
                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (!includeVideos && VIDEO_EXTS.contains(ext)) continue
                    seenPaths.add(abs)
                    val rel = if (preserveStructure) {
                        if (abs.startsWith("$extRoot/")) {
                            abs.substring(extRoot.length + 1)
                        } else {
                            val sub = abs.removePrefix(rootBase.absolutePath).trimStart('/')
                            "${rootBase.name}/$sub"
                        }
                    } else {
                        name
                    }.replace('\\', '/').trimStart('/')
                    if (rel.isEmpty() || rel.contains("..")) continue
                    val mtimeSec = (f.lastModified() / 1000L).coerceAtLeast(0L)
                    results.add(ScanItem(f, rel, f.length(), mtimeSec))
                    synchronized(statusLock) { filesScanned = results.size }
                }
            }
        }

        for (dir in sourceDirs) {
            walk(dir, dir)
        }
        // Newest media first so recent photos appear in Gallery right away
        results.sortByDescending { it.mtimeSec }
        return results
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        FileInputStream(file).use { fis ->
            var n: Int
            while (fis.read(buf).also { n = it } != -1) {
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256Bytes(bytes: ByteArray, len: Int): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(bytes, 0, len)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun buildOrderedCandidates(primaryBase: String, fallbackBase: String): List<String> {
        val out = ArrayList<String>(3)
        val cur = activeRouteRef.get().trim().trimEnd('/')
        if (cur.isNotEmpty() && (cur == primaryBase || cur == fallbackBase)) {
            out.add(cur)
        }
        if (primaryBase.isNotEmpty() && !out.contains(primaryBase)) out.add(primaryBase)
        if (fallbackBase.isNotEmpty() && !out.contains(fallbackBase)) out.add(fallbackBase)
        return out
    }

    private fun executeJsonRequest(
        primaryBase: String,
        fallbackBase: String,
        token: String,
        method: String,
        path: String,
        bodyJson: JSONObject?
    ): JSONObject {
        val candidates = buildOrderedCandidates(primaryBase, fallbackBase)
        var lastEx: Exception? = null
        for (base in candidates) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("$base$path")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 8000
                    readTimeout = 30000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "application/json")
                    if (bodyJson != null) {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    }
                }
                if (bodyJson != null) {
                    val bytes = bodyJson.toString().toByteArray(Charsets.UTF_8)
                    conn.outputStream.use { it.write(bytes) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val rawResp = if (stream != null) BufferedReader(InputStreamReader(stream)).use { it.readText() } else ""
                if (code in listOf(502, 503, 504) && candidates.size > 1) {
                    lastEx = RuntimeException("HTTP $code: ${rawResp.take(180)}")
                    continue
                }
                if (code !in 200..299) {
                    throw RuntimeException("HTTP $code: ${rawResp.take(180)}")
                }
                if (activeRouteRef.get() != base) {
                    activeRouteRef.set(base)
                    appendLog("Backup route switched to $base")
                }
                return if (rawResp.trim().isEmpty()) JSONObject() else JSONObject(rawResp)
            } catch (e: java.io.IOException) {
                lastEx = e
            } catch (e: Exception) {
                throw e
            } finally {
                conn?.disconnect()
            }
        }
        throw lastEx ?: RuntimeException("Unable to reach server")
    }

    private fun registerDeviceAndTask(
        primaryBase: String,
        fallbackBase: String,
        token: String,
        deviceId: String,
        taskId: String,
        targetFolder: String
    ): String {
        val devName = (Build.MODEL ?: "Android Phone").trim().ifEmpty { "Android Phone" }
        val appVer = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.2.33"
        } catch (_: Exception) {
            "0.2.33"
        }
        val devPayload = JSONObject().apply {
            put("device_id", deviceId)
            put("device_name", devName)
            put("device_type", "android")
            put("app_version", appVer)
            put("channel", "android_backup")
        }
        val devResp = executeJsonRequest(primaryBase, fallbackBase, token, "POST", "/api/v1/devices/register", devPayload)
        val canonicalDeviceId = devResp.optString("device_id", deviceId).trim().ifEmpty { deviceId }

        val taskPayload = JSONObject().apply {
            put("task_id", taskId)
            put("device_id", canonicalDeviceId)
            put("task_name", "$devName Backup")
            put("target_folder", targetFolder)
            put("sync_mode", "one_way")
        }
        executeJsonRequest(primaryBase, fallbackBase, token, "POST", "/api/v1/tasks", taskPayload)
        return canonicalDeviceId
    }

    private fun checkHashesOnServer(
        primaryBase: String,
        fallbackBase: String,
        token: String,
        taskId: String,
        batch: List<ScanItem>
    ): Set<String> {
        val filesArr = JSONArray()
        for (it in batch) {
            filesArr.put(JSONObject().apply {
                put("relative_path", it.relativePath)
                put("file_size", it.fileSize)
                put("file_hash", it.sha256)
                put("modified_time", it.mtimeSec)
            })
        }
        val payload = JSONObject().apply {
            put("task_id", taskId)
            put("files", filesArr)
        }
        val resp = executeJsonRequest(primaryBase, fallbackBase, token, "POST", "/api/v1/backup/check-hashes", payload)
        val out = HashSet<String>()
        val neededArr = resp.optJSONArray("needed_files")
        if (neededArr != null) {
            for (i in 0 until neededArr.length()) {
                val obj = neededArr.optJSONObject(i)
                val rel = obj?.optString("relative_path", "")?.trim() ?: neededArr.optString(i, "").trim()
                if (rel.isNotEmpty()) out.add(rel)
            }
            return out
        }
        val legacyArr = resp.optJSONArray("missing_or_modified")
        if (legacyArr != null) {
            for (i in 0 until legacyArr.length()) {
                val rel = legacyArr.optString(i, "").trim()
                if (rel.isNotEmpty()) out.add(rel)
            }
        }
        return out
    }

    private fun uploadItemChunked(
        primaryBase: String,
        fallbackBase: String,
        token: String,
        taskId: String,
        item: ScanItem
    ) {
        val totalChunks = ((item.fileSize + CHUNK_SIZE_BYTES - 1L) / CHUNK_SIZE_BYTES).toInt().coerceAtLeast(1)
        val initPayload = JSONObject().apply {
            put("task_id", taskId)
            put("relative_path", item.relativePath)
            put("file_size", item.fileSize)
            put("file_hash", item.sha256)
            put("total_chunks", totalChunks)
        }
        val initResp = executeJsonRequest(primaryBase, fallbackBase, token, "POST", "/api/v1/backup/init-upload", initPayload)
        val uploadId = initResp.optString("upload_id", "").trim()
        if (uploadId.isEmpty()) throw RuntimeException("Server did not return upload_id")

        val alreadyUploaded = HashSet<Int>()
        val uploadedArr = initResp.optJSONArray("uploaded_chunks")
        if (uploadedArr != null) {
            for (i in 0 until uploadedArr.length()) {
                alreadyUploaded.add(uploadedArr.optInt(i, -1))
            }
        }

        val buf = ByteArray(CHUNK_SIZE_BYTES)
        FileInputStream(item.file).use { fis ->
            for (chunkIdx in 0 until totalChunks) {
                if (stopRequested.get()) throw RuntimeException("Backup stopped")
                waitWhilePaused()
                if (stopRequested.get()) throw RuntimeException("Backup stopped")

                var offset = 0
                while (offset < CHUNK_SIZE_BYTES) {
                    val read = fis.read(buf, offset, CHUNK_SIZE_BYTES - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset <= 0) break

                if (alreadyUploaded.contains(chunkIdx)) {
                    bytesUploaded.addAndGet(offset.toLong())
                    continue
                }
                val chunkHash = sha256Bytes(buf, offset)
                val t0 = System.nanoTime()
                postChunkMultipart(primaryBase, fallbackBase, token, uploadId, chunkIdx, chunkHash, buf, offset)
                val elapsedSec = ((System.nanoTime() - t0).coerceAtLeast(1_000_000L)) / 1e9
                speedBps.set((offset / elapsedSec).toLong())
                bytesUploaded.addAndGet(offset.toLong())
                reportLiveProgress(force = false)
            }
        }

        val commitPayload = JSONObject().apply {
            put("upload_id", uploadId)
            put("modified_time", item.mtimeSec)
        }
        executeJsonRequest(primaryBase, fallbackBase, token, "POST", "/api/v1/backup/commit-file", commitPayload)
    }

    private fun resolveReachableBase(primaryBase: String, fallbackBase: String, token: String): String {
        if (fallbackBase.isEmpty() || fallbackBase == primaryBase) return primaryBase
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$primaryBase/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (conn.responseCode in 200..499) primaryBase else fallbackBase
        } catch (_: Exception) {
            fallbackBase
        } finally {
            conn?.disconnect()
        }
    }

    private fun postChunkMultipart(
        primaryBase: String,
        fallbackBase: String,
        token: String,
        uploadId: String,
        chunkIndex: Int,
        chunkHash: String,
        data: ByteArray,
        length: Int
    ) {
        val boundary = "----MyServerBackupBoundary${UUID.randomUUID().toString().replace("-", "")}"
        val crlf = "\r\n"
        val candidates = buildOrderedCandidates(primaryBase, fallbackBase)
        var lastEx: Exception? = null
        for (baseUrl in candidates) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("$baseUrl/api/v1/backup/upload-chunk")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 10000
                    readTimeout = 60000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    setChunkedStreamingMode(65536)
                }
                DataOutputStream(conn.outputStream).use { dos ->
                    fun writeFormField(name: String, value: String) {
                        dos.writeBytes("--$boundary$crlf")
                        dos.writeBytes("Content-Disposition: form-data; name=\"$name\"$crlf$crlf")
                        dos.writeBytes("$value$crlf")
                    }
                    writeFormField("upload_id", uploadId)
                    writeFormField("chunk_index", chunkIndex.toString())
                    writeFormField("chunk_hash", chunkHash)

                    dos.writeBytes("--$boundary$crlf")
                    dos.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"chunk_${chunkIndex}.part\"$crlf")
                    dos.writeBytes("Content-Type: application/octet-stream$crlf$crlf")
                    dos.write(data, 0, length)
                    dos.writeBytes("$crlf--$boundary--$crlf")
                    dos.flush()
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val raw = if (stream != null) BufferedReader(InputStreamReader(stream)).use { it.readText() } else ""
                if (code in listOf(502, 503, 504) && candidates.size > 1) {
                    lastEx = RuntimeException("Chunk $chunkIndex HTTP $code: ${raw.take(150)}")
                    continue
                }
                if (code !in 200..299) {
                    throw RuntimeException("Chunk $chunkIndex HTTP $code: ${raw.take(150)}")
                }
                if (activeRouteRef.get() != baseUrl) {
                    activeRouteRef.set(baseUrl)
                    appendLog("Chunk upload route switched to $baseUrl")
                }
                return
            } catch (e: java.io.IOException) {
                lastEx = e
            } catch (e: Exception) {
                throw e
            } finally {
                conn?.disconnect()
            }
        }
        throw lastEx ?: RuntimeException("Chunk $chunkIndex upload failed on all routes")
    }
}
