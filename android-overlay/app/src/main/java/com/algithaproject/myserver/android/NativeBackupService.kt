package com.algithaproject.myserver.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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
        const val ACTION_SCHEDULED_RUN = "com.algithaproject.myserver.BACKUP_SCHEDULED_RUN"
        const val ACTION_PAUSE = "com.algithaproject.myserver.BACKUP_PAUSE"
        const val ACTION_RESUME = "com.algithaproject.myserver.BACKUP_RESUME"
        const val ACTION_STOP = "com.algithaproject.myserver.BACKUP_STOP"
        const val ACTION_SYNC_SCHEDULE = "com.algithaproject.myserver.BACKUP_SYNC_SCHEDULE"
        const val ACTION_RETRY_FAILED = "com.algithaproject.myserver.BACKUP_RETRY_FAILED"
        const val ACTION_CLEAR_FAILED = "com.algithaproject.myserver.BACKUP_CLEAR_FAILED"
        const val EXTRA_STARTED_AS_FOREGROUND = "com.algithaproject.myserver.BACKUP_STARTED_AS_FOREGROUND"

        private const val CHANNEL_ID = "myserver_native_backup"
        private const val NOTIF_ID = 4902
        private const val PREFS_NAME = "myserver_native_backup_prefs"
        private const val PREF_ACTIVE_PROFILE = "activeProfileKey"
        private const val PREF_LEGACY_MIGRATED = "legacyMigrated"
        private const val PREFS_UNSCOPED_EMPTY = "myserver_native_backup_unscoped"
        private const val HASH_CACHE_FILE = "backup_hash_cache.tsv"
        private const val JOB_ID_PERIODIC = 4903
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "myserver_backup_token_key"
        private const val PREF_AUTH_TOKEN_PLAIN = "authToken"
        private const val PREF_AUTH_TOKEN_ENC = "authTokenEnc"
        private const val CHUNK_SIZE_WAN_BYTES = 2 * 1024 * 1024 // 2 MB
        private const val CHUNK_SIZE_LAN_BYTES = 4 * 1024 * 1024 // 4 MB
        private const val MAX_UPLOAD_WORKERS = 2
        private const val HASH_BATCH_SIZE = 50
        private const val MAX_LOG_LINES = 120
        private const val MAX_HASH_CACHE_ENTRIES = 100_000
        private const val MAX_FAILED_ITEMS = 200
        private const val STABILIZATION_WINDOW_MS = 5000L
        private const val MAX_CHUNK_RETRIES = 3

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
        private val activeWorkerFiles = ConcurrentHashMap<Int, JSONObject>()
        private val activeProfileRef = AtomicReference<String>("")
        private val cachedLocalFoldersJson = AtomicReference<String>("[]")
        @Volatile private var livePrimaryUrl: String = ""
        @Volatile private var liveFallbackUrl: String = ""
        @Volatile private var liveToken: String = ""
        @Volatile private var liveDeviceId: String = ""
        @Volatile private var liveTaskId: String = ""
        private val localScanExecutor = Executors.newSingleThreadExecutor()

        private data class CachedHash(
            val size: Long,
            val mtimeMs: Long,
            val sha256: String,
            val lastSeenMs: Long
        )

        private class BackupHttpException(
            val httpCode: Int,
            val rawBody: String,
            message: String
        ) : RuntimeException(message)

        private val hashCacheLock = Any()
        private val hashCacheMap = LinkedHashMap<String, CachedHash>(256)
        private var hashCacheLoaded = false
        private val failedItemsLock = Any()
        private val tokenCryptoLock = Any()
        private val profileLock = Any()

        private fun normalizeOriginHostPort(rawUrl: String): String {
            return try {
                val u = URL(rawUrl.trim())
                val host = (u.host ?: "").trim().lowercase(Locale.ROOT)
                val port = if (u.port > 0) u.port else u.defaultPort
                if (host.isEmpty()) "" else "$host:$port"
            } catch (_: Exception) {
                ""
            }
        }

        private fun sanitizeProfileHash(rawKey: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest(rawKey.trim().lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(24)
            for (i in 0 until minOf(12, digest.size)) {
                sb.append(String.format(Locale.US, "%02x", digest[i].toInt() and 0xff))
            }
            return sb.toString()
        }

        private fun getActiveProfileKey(ctx: Context): String {
            val cached = activeProfileRef.get()
            if (cached.isNotBlank()) return cached
            val root = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val saved = root.getString(PREF_ACTIVE_PROFILE, "")?.trim().orEmpty()
            if (saved.isNotEmpty()) activeProfileRef.set(saved)
            return saved
        }

        private fun getProfilePrefs(
            ctx: Context,
            profileKey: String = getActiveProfileKey(ctx)
        ): android.content.SharedPreferences {
            val clean = profileKey.trim()
            if (clean.isEmpty()) {
                return ctx.getSharedPreferences(PREFS_UNSCOPED_EMPTY, Context.MODE_PRIVATE)
            }
            return ctx.getSharedPreferences(
                "myserver_native_backup_p_${sanitizeProfileHash(clean)}",
                Context.MODE_PRIVATE
            )
        }

        private fun resetInMemoryProgressState() {
            stopRequested.set(true)
            pauseRequested.set(false)
            activeWorkerFiles.clear()
            livePrimaryUrl = ""
            liveFallbackUrl = ""
            liveToken = ""
            liveDeviceId = ""
            liveTaskId = ""
            synchronized(statusLock) {
                if (!runActive.get()) {
                    currentState = "idle"
                } else {
                    currentState = "idle"
                }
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
                lastRunAt = 0L
                lastSuccessAt = 0L
                logsQueue.clear()
            }
        }

        private fun cancelGlobalBackupNotification(ctx: Context) {
            try {
                val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                mgr?.cancel(NOTIF_ID)
            } catch (_: Exception) {
            }
        }

        fun clearActiveSession(ctx: Context) {
            syncAuthContext(ctx, "", "", "", "")
        }

        fun isRunActive(): Boolean = runActive.get()

        fun shouldStartScheduledRun(ctx: Context): Boolean {
            val appCtx = ctx.applicationContext
            val activeKey = getActiveProfileKey(appCtx)
            if (activeKey.isBlank()) return false
            val cfg = getConfigJson(appCtx)
            if (!cfg.optBoolean("enabled", false) || !cfg.optBoolean("hasAuthToken", false)) return false
            if (runActive.get()) return false
            val prefs = getProfilePrefs(appCtx, activeKey)
            val intervalMin = cfg.optInt("intervalMinutes", 60).coerceIn(15, 1440).toLong()
            val cooldownMs = (intervalMin * 60_000L * 8L) / 10L
            val lastRun = maxOf(lastRunAt, prefs.getLong("lastRunAt", 0L))
            if (lastRun > 0L && (System.currentTimeMillis() - lastRun) < cooldownMs) {
                return false
            }
            return true
        }

        private fun getOrCreateTokenKey(): SecretKey? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
            return try {
                val ks = KeyStore.getInstance(KEYSTORE_PROVIDER)
                ks.load(null)
                val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
                if (existing != null) return existing
                val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                val spec = KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                kg.init(spec)
                kg.generateKey()
            } catch (_: Throwable) {
                null
            }
        }

        private fun storeEncryptedToken(
            ctx: Context,
            plainToken: String,
            profileKey: String = getActiveProfileKey(ctx)
        ) {
            val clean = plainToken.trim()
            if (clean.isEmpty() || profileKey.isBlank()) return
            val prefs = getProfilePrefs(ctx, profileKey)
            synchronized(tokenCryptoLock) {
                val key = getOrCreateTokenKey()
                if (key != null) {
                    try {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.ENCRYPT_MODE, key)
                        val iv = cipher.iv
                        val encrypted = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
                        val combined = ByteArray(iv.size + encrypted.size)
                        System.arraycopy(iv, 0, combined, 0, iv.size)
                        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
                        val b64 = Base64.encodeToString(combined, Base64.NO_WRAP)
                        prefs.edit()
                            .putString(PREF_AUTH_TOKEN_ENC, b64)
                            .remove(PREF_AUTH_TOKEN_PLAIN)
                            .apply()
                        return
                    } catch (_: Throwable) {
                    }
                }
                prefs.edit().putString(PREF_AUTH_TOKEN_PLAIN, clean).apply()
            }
        }

        private fun loadDecryptedToken(
            ctx: Context,
            profileKey: String = getActiveProfileKey(ctx)
        ): String {
            if (profileKey.isBlank()) return ""
            val prefs = getProfilePrefs(ctx, profileKey)
            synchronized(tokenCryptoLock) {
                val enc = prefs.getString(PREF_AUTH_TOKEN_ENC, "")?.trim().orEmpty()
                if (enc.isNotEmpty()) {
                    try {
                        val key = getOrCreateTokenKey()
                        if (key != null) {
                            val combined = Base64.decode(enc, Base64.NO_WRAP)
                            if (combined.size > 12) {
                                val iv = combined.copyOfRange(0, 12)
                                val cipherText = combined.copyOfRange(12, combined.size)
                                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                                val plain = String(cipher.doFinal(cipherText), Charsets.UTF_8).trim()
                                if (plain.isNotEmpty()) return plain
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
                val legacyPlain = prefs.getString(PREF_AUTH_TOKEN_PLAIN, "")?.trim().orEmpty()
                if (legacyPlain.isNotEmpty()) {
                    storeEncryptedToken(ctx, legacyPlain, profileKey)
                    return legacyPlain
                }
                return ""
            }
        }

        private fun syncPeriodicJobScheduler(ctx: Context, forceReschedule: Boolean = false) {
            try {
                val appCtx = ctx.applicationContext
                val js = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                val activeKey = getActiveProfileKey(appCtx)
                if (activeKey.isBlank()) {
                    js.cancel(JOB_ID_PERIODIC)
                    return
                }
                val cfg = getConfigJson(appCtx)
                if (!cfg.optBoolean("enabled", false) || !cfg.optBoolean("hasAuthToken", false)) {
                    js.cancel(JOB_ID_PERIODIC)
                    return
                }
                val intervalMin = cfg.optInt("intervalMinutes", 60).coerceIn(15, 1440).toLong()
                val periodMs = intervalMin * 60_000L
                val wifiOnly = cfg.optBoolean("wifiOnly", true)
                val chargingOnly = cfg.optBoolean("chargingOnly", false)
                val netType = if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY

                if (!forceReschedule && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    val existing = js.getPendingJob(JOB_ID_PERIODIC)
                    if (existing != null &&
                        existing.intervalMillis == periodMs &&
                        existing.isRequireCharging == chargingOnly &&
                        existing.networkType == netType
                    ) {
                        return
                    }
                }

                val builder = JobInfo.Builder(
                    JOB_ID_PERIODIC,
                    ComponentName(appCtx, NativeBackupJobService::class.java)
                )
                    .setRequiredNetworkType(netType)
                    .setRequiresCharging(chargingOnly)
                    .setPeriodic(periodMs)
                    .setPersisted(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    builder.setRequiresBatteryNotLow(true)
                }
                js.schedule(builder.build())
            } catch (_: Throwable) {
            }
        }

        private fun parseFriendlyError(httpCode: Int, rawBody: String): String {
            val detail = try {
                val obj = JSONObject(rawBody.trim())
                obj.optString("detail", "").trim()
            } catch (_: Exception) {
                ""
            }
            return when (httpCode) {
                401 -> "Session expired. Open MyServer to reconnect."
                403 -> detail.ifEmpty { "Access denied for this backup destination or account (HTTP 403)." }
                507 -> "Server storage is full. Free up disk space on your server."
                413 -> "File exceeds server upload size limit."
                400 -> detail.ifEmpty { "Upload session rejected (HTTP 400)." }
                in 500..599 -> detail.ifEmpty { "Temporary server error (HTTP $httpCode)." }
                else -> detail.ifEmpty { "HTTP $httpCode error." }
            }
        }

        private fun friendlyMessageFromException(e: Throwable): String {
            if (e is BackupHttpException) return (e.message ?: "HTTP ${e.httpCode} error.").take(160)
            if (e is SocketTimeoutException) return "Connection timed out. Server may be busy or unreachable."
            if (e is ConnectException) return "Could not connect to backup server."
            if (e is java.io.IOException) return "Network interrupted during transfer."
            return (e.message ?: "Backup error").take(160)
        }

        private fun ensureHashCacheLoadedLocked(ctx: Context) {
            if (hashCacheLoaded) return
            hashCacheLoaded = true
            val f = File(ctx.filesDir, HASH_CACHE_FILE)
            if (!f.exists() || !f.isFile) return
            try {
                BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        val row = line ?: continue
                        if (row.isEmpty()) continue
                        val parts = row.split('\t', limit = 5)
                        if (parts.size != 5) continue
                        val sz = parts[0].toLongOrNull() ?: continue
                        val mt = parts[1].toLongOrNull() ?: continue
                        val seen = parts[2].toLongOrNull() ?: 0L
                        val sha = parts[3]
                        val path = parts[4]
                        if (sha.length == 64 && path.isNotEmpty()) {
                            hashCacheMap[path] = CachedHash(sz, mt, sha, seen)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        private fun getCachedSha256(ctx: Context, file: File): String? {
            val abs = file.absolutePath
            val sz = file.length()
            val mt = file.lastModified()
            synchronized(hashCacheLock) {
                ensureHashCacheLoadedLocked(ctx)
                val entry = hashCacheMap[abs] ?: return null
                if (entry.size == sz && entry.mtimeMs == mt) {
                    hashCacheMap[abs] = entry.copy(lastSeenMs = System.currentTimeMillis())
                    return entry.sha256
                }
                return null
            }
        }

        private fun putCachedSha256(ctx: Context, file: File, sha256: String) {
            if (sha256.length != 64) return
            val abs = file.absolutePath
            val sz = file.length()
            val mt = file.lastModified()
            synchronized(hashCacheLock) {
                ensureHashCacheLoadedLocked(ctx)
                hashCacheMap[abs] = CachedHash(sz, mt, sha256, System.currentTimeMillis())
            }
        }

        private fun saveHashCache(ctx: Context) {
            val snapshot: List<Pair<String, CachedHash>> = synchronized(hashCacheLock) {
                ensureHashCacheLoadedLocked(ctx)
                if (hashCacheMap.size > MAX_HASH_CACHE_ENTRIES) {
                    val sorted = hashCacheMap.entries.sortedByDescending { it.value.lastSeenMs }
                        .take(MAX_HASH_CACHE_ENTRIES)
                    hashCacheMap.clear()
                    for (e in sorted) {
                        hashCacheMap[e.key] = e.value
                    }
                }
                hashCacheMap.entries.map { it.key to it.value }
            }
            val dest = File(ctx.filesDir, HASH_CACHE_FILE)
            val tmp = File(ctx.filesDir, "$HASH_CACHE_FILE.tmp")
            try {
                BufferedWriter(OutputStreamWriter(FileOutputStream(tmp), Charsets.UTF_8)).use { bw ->
                    for ((path, entry) in snapshot) {
                        if (path.contains('\n') || path.contains('\r') || path.contains('\t')) continue
                        bw.write("${entry.size}\t${entry.mtimeMs}\t${entry.lastSeenMs}\t${entry.sha256}\t$path")
                        bw.newLine()
                    }
                }
                if (!tmp.renameTo(dest)) {
                    if (dest.exists()) dest.delete()
                    tmp.renameTo(dest)
                }
            } catch (_: Exception) {
                try {
                    if (tmp.exists()) tmp.delete()
                } catch (_: Exception) {
                }
            }
        }

        private fun loadFailedItemsArray(
            ctx: Context,
            profileKey: String = getActiveProfileKey(ctx)
        ): JSONArray {
            if (profileKey.isBlank()) return JSONArray()
            val prefs = getProfilePrefs(ctx, profileKey)
            synchronized(failedItemsLock) {
                val raw = prefs.getString("failedItemsJson", "[]").orEmpty()
                return try {
                    JSONArray(raw)
                } catch (_: Exception) {
                    JSONArray()
                }
            }
        }

        private fun saveFailedItemsArrayLocked(
            ctx: Context,
            arr: JSONArray,
            profileKey: String = getActiveProfileKey(ctx)
        ) {
            if (profileKey.isBlank()) return
            val prefs = getProfilePrefs(ctx, profileKey)
            val out = JSONArray()
            val start = maxOf(0, arr.length() - MAX_FAILED_ITEMS)
            for (i in start until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                out.put(obj)
            }
            prefs.edit().putString("failedItemsJson", out.toString()).apply()
        }

        private fun recordFailedItem(
            ctx: Context,
            file: File,
            relPath: String,
            reason: String,
            profileKey: String = getActiveProfileKey(ctx)
        ) {
            val abs = file.absolutePath
            synchronized(failedItemsLock) {
                val arr = loadFailedItemsArray(ctx, profileKey)
                val out = JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optString("path", "") != abs) {
                        out.put(obj)
                    }
                }
                out.put(JSONObject().apply {
                    put("path", abs)
                    put("relativePath", relPath)
                    put("name", file.name)
                    put("reason", reason.take(180))
                    put("sizeBytes", file.length())
                    put("atMs", System.currentTimeMillis())
                })
                saveFailedItemsArrayLocked(ctx, out, profileKey)
            }
        }

        private fun removeFailedItem(
            ctx: Context,
            absPath: String,
            profileKey: String = getActiveProfileKey(ctx)
        ) {
            synchronized(failedItemsLock) {
                val arr = loadFailedItemsArray(ctx, profileKey)
                if (arr.length() == 0) return
                val out = JSONArray()
                var changed = false
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optString("path", "") == absPath) {
                        changed = true
                    } else {
                        out.put(obj)
                    }
                }
                if (changed) {
                    saveFailedItemsArrayLocked(ctx, out, profileKey)
                }
            }
        }

        fun clearFailedItems(
            ctx: Context,
            profileKey: String = getActiveProfileKey(ctx)
        ) {
            val prefs = if (profileKey.isNotBlank()) getProfilePrefs(ctx, profileKey) else null
            if (prefs != null) {
                synchronized(failedItemsLock) {
                    prefs.edit().putString("failedItemsJson", "[]").apply()
                }
            }
            synchronized(statusLock) {
                if (!runActive.get()) {
                    val resetStates = setOf("partial", "error", "auth_required")
                    val savedState = prefs?.getString("lastState", "").orEmpty()
                    val prefsReset = prefs != null && (
                        savedState in resetStates ||
                            prefs.getInt("lastFilesFailed", 0) > 0 ||
                            prefs.getString("lastError", "").orEmpty().isNotEmpty()
                        )
                    if (currentState in resetStates) {
                        currentState = "idle"
                        filesFailed = 0
                        lastError = ""
                    }
                    if (prefs != null && prefsReset) {
                        val ed = prefs.edit()
                            .putInt("lastFilesFailed", 0)
                            .putString("lastError", "")
                        if (savedState in resetStates) {
                            ed.putString("lastState", "idle")
                        }
                        ed.apply()
                    }
                }
            }
        }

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
            val activeKey = getActiveProfileKey(ctx)
            val prefs = getProfilePrefs(ctx, activeKey)
            val deviceId = getOrCreateDeviceId(ctx)
            val rawSources = prefs.getString("sourceFolders", "")?.trim().orEmpty()
            val sourcesArr = try {
                if (rawSources.isNotEmpty()) JSONArray(rawSources) else JSONArray(defaultSourceFoldersJson())
            } catch (_: Exception) {
                JSONArray(defaultSourceFoldersJson())
            }
            val obj = JSONObject()
            obj.put("profileKey", activeKey)
            obj.put("enabled", if (activeKey.isBlank()) false else prefs.getBoolean("enabled", false))
            obj.put("intervalMinutes", prefs.getInt("intervalMinutes", 60))
            obj.put("wifiOnly", prefs.getBoolean("wifiOnly", true))
            obj.put("chargingOnly", prefs.getBoolean("chargingOnly", false))
            obj.put("preserveStructure", prefs.getBoolean("preserveStructure", true))
            obj.put("includeVideos", prefs.getBoolean("includeVideos", true))
            obj.put("targetFolder", prefs.getString("targetFolder", defaultTargetFolder()) ?: defaultTargetFolder())
            obj.put("sourceFolders", sourcesArr)
            obj.put("deviceId", deviceId)
            obj.put("serverUrl", if (activeKey.isBlank()) "" else (prefs.getString("serverUrl", "") ?: ""))
            obj.put("fallbackServerUrl", if (activeKey.isBlank()) "" else (prefs.getString("fallbackServerUrl", "") ?: ""))
            obj.put(
                "hasAuthToken",
                activeKey.isNotBlank() && (!prefs.getString(PREF_AUTH_TOKEN_ENC, "").isNullOrBlank() || !prefs.getString(PREF_AUTH_TOKEN_PLAIN, "").isNullOrBlank())
            )
            obj.put("lastRunAt", if (activeKey.isBlank()) 0L else prefs.getLong("lastRunAt", 0L))
            obj.put("lastSuccessAt", if (activeKey.isBlank()) 0L else prefs.getLong("lastSuccessAt", 0L))
            return obj
        }

        fun saveConfigJson(ctx: Context, jsonStr: String): JSONObject {
            val incoming = JSONObject(jsonStr)
            val incomingPk = incoming.optString("profileKey", "").trim()
            val incomingSrv = incoming.optString("serverUrl", "").trim().trimEnd('/')
            val incomingFb = incoming.optString("fallbackServerUrl", "").trim().trimEnd('/')
            val incomingTok = incoming.optString("authToken", "").trim()
            if (incomingPk.isNotEmpty()) {
                syncAuthContext(ctx, incomingSrv, incomingFb, incomingTok, incomingPk)
            } else if (getActiveProfileKey(ctx).isBlank() && (incomingSrv.startsWith("http://") || incomingSrv.startsWith("https://"))) {
                syncAuthContext(ctx, incomingSrv, incomingFb, incomingTok, "")
            }

            val activeKey = getActiveProfileKey(ctx)
            if (activeKey.isBlank()) {
                return getConfigJson(ctx)
            }
            val prefs = getProfilePrefs(ctx, activeKey)
            val ed = prefs.edit()
            ed.putBoolean("initialized", true)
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
                val prevTarget = prefs.getString("targetFolder", defaultTargetFolder())
                    .orEmpty().trim().replace('\\', '/').trim('/')
                val tf = incoming.optString("targetFolder", "").trim().replace('\\', '/').trim('/')
                val nextTarget = tf.ifEmpty { defaultTargetFolder() }
                ed.putString("targetFolder", nextTarget)
                if (!prevTarget.equals(nextTarget, ignoreCase = true)) {
                    ed.remove("lastCanonicalTaskId")
                }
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
            if (incoming.has("serverUrl") && (incomingSrv.startsWith("http://") || incomingSrv.startsWith("https://"))) {
                ed.putString("serverUrl", incomingSrv)
            }
            if (incoming.has("fallbackServerUrl")) {
                ed.putString("fallbackServerUrl", if (incomingFb.startsWith("http://") || incomingFb.startsWith("https://")) incomingFb else "")
            }
            ed.apply()
            if (incomingTok.isNotEmpty()) {
                storeEncryptedToken(ctx, incomingTok, activeKey)
            }
            val scheduleChanged = incoming.has("enabled") ||
                incoming.has("intervalMinutes") ||
                incoming.has("wifiOnly") ||
                incoming.has("chargingOnly")
            syncPeriodicJobScheduler(ctx, forceReschedule = scheduleChanged)
            return getConfigJson(ctx)
        }

        fun syncAuthContext(
            ctx: Context,
            serverUrl: String,
            fallbackUrl: String,
            authToken: String,
            profileKey: String = ""
        ) {
            val cleanPrimary = serverUrl.trim().trimEnd('/')
            val cleanFallback = fallbackUrl.trim().trimEnd('/')
            val cleanTok = authToken.trim()
            val explicitKey = profileKey.trim()
            val derivedKey = if (explicitKey.isNotEmpty()) {
                explicitKey
            } else if (cleanPrimary.startsWith("http://") || cleanPrimary.startsWith("https://")) {
                val origin = normalizeOriginHostPort(cleanPrimary)
                if (origin.isNotEmpty()) "origin_$origin" else ""
            } else {
                ""
            }

            synchronized(profileLock) {
                val root = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val prevKey = getActiveProfileKey(ctx)
                val switched = prevKey != derivedKey

                if (switched) {
                    resetInMemoryProgressState()
                    cancelGlobalBackupNotification(ctx)
                    root.edit().putString(PREF_ACTIVE_PROFILE, derivedKey).apply()
                    activeProfileRef.set(derivedKey)
                }

                if (derivedKey.isBlank() || cleanTok.isBlank()) {
                    syncPeriodicJobScheduler(ctx, forceReschedule = true)
                    return
                }

                val profilePrefs = getProfilePrefs(ctx, derivedKey)
                val alreadyInit = profilePrefs.getBoolean("initialized", false)
                val pEd = profilePrefs.edit()
                pEd.putBoolean("initialized", true)

                if (!alreadyInit && derivedKey.contains("|u:")) {
                    val unscopedKey = derivedKey.substringBefore("|u:")
                    if (unscopedKey.isNotBlank()) {
                        val unscopedPrefs = getProfilePrefs(ctx, unscopedKey)
                        if (unscopedPrefs.getBoolean("initialized", false)) {
                            pEd.putBoolean("enabled", unscopedPrefs.getBoolean("enabled", false))
                            pEd.putInt("intervalMinutes", unscopedPrefs.getInt("intervalMinutes", 60))
                            pEd.putBoolean("wifiOnly", unscopedPrefs.getBoolean("wifiOnly", true))
                            pEd.putBoolean("chargingOnly", unscopedPrefs.getBoolean("chargingOnly", false))
                            pEd.putBoolean("preserveStructure", unscopedPrefs.getBoolean("preserveStructure", true))
                            pEd.putBoolean("includeVideos", unscopedPrefs.getBoolean("includeVideos", true))
                            val prevTarget = unscopedPrefs.getString("targetFolder", "")?.trim().orEmpty()
                            if (prevTarget.isNotEmpty()) pEd.putString("targetFolder", prevTarget)
                            val prevSources = unscopedPrefs.getString("sourceFolders", "")?.trim().orEmpty()
                            if (prevSources.isNotEmpty()) pEd.putString("sourceFolders", prevSources)
                            pEd.putLong("lastRunAt", unscopedPrefs.getLong("lastRunAt", 0L))
                            pEd.putLong("lastSuccessAt", unscopedPrefs.getLong("lastSuccessAt", 0L))
                            val prevFailed = unscopedPrefs.getString("failedItemsJson", "")?.trim().orEmpty()
                            if (prevFailed.isNotEmpty()) pEd.putString("failedItemsJson", prevFailed)
                        }
                    }
                } else if (!alreadyInit && !root.getBoolean(PREF_LEGACY_MIGRATED, false)) {
                    val legacySrv = root.getString("serverUrl", "")?.trim().orEmpty()
                    val legacyOrigin = normalizeOriginHostPort(legacySrv)
                    val curOrigin = normalizeOriginHostPort(cleanPrimary)
                    val fbOrigin = normalizeOriginHostPort(cleanFallback)
                    if (legacyOrigin.isNotEmpty() && (legacyOrigin == curOrigin || (fbOrigin.isNotEmpty() && legacyOrigin == fbOrigin))) {
                        pEd.putBoolean("enabled", root.getBoolean("enabled", false))
                        pEd.putInt("intervalMinutes", root.getInt("intervalMinutes", 60))
                        pEd.putBoolean("wifiOnly", root.getBoolean("wifiOnly", true))
                        pEd.putBoolean("chargingOnly", root.getBoolean("chargingOnly", false))
                        pEd.putBoolean("preserveStructure", root.getBoolean("preserveStructure", true))
                        pEd.putBoolean("includeVideos", root.getBoolean("includeVideos", true))
                        val legacyTarget = root.getString("targetFolder", "")?.trim().orEmpty()
                        if (legacyTarget.isNotEmpty()) pEd.putString("targetFolder", legacyTarget)
                        val legacySources = root.getString("sourceFolders", "")?.trim().orEmpty()
                        if (legacySources.isNotEmpty()) pEd.putString("sourceFolders", legacySources)
                        pEd.putLong("lastRunAt", root.getLong("lastRunAt", 0L))
                        pEd.putLong("lastSuccessAt", root.getLong("lastSuccessAt", 0L))
                        val legacyFailed = root.getString("failedItemsJson", "")?.trim().orEmpty()
                        if (legacyFailed.isNotEmpty()) pEd.putString("failedItemsJson", legacyFailed)
                        root.edit().putBoolean(PREF_LEGACY_MIGRATED, true).apply()
                    }
                }

                if (cleanPrimary.startsWith("http://") || cleanPrimary.startsWith("https://")) {
                    pEd.putString("serverUrl", cleanPrimary)
                }
                if (cleanFallback.startsWith("http://") || cleanFallback.startsWith("https://")) {
                    pEd.putString("fallbackServerUrl", cleanFallback)
                } else {
                    pEd.putString("fallbackServerUrl", "")
                }
                pEd.apply()

                storeEncryptedToken(ctx, cleanTok, derivedKey)
                syncPeriodicJobScheduler(ctx, forceReschedule = switched)
            }
        }

        private fun persistSummaryLocked(prefs: android.content.SharedPreferences) {
            try {
                val totalB = bytesTotal.get()
                val upB = bytesUploaded.get()
                val pct = if (totalB > 0L) ((upB * 100L) / totalB).toInt().coerceIn(0, 100)
                else if (filesTotal > 0) (((filesUploaded + filesSkipped) * 100) / filesTotal).coerceIn(0, 100)
                else if (currentState == "completed") 100 else 0
                prefs.edit()
                    .putString("lastState", currentState)
                    .putInt("lastProgressPct", pct)
                    .putInt("lastFilesTotal", filesTotal)
                    .putInt("lastFilesUploaded", filesUploaded)
                    .putInt("lastFilesSkipped", filesSkipped)
                    .putInt("lastFilesFailed", filesFailed)
                    .putLong("lastBytesUploaded", upB)
                    .putLong("lastBytesTotal", totalB)
                    .putString("lastError", lastError)
                    .apply()
            } catch (_: Exception) {
            }
        }

        private fun persistLogsLocked(ctx: Context, profileKey: String) {
            if (profileKey.isBlank()) return
            try {
                val arr = JSONArray()
                for (l in logsQueue) arr.put(l)
                getProfilePrefs(ctx, profileKey).edit().putString("lastLogsJson", arr.toString()).apply()
            } catch (_: Exception) {
            }
        }

        private fun appendLog(line: String, ctx: Context? = null, profileKey: String = "") {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            synchronized(statusLock) {
                if (logsQueue.size >= MAX_LOG_LINES) logsQueue.removeFirst()
                logsQueue.addLast("$ts $line")
                if (ctx != null && profileKey.isNotBlank()) {
                    persistLogsLocked(ctx, profileKey)
                }
            }
        }

        fun getStatusJson(ctx: Context): JSONObject {
            val activeKey = getActiveProfileKey(ctx)
            val prefs = getProfilePrefs(ctx, activeKey)
            synchronized(statusLock) {
                val isIdleFresh = !runActive.get() && currentState == "idle" && filesTotal == 0 && bytesTotal.get() == 0L
                val effState = if (isIdleFresh && activeKey.isNotBlank()) {
                    prefs.getString("lastState", "idle").orEmpty().ifEmpty { "idle" }
                } else {
                    currentState
                }
                val effTotalB = if (isIdleFresh && activeKey.isNotBlank()) prefs.getLong("lastBytesTotal", 0L) else bytesTotal.get()
                val effUpB = if (isIdleFresh && activeKey.isNotBlank()) prefs.getLong("lastBytesUploaded", 0L) else bytesUploaded.get()
                val effFilesTotal = if (isIdleFresh && activeKey.isNotBlank()) prefs.getInt("lastFilesTotal", 0) else filesTotal
                val effFilesUploaded = if (isIdleFresh && activeKey.isNotBlank()) prefs.getInt("lastFilesUploaded", 0) else filesUploaded
                val effFilesSkipped = if (isIdleFresh && activeKey.isNotBlank()) prefs.getInt("lastFilesSkipped", 0) else filesSkipped
                val effFilesFailed = if (isIdleFresh && activeKey.isNotBlank()) prefs.getInt("lastFilesFailed", 0) else filesFailed
                val effLastError = if (isIdleFresh && activeKey.isNotBlank()) prefs.getString("lastError", "").orEmpty() else lastError
                val pct = if (isIdleFresh && activeKey.isNotBlank() && prefs.contains("lastProgressPct")) {
                    prefs.getInt("lastProgressPct", if (effState == "completed") 100 else 0).coerceIn(0, 100)
                } else if (effTotalB > 0L) {
                    ((effUpB * 100L) / effTotalB).toInt().coerceIn(0, 100)
                } else if (effFilesTotal > 0) {
                    (((effFilesUploaded + effFilesSkipped) * 100) / effFilesTotal).coerceIn(0, 100)
                } else if (effState == "completed") {
                    100
                } else {
                    0
                }

                val arr = JSONArray()
                if (logsQueue.isNotEmpty()) {
                    for (l in logsQueue) arr.put(l)
                } else if (activeKey.isNotBlank()) {
                    try {
                        val savedLogs = prefs.getString("lastLogsJson", "[]").orEmpty()
                        val parsedLogs = JSONArray(savedLogs)
                        for (i in 0 until parsedLogs.length()) {
                            arr.put(parsedLogs.optString(i, ""))
                        }
                    } catch (_: Exception) {
                    }
                }

                val activeWorkersArr = JSONArray()
                activeWorkerFiles.entries.sortedBy { it.key }.forEach { entry ->
                    activeWorkersArr.put(JSONObject(entry.value.toString()))
                }

                return JSONObject().apply {
                    put("profileKey", activeKey)
                    put("state", effState)
                    put("running", runActive.get())
                    put("paused", pauseRequested.get())
                    put("currentFile", currentFile)
                    put("activeWorkers", activeWorkersArr)
                    put("progressPct", pct)
                    put("filesScanned", filesScanned)
                    put("filesTotal", effFilesTotal)
                    put("filesUploaded", effFilesUploaded)
                    put("filesSkipped", effFilesSkipped)
                    put("filesFailed", effFilesFailed)
                    put("bytesUploaded", effUpB)
                    put("bytesTotal", effTotalB)
                    put("speedBps", speedBps.get())
                    put("lastError", effLastError)
                    put("lastRunAt", if (activeKey.isBlank()) 0L else if (lastRunAt > 0L) lastRunAt else prefs.getLong("lastRunAt", 0L))
                    put("lastSuccessAt", if (activeKey.isBlank()) 0L else if (lastSuccessAt > 0L) lastSuccessAt else prefs.getLong("lastSuccessAt", 0L))
                    put("failedItems", loadFailedItemsArray(ctx, activeKey))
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

        private val activeRunIsJob = AtomicBoolean(false)

        private interface RunNotifier {
            fun startForeground(text: String, progress: Int, max: Int)
            fun stopForeground(detachOnly: Boolean)
            fun updateNotification(
                title: String,
                text: String,
                isPaused: Boolean,
                progress: Int = 0,
                max: Int = 0,
                showControls: Boolean = true,
                ongoing: Boolean = runActive.get()
            )
            fun cancelNotification()
        }

        private fun ensureChannel(ctx: Context, nm: NotificationManager?) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val mgr = nm ?: (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager) ?: return
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "MyServer Native Backup",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Background media and file backup progress"
                    setShowBadge(false)
                }
                mgr.createNotificationChannel(ch)
            }
        }

        private fun buildBackupNotification(
            ctx: Context,
            title: String,
            text: String,
            progress: Int,
            max: Int,
            isPaused: Boolean,
            showControls: Boolean = true,
            ongoing: Boolean = runActive.get()
        ): Notification {
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val openPi = PendingIntent.getActivity(ctx, 10, openIntent, piFlags)

            val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setOnlyAlertOnce(true)

            if (showControls) {
                val toggleIntent = Intent(ctx, NativeBackupService::class.java).apply {
                    action = if (isPaused) ACTION_RESUME else ACTION_PAUSE
                }
                val togglePi = PendingIntent.getService(ctx, 11, toggleIntent, piFlags)

                val stopIntent = Intent(ctx, NativeBackupService::class.java).apply {
                    action = ACTION_STOP
                }
                val stopPi = PendingIntent.getService(ctx, 12, stopIntent, piFlags)

                builder
                    .addAction(0, if (isPaused) "Resume" else "Pause", togglePi)
                    .addAction(0, "Stop", stopPi)

                if (max > 0) {
                    builder.setProgress(max, progress.coerceIn(0, max), false)
                } else if (runActive.get() && !isPaused) {
                    builder.setProgress(0, 0, true)
                }
            }
            return builder.build()
        }

        private fun isLanHost(baseUrl: String): Boolean {
            return try {
                val host = (URL(baseUrl).host ?: "").lowercase(Locale.ROOT)
                if (host.isEmpty()) return false
                if (host == "localhost" || host.endsWith(".local") || host.startsWith("127.")) return true
                if (host.startsWith("192.168.") || host.startsWith("10.")) return true
                val parts = host.split('.')
                if (parts.size == 4) {
                    val a = parts[0].toIntOrNull() ?: return false
                    val b = parts[1].toIntOrNull() ?: return false
                    if (a == 172 && b in 16..31) return true
                    if (a == 100 && b in 64..127) return true
                }
                false
            } catch (_: Exception) {
                false
            }
        }

        @Suppress("DEPRECATION")
        fun runScheduledFromJob(context: Context, isJobStopped: () -> Boolean): Boolean {
            val appCtx = context.applicationContext
            if (!shouldStartScheduledRun(appCtx)) return false
            if (!runActive.compareAndSet(false, true)) return false
            activeRunIsJob.set(true)
            stopRequested.set(false)
            pauseRequested.set(false)
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ensureChannel(appCtx, nm)
            val jobNotifier = object : RunNotifier {
                override fun startForeground(text: String, progress: Int, max: Int) {
                    try {
                        nm?.notify(
                            NOTIF_ID,
                            buildBackupNotification(
                                appCtx, "My-Server Backup", text, progress, max,
                                pauseRequested.get(), showControls = false, ongoing = false
                            )
                        )
                    } catch (_: Throwable) {}
                }

                override fun stopForeground(detachOnly: Boolean) {
                    // JobService runs never call startForeground() from background.
                }

                override fun updateNotification(
                    title: String,
                    text: String,
                    isPaused: Boolean,
                    progress: Int,
                    max: Int,
                    showControls: Boolean,
                    ongoing: Boolean
                ) {
                    try {
                        nm?.notify(
                            NOTIF_ID,
                            buildBackupNotification(
                                appCtx, title, text, progress, max,
                                isPaused, showControls = false, ongoing = false
                            )
                        )
                    } catch (_: Throwable) {}
                }

                override fun cancelNotification() {
                    try { nm?.cancel(NOTIF_ID) } catch (_: Exception) {}
                }
            }
            var wakeLock: PowerManager.WakeLock? = null
            var wifiLock: WifiManager.WifiLock? = null
            return try {
                wakeLock = try {
                    val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "myserver:NativeBackupWakeLock")?.apply {
                        setReferenceCounted(false)
                        acquire(60 * 60 * 1000L)
                    }
                } catch (_: Exception) { null }
                wifiLock = try {
                    val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wm?.createWifiLock(mode, "myserver:NativeBackupWifiLock")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                } catch (_: Exception) { null }
                if (!isJobStopped()) {
                    val runner = BackupCycleRunner(appCtx, jobNotifier, AtomicReference(""))
                    runner.executeBackupCycle(manual = false, retryOnlyFailed = false)
                }
                isJobStopped()
            } finally {
                try { if (wifiLock?.isHeld == true) wifiLock.release() } catch (_: Exception) {}
                try { if (wakeLock?.isHeld == true) wakeLock.release() } catch (_: Exception) {}
                activeRunIsJob.set(false)
                runActive.set(false)
                val keepNotice = synchronized(statusLock) {
                    currentState in setOf("partial", "error", "auth_required")
                }
                if (!keepNotice) {
                    jobNotifier.cancelNotification()
                }
            }
        }

        fun requestStopFromJob() {
            if (activeRunIsJob.get()) {
                stopRequested.set(true)
                pauseRequested.set(false)
            }
        }
    }

    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val progressExecutor = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var scheduledFuture: ScheduledFuture<*>? = null
    private val notifMgr by lazy { getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }
    private val activeRouteRef = AtomicReference<String>("")
    @Volatile private var isInForeground: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout(startId)
    }

    private fun handleForegroundTimeout(startId: Int) {
        stopRequested.set(true)
        pauseRequested.set(false)
        appendLog("Backup stopped by Android foreground service time limit")
        synchronized(statusLock) {
            if (runActive.get()) currentState = "paused"
        }
        stopForegroundSafe(detachOnly = false)
        try { stopSelf(startId) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isInForeground = false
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
        val startedAsForeground = intent?.getBooleanExtra(EXTRA_STARTED_AS_FOREGROUND, false) == true
        val action = intent?.action ?: ACTION_SYNC_SCHEDULE
        val needsImmediateForeground = startedAsForeground ||
            action == ACTION_START_NOW ||
            action == ACTION_SCHEDULED_RUN ||
            action == ACTION_RETRY_FAILED
        if (needsImmediateForeground && !isInForeground) {
            val fgText = when (action) {
                ACTION_SCHEDULED_RUN -> "Checking scheduled backup..."
                ACTION_RETRY_FAILED -> "Retrying failed files..."
                ACTION_RESUME -> "Resuming backup..."
                else -> "Preparing native backup..."
            }
            val fgOk = startForegroundCompat(fgText, 0, 0)
            if (!fgOk && startedAsForeground) {
                stopForegroundSafe(detachOnly = false)
                try { stopSelf(startId) } catch (_: Exception) {}
                return START_NOT_STICKY
            }
        }
        when (action) {
            ACTION_PAUSE -> {
                pauseRequested.set(true)
                synchronized(statusLock) {
                    if (runActive.get()) currentState = "paused"
                }
                appendLog("Backup paused by user")
                updateNotification("Backup paused", currentFile, true)
                reportLiveProgressAsync(force = true)
                if (startedAsForeground && !runActive.get()) {
                    stopForegroundSafe(detachOnly = false)
                    try { stopSelf(startId) } catch (_: Exception) {}
                    return START_NOT_STICKY
                }
                return if (runActive.get()) START_STICKY else START_NOT_STICKY
            }
            ACTION_RESUME -> {
                pauseRequested.set(false)
                appendLog("Resuming backup...")
                if (!isInForeground) {
                    startForegroundCompat("Resuming backup...", 0, 0)
                }
                if (runActive.get()) {
                    synchronized(statusLock) { currentState = "uploading" }
                    updateNotification("Resuming backup...", currentFile, false)
                    reportLiveProgressAsync(force = true)
                } else {
                    triggerBackupRun(manual = true)
                }
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopRequested.set(true)
                pauseRequested.set(false)
                appendLog("Backup stop requested")
                synchronized(statusLock) {
                    if (!runActive.get()) currentState = "idle"
                }
                reportLiveProgressAsync(force = true, overrideState = "idle")
                cancelBackupNotification()
                if (!runActive.get()) {
                    try { stopSelf(startId) } catch (_: Exception) {}
                }
                return START_NOT_STICKY
            }
            ACTION_START_NOW -> {
                stopRequested.set(false)
                pauseRequested.set(false)
                if (!isInForeground) {
                    startForegroundCompat("Preparing native backup...", 0, 0)
                } else {
                    updateNotification("My-Server Backup", "Preparing native backup...", false, 0, 0)
                }
                triggerBackupRun(manual = true, retryOnlyFailed = false)
                return START_NOT_STICKY
            }
            ACTION_SCHEDULED_RUN -> {
                val activeKey = getActiveProfileKey(this)
                if (activeKey.isBlank()) {
                    syncPeriodicJobScheduler(this, forceReschedule = true)
                    if (!runActive.get()) {
                        cancelBackupNotification()
                        try { stopSelf(startId) } catch (_: Exception) {}
                    }
                    return START_NOT_STICKY
                }
                val cfg = getConfigJson(this)
                if (!cfg.optBoolean("enabled", false) || !cfg.optBoolean("hasAuthToken", false)) {
                    syncPeriodicJobScheduler(this)
                    if (!runActive.get()) {
                        cancelBackupNotification()
                        try { stopSelf(startId) } catch (_: Exception) {}
                    }
                    return START_NOT_STICKY
                }
                if (runActive.get()) {
                    return START_NOT_STICKY
                }
                val prefs = getProfilePrefs(this, activeKey)
                val intervalMin = cfg.optInt("intervalMinutes", 60).coerceIn(15, 1440).toLong()
                val cooldownMs = (intervalMin * 60_000L * 8L) / 10L
                val lastRun = maxOf(lastRunAt, prefs.getLong("lastRunAt", 0L))
                if (lastRun > 0L && (System.currentTimeMillis() - lastRun) < cooldownMs) {
                    cancelBackupNotification()
                    try { stopSelf(startId) } catch (_: Exception) {}
                    return START_NOT_STICKY
                }
                stopRequested.set(false)
                pauseRequested.set(false)
                if (!isInForeground) {
                    startForegroundCompat("Preparing scheduled backup...", 0, 0)
                } else {
                    updateNotification("My-Server Backup", "Preparing scheduled backup...", false, 0, 0)
                }
                triggerBackupRun(manual = false, retryOnlyFailed = false)
                return START_NOT_STICKY
            }
            ACTION_RETRY_FAILED -> {
                stopRequested.set(false)
                pauseRequested.set(false)
                if (!isInForeground) {
                    startForegroundCompat("Retrying failed files...", 0, 0)
                } else {
                    updateNotification("My-Server Backup", "Retrying failed files...", false, 0, 0)
                }
                triggerBackupRun(manual = true, retryOnlyFailed = true)
                return START_NOT_STICKY
            }
            ACTION_CLEAR_FAILED -> {
                clearFailedItems(this)
                reportLiveProgressAsync(force = true, overrideState = "idle")
                if (startedAsForeground && !runActive.get()) {
                    stopForegroundSafe(detachOnly = false)
                    try { stopSelf(startId) } catch (_: Exception) {}
                    return START_NOT_STICKY
                }
                if (!getConfigJson(this).optBoolean("enabled", false) && !runActive.get()) {
                    try { stopSelf(startId) } catch (_: Exception) {}
                }
                return START_NOT_STICKY
            }
            ACTION_SYNC_SCHEDULE -> {
                reschedulePeriodicIfEnabled()
                if (startedAsForeground && !runActive.get()) {
                    stopForegroundSafe(detachOnly = false)
                    try { stopSelf(startId) } catch (_: Exception) {}
                    return START_NOT_STICKY
                }
                if (!getConfigJson(this).optBoolean("enabled", false) && !runActive.get()) {
                    try { stopSelf(startId) } catch (_: Exception) {}
                }
                return START_NOT_STICKY
            }
            else -> {
                if (startedAsForeground && !runActive.get()) {
                    stopForegroundSafe(detachOnly = false)
                    try { stopSelf(startId) } catch (_: Exception) {}
                }
                return START_NOT_STICKY
            }
        }
    }

    private fun ensureChannel() = ensureChannel(this, notifMgr)

    private fun startForegroundCompat(text: String, progress: Int, max: Int): Boolean {
        return try {
            ensureChannel()
            val notif = buildNotification("My-Server Backup", text, progress, max, pauseRequested.get())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            isInForeground = true
            true
        } catch (_: Throwable) {
            isInForeground = false
            false
        }
    }

    private fun stopForegroundSafe(detachOnly: Boolean = false) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(if (detachOnly) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(!detachOnly)
            }
        } catch (_: Exception) {
        } finally {
            isInForeground = false
        }
    }

    private fun cancelBackupNotification() {
        stopForegroundSafe(detachOnly = false)
        try {
            notifMgr.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Int,
        max: Int,
        isPaused: Boolean,
        showControls: Boolean = true,
        ongoing: Boolean = runActive.get()
    ): Notification = buildBackupNotification(this, title, text, progress, max, isPaused, showControls, ongoing)

    private fun reportLiveProgressAsync(force: Boolean = false, overrideState: String? = null) {
        try {
            progressExecutor.execute {
                val noopNotifier = object : RunNotifier {
                    override fun startForeground(text: String, progress: Int, max: Int) {}
                    override fun stopForeground(detachOnly: Boolean) {}
                    override fun updateNotification(
                        title: String,
                        text: String,
                        isPaused: Boolean,
                        progress: Int,
                        max: Int,
                        showControls: Boolean,
                        ongoing: Boolean
                    ) {}
                    override fun cancelNotification() {}
                }
                BackupCycleRunner(applicationContext, noopNotifier, activeRouteRef)
                    .reportLiveProgress(force = force, overrideState = overrideState)
            }
        } catch (_: Exception) {
        }
    }

    private fun updateNotification(
        title: String,
        text: String,
        isPaused: Boolean,
        progress: Int = 0,
        max: Int = 0,
        showControls: Boolean = true,
        ongoing: Boolean = runActive.get()
    ) {
        try {
            notifMgr.notify(NOTIF_ID, buildNotification(title, text, progress, max, isPaused, showControls, ongoing))
        } catch (_: Exception) {
        }
    }

    private fun reschedulePeriodicIfEnabled() {
        try {
            scheduledFuture?.cancel(false)
            scheduledFuture = null
        } catch (_: Exception) {
        }
        syncPeriodicJobScheduler(this)
    }

    @Suppress("DEPRECATION")
    private fun triggerBackupRun(manual: Boolean, retryOnlyFailed: Boolean = false) {
        if (!runActive.compareAndSet(false, true)) return
        workerExecutor.execute {
            var wakeLock: PowerManager.WakeLock? = null
            var wifiLock: WifiManager.WifiLock? = null
            try {
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "myserver:NativeBackupWakeLock")?.apply {
                        setReferenceCounted(false)
                        acquire(60 * 60 * 1000L)
                    }
                } catch (_: Exception) {
                }
                try {
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm?.createWifiLock(mode, "myserver:NativeBackupWifiLock")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                } catch (_: Exception) {
                }
                activeRunIsJob.set(false)
                val serviceNotifier = object : RunNotifier {
                    override fun startForeground(text: String, progress: Int, max: Int) {
                        startForegroundCompat(text, progress, max)
                    }

                    override fun stopForeground(detachOnly: Boolean) {
                        stopForegroundSafe(detachOnly)
                    }

                    override fun updateNotification(
                        title: String,
                        text: String,
                        isPaused: Boolean,
                        progress: Int,
                        max: Int,
                        showControls: Boolean,
                        ongoing: Boolean
                    ) {
                        this@NativeBackupService.updateNotification(title, text, isPaused, progress, max, showControls, ongoing)
                    }

                    override fun cancelNotification() {
                        cancelBackupNotification()
                    }
                }
                BackupCycleRunner(applicationContext, serviceNotifier, activeRouteRef)
                    .executeBackupCycle(manual, retryOnlyFailed)
            } finally {
                try {
                    if (wifiLock?.isHeld == true) wifiLock.release()
                } catch (_: Exception) {
                }
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {
                }
                runActive.set(false)
                val keepNotice = synchronized(statusLock) {
                    currentState in setOf("partial", "error", "auth_required") ||
                        (manual && currentState in setOf("waiting_wifi", "waiting_charging"))
                }
                if (keepNotice) {
                    stopForegroundSafe(detachOnly = true)
                } else {
                    cancelBackupNotification()
                }
                if (!runActive.get()) {
                    try { stopSelf() } catch (_: Exception) {}
                }
            }
        }
    }

    private class BackupCycleRunner(
        private val ctx: Context,
        private val notifier: RunNotifier,
        private val activeRouteRef: AtomicReference<String>
    ) {
        @Volatile private var lastProgressSentAt: Long = 0L

        private fun isOnWifi(): Boolean {
            return try {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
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
                val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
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

        private fun isProfileMismatch(runProfileKey: String): Boolean {
            return runProfileKey.isBlank() || getActiveProfileKey(ctx) != runProfileKey
        }

        fun executeBackupCycle(manual: Boolean, retryOnlyFailed: Boolean = false) {
            val runProfileKey = getActiveProfileKey(ctx)
            if (runProfileKey.isBlank()) {
                notifier.cancelNotification()
                return
            }
            val prefs = getProfilePrefs(ctx, runProfileKey)
            val cfg = getConfigJson(ctx)
            val serverUrl = cfg.optString("serverUrl", "").trim().trimEnd('/')
            val fallbackUrl = cfg.optString("fallbackServerUrl", "").trim().trimEnd('/')
            val token = loadDecryptedToken(ctx, runProfileKey)

            if (serverUrl.isEmpty() || token.isEmpty()) {
                synchronized(statusLock) {
                    currentState = "auth_required"
                    lastError = "Sign in to a MyServer backend first."
                }
                appendLog("Skipped: missing server URL or session token")
                notifier.cancelNotification()
                return
            }

            if (cfg.optBoolean("wifiOnly", true) && !isOnWifi()) {
                synchronized(statusLock) {
                    currentState = "waiting_wifi"
                    lastError = "Waiting for Wi-Fi connection (Wi-Fi only enabled)."
                }
                appendLog("Waiting for Wi-Fi network...")
                if (manual) {
                    notifier.stopForeground(detachOnly = false)
                    notifier.updateNotification("My-Server Backup", "Waiting for Wi-Fi...", false, 0, 0, showControls = false, ongoing = false)
                } else {
                    notifier.cancelNotification()
                }
                return
            }

            if (cfg.optBoolean("chargingOnly", false) && !isCharging()) {
                synchronized(statusLock) {
                    currentState = "waiting_charging"
                    lastError = "Waiting for device charger (Charging only enabled)."
                }
                appendLog("Waiting for charger...")
                if (manual) {
                    notifier.stopForeground(detachOnly = false)
                    notifier.updateNotification("My-Server Backup", "Waiting for charger...", false, 0, 0, showControls = false, ongoing = false)
                } else {
                    notifier.cancelNotification()
                }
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
            if (!retryOnlyFailed && sourceDirs.isEmpty()) {
                synchronized(statusLock) {
                    currentState = "error"
                    lastError = "Select at least one valid phone folder."
                }
                appendLog("Error: no readable source folders configured")
                notifier.cancelNotification()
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
            activeWorkerFiles.clear()
            notifier.startForeground(
                if (retryOnlyFailed) "Preparing failed files..." else "Scanning selected folders...",
                0,
                0
            )
            appendLog(
                if (retryOnlyFailed) "Retrying failed backup queue..."
                else "Starting scan across ${sourceDirs.size} folder(s)"
            )

            val initialRoute = resolveReachableBase(serverUrl, fallbackUrl, token)
            activeRouteRef.set(initialRoute)
            appendLog("Using route: $initialRoute")

            val preserveStructure = cfg.optBoolean("preserveStructure", true)
            val includeVideos = cfg.optBoolean("includeVideos", true)
            val targetFolder = cfg.optString("targetFolder", defaultTargetFolder()).ifEmpty { defaultTargetFolder() }
            val deviceId = cfg.optString("deviceId", getOrCreateDeviceId(ctx))
            val savedCanonicalTaskId = prefs.getString("lastCanonicalTaskId", "")?.trim().orEmpty()
            val devPart = deviceId.replace(Regex("[^A-Za-z0-9_-]"), "").take(16).ifEmpty { "android" }
            val profPart = sanitizeProfileHash(runProfileKey).take(8)
            var taskId = savedCanonicalTaskId.ifEmpty { "android_backup_${devPart}" }
            val fallbackTaskId = "android_backup_${devPart}_${profPart}"
            appendLog("Identity: deviceId=$deviceId, taskId=$taskId, target=$targetFolder", ctx, runProfileKey)
            livePrimaryUrl = serverUrl
            liveFallbackUrl = fallbackUrl
            liveToken = token
            liveDeviceId = deviceId
            liveTaskId = taskId
            reportLiveProgress(force = true)

            val scanned = if (retryOnlyFailed) {
                buildRetryQueueFromFailedItems(runProfileKey)
            } else {
                scanLocalFiles(sourceDirs, preserveStructure, includeVideos)
            }
            if (stopRequested.get() || isProfileMismatch(runProfileKey)) {
                if (!isProfileMismatch(runProfileKey)) {
                    synchronized(statusLock) { currentState = "idle" }
                    reportLiveProgress(force = true, overrideState = "idle")
                }
                notifier.cancelNotification()
                return
            }

            synchronized(statusLock) {
                filesTotal = scanned.size
                bytesTotal.set(scanned.sumOf { it.fileSize })
            }
            appendLog("Found ${scanned.size} file(s) to verify")
            if (scanned.isEmpty()) {
                markRunComplete(prefs, runProfileKey)
                return
            }

            val (canonicalDeviceId, effectiveTaskId) = try {
                registerDeviceAndTask(serverUrl, fallbackUrl, token, deviceId, taskId, fallbackTaskId, targetFolder)
            } catch (e: Exception) {
                val friendly = friendlyMessageFromException(e)
                val isAuth = e is BackupHttpException && e.httpCode == 401
                synchronized(statusLock) {
                    currentState = if (isAuth) "auth_required" else "error"
                    lastError = friendly
                    persistSummaryLocked(prefs)
                }
                appendLog("Task setup failed: $friendly", ctx, runProfileKey)
                notifier.stopForeground(detachOnly = false)
                notifier.updateNotification(
                    if (isAuth) "My-Server Backup" else "My-Server Backup Error",
                    friendly,
                    isPaused = false,
                    progress = 0,
                    max = 0,
                    showControls = false,
                    ongoing = false
                )
                reportLiveProgress(force = true)
                return
            }
            taskId = effectiveTaskId
            liveDeviceId = canonicalDeviceId
            liveTaskId = taskId
            prefs.edit().putString("lastCanonicalTaskId", taskId).apply()
            appendLog("Registered: canonicalDeviceId=$canonicalDeviceId, taskId=$taskId", ctx, runProfileKey)
            reportLiveProgress(force = true)

            // Hash & deduplicate in batches using persistent local SHA-256 cache
            val uploadQueue = mutableListOf<ScanItem>()
            synchronized(statusLock) { currentState = "hashing" }
            var cacheHits = 0
            var hashCacheDirty = false
            var idx = 0
            while (idx < scanned.size) {
                if (stopRequested.get() || isProfileMismatch(runProfileKey)) {
                    if (hashCacheDirty) saveHashCache(ctx)
                    if (!isProfileMismatch(runProfileKey)) {
                        synchronized(statusLock) { currentState = "idle" }
                        reportLiveProgress(force = true, overrideState = "idle")
                    }
                    notifier.cancelNotification()
                    return
                }
                waitWhilePaused()
                if (stopRequested.get() || isProfileMismatch(runProfileKey)) {
                    if (hashCacheDirty) saveHashCache(ctx)
                    if (!isProfileMismatch(runProfileKey)) {
                        synchronized(statusLock) { currentState = "idle" }
                        reportLiveProgress(force = true, overrideState = "idle")
                    }
                    notifier.cancelNotification()
                    return
                }
                val end = minOf(idx + HASH_BATCH_SIZE, scanned.size)
                val batch = scanned.subList(idx, end)
                for (item in batch) {
                    if (stopRequested.get() || isProfileMismatch(runProfileKey)) {
                        if (hashCacheDirty) saveHashCache(ctx)
                        notifier.cancelNotification()
                        return
                    }
                    synchronized(statusLock) { currentFile = item.file.name }
                    reportLiveProgress(force = false)
                    try {
                        val cached = getCachedSha256(ctx, item.file)
                        if (cached != null) {
                            item.sha256 = cached
                            cacheHits++
                        } else {
                            val computed = sha256File(item.file)
                            item.sha256 = computed
                            putCachedSha256(ctx, item.file, computed)
                            hashCacheDirty = true
                        }
                    } catch (e: Exception) {
                        val reason = friendlyMessageFromException(e)
                        synchronized(statusLock) {
                            filesFailed++
                            lastError = reason
                        }
                        recordFailedItem(ctx, item.file, item.relativePath, reason, runProfileKey)
                        appendLog("Hash error (${item.file.name}): $reason")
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
                                removeFailedItem(ctx, item.file.absolutePath, runProfileKey)
                                synchronized(statusLock) {
                                    filesSkipped++
                                    bytesUploaded.addAndGet(item.fileSize)
                                }
                            }
                        }
                    } catch (e: BackupHttpException) {
                        if (hashCacheDirty) saveHashCache(ctx)
                        val msg = friendlyMessageFromException(e)
                        val isAuth = e.httpCode == 401
                        val errText = if (isAuth || e.httpCode == 403) msg else "Deduplication check failed; stopped safely to prevent duplicate uploads ($msg)."
                        synchronized(statusLock) {
                            currentState = if (isAuth) "auth_required" else "error"
                            lastError = errText
                            persistSummaryLocked(prefs)
                        }
                        appendLog(
                            if (isAuth) "Authentication required: $msg"
                            else if (e.httpCode == 403) "Access denied: $msg"
                            else "Dedup check failed (aborted safely, no re-upload): $msg",
                            ctx,
                            runProfileKey
                        )
                        notifier.stopForeground(detachOnly = false)
                        notifier.updateNotification(
                            if (isAuth) "My-Server Backup" else "My-Server Backup Error",
                            errText,
                            isPaused = false,
                            progress = 0,
                            max = 0,
                            showControls = false,
                            ongoing = false
                        )
                        reportLiveProgress(force = true)
                        return
                    } catch (e: Exception) {
                        if (hashCacheDirty) saveHashCache(ctx)
                        val msg = friendlyMessageFromException(e)
                        val errText = "Deduplication check failed; stopped safely to prevent duplicate uploads ($msg)."
                        synchronized(statusLock) {
                            currentState = "error"
                            lastError = errText
                            persistSummaryLocked(prefs)
                        }
                        appendLog("Dedup check failed (aborted safely, no re-upload): $msg", ctx, runProfileKey)
                        notifier.stopForeground(detachOnly = false)
                        notifier.updateNotification(
                            "My-Server Backup Error",
                            errText,
                            isPaused = false,
                            progress = 0,
                            max = 0,
                            showControls = false,
                            ongoing = false
                        )
                        reportLiveProgress(force = true)
                        return
                    }
                }
                reportLiveProgress(force = false)
                idx = end
            }
            if (hashCacheDirty) {
                saveHashCache(ctx)
            }
            if (cacheHits > 0) {
                appendLog("Hash cache hit for $cacheHits file(s)")
            }

            appendLog("${filesSkipped} unchanged file(s) skipped, ${uploadQueue.size} queued for upload", ctx, runProfileKey)
            if (uploadQueue.isEmpty()) {
                markRunComplete(prefs, runProfileKey)
                return
            }

            synchronized(statusLock) { currentState = "uploading" }
            reportLiveProgress(force = true)
            val totalUploadItems = scanned.size
            val activeChunkBytes = if (isLanHost(activeRouteRef.get())) CHUNK_SIZE_LAN_BYTES else CHUNK_SIZE_WAN_BYTES
            appendLog("Transfer mode: ${if (activeChunkBytes == CHUNK_SIZE_LAN_BYTES) "4 MB LAN" else "2 MB WAN"}, ${if (uploadQueue.size > 1) MAX_UPLOAD_WORKERS else 1}x worker(s)")

            val queue = ConcurrentLinkedQueue(uploadQueue)
            val workerCount = if (uploadQueue.size <= 1) 1 else MAX_UPLOAD_WORKERS
            val uploadPool = Executors.newFixedThreadPool(workerCount)
            val failFastAbort = AtomicBoolean(false)
            val wifiPausedMidRun = AtomicBoolean(false)
            val chargingPausedMidRun = AtomicBoolean(false)
            val workers = ArrayList<Future<*>>(workerCount)

            for (wIdx in 0 until workerCount) {
                workers.add(uploadPool.submit {
                    while (!stopRequested.get() && !failFastAbort.get() && !isProfileMismatch(runProfileKey)) {
                        waitWhilePaused()
                        if (stopRequested.get() || failFastAbort.get() || isProfileMismatch(runProfileKey)) break
                        if (cfg.optBoolean("wifiOnly", true) && !isOnWifi()) {
                            if (wifiPausedMidRun.compareAndSet(false, true)) {
                                failFastAbort.set(true)
                                synchronized(statusLock) {
                                    currentState = "waiting_wifi"
                                    lastError = "Wi-Fi lost; backup paused until Wi-Fi reconnects."
                                }
                                appendLog("Paused: Wi-Fi disconnected mid-transfer")
                                reportLiveProgress(force = true)
                            }
                            break
                        }
                        if (cfg.optBoolean("chargingOnly", false) && !isCharging()) {
                            if (chargingPausedMidRun.compareAndSet(false, true)) {
                                failFastAbort.set(true)
                                synchronized(statusLock) {
                                    currentState = "waiting_charging"
                                    lastError = "Charger disconnected; backup paused until charging resumes."
                                }
                                appendLog("Paused: charger disconnected mid-transfer")
                                reportLiveProgress(force = true)
                            }
                            break
                        }
                        val item = queue.poll() ?: break
                        val doneCount = synchronized(statusLock) {
                            currentFile = item.file.name
                            filesUploaded + filesSkipped + 1
                        }
                        activeWorkerFiles[wIdx] = JSONObject().apply {
                            put("worker", wIdx)
                            put("name", item.file.name)
                            put("pct", 0)
                            put("state", "uploading")
                        }
                        notifier.updateNotification(
                            "Backing up ($doneCount/$totalUploadItems)",
                            item.file.name,
                            false,
                            doneCount,
                            totalUploadItems
                        )
                        reportLiveProgress(force = false)
                        try {
                            uploadItemWithRecovery(serverUrl, fallbackUrl, token, taskId, item, activeChunkBytes, wIdx, runProfileKey)
                            removeFailedItem(ctx, item.file.absolutePath, runProfileKey)
                            synchronized(statusLock) { filesUploaded++ }
                            appendLog("Uploaded: ${item.relativePath}")
                            reportLiveProgress(force = false)
                        } catch (e: BackupHttpException) {
                            if (!isProfileMismatch(runProfileKey)) {
                                val reason = friendlyMessageFromException(e)
                                recordFailedItem(ctx, item.file, item.relativePath, reason, runProfileKey)
                                if (e.httpCode == 401 || e.httpCode == 403) {
                                    if (failFastAbort.compareAndSet(false, true)) {
                                        val isAuth = e.httpCode == 401
                                        synchronized(statusLock) {
                                            filesFailed++
                                            currentState = if (isAuth) "auth_required" else "error"
                                            lastError = reason
                                            speedBps.set(0L)
                                        }
                                        appendLog("Backup paused (${item.file.name}): $reason")
                                        notifier.stopForeground(detachOnly = false)
                                        notifier.updateNotification(
                                            if (isAuth) "My-Server Backup" else "My-Server Backup Error",
                                            reason,
                                            false,
                                            0,
                                            0,
                                            showControls = false,
                                            ongoing = false
                                        )
                                        reportLiveProgress(force = true)
                                    }
                                    break
                                }
                                if (e.httpCode == 507) {
                                    if (failFastAbort.compareAndSet(false, true)) {
                                        synchronized(statusLock) {
                                            filesFailed++
                                            currentState = "error"
                                            lastError = reason
                                            speedBps.set(0L)
                                        }
                                        appendLog("Backup stopped (${item.file.name}): $reason")
                                        notifier.stopForeground(detachOnly = false)
                                        notifier.updateNotification("My-Server Backup Error", reason, false, 0, 0, showControls = false, ongoing = false)
                                        reportLiveProgress(force = true)
                                    }
                                    break
                                }
                                synchronized(statusLock) {
                                    filesFailed++
                                    lastError = reason
                                }
                                appendLog("Failed (${item.file.name}): $reason")
                                reportLiveProgress(force = false)
                            }
                        } catch (e: Exception) {
                            val reason = friendlyMessageFromException(e)
                            if (!stopRequested.get() && !isProfileMismatch(runProfileKey)) {
                                recordFailedItem(ctx, item.file, item.relativePath, reason, runProfileKey)
                                synchronized(statusLock) {
                                    filesFailed++
                                    lastError = reason
                                }
                                appendLog("Failed (${item.file.name}): $reason")
                                reportLiveProgress(force = false)
                            }
                        } finally {
                            activeWorkerFiles.remove(wIdx)
                        }
                    }
                })
            }

            try {
                for (f in workers) {
                    try {
                        f.get()
                    } catch (_: Exception) {
                    }
                }
            } finally {
                activeWorkerFiles.clear()
                uploadPool.shutdownNow()
            }

            if (isProfileMismatch(runProfileKey)) {
                notifier.cancelNotification()
                return
            }
            if (stopRequested.get()) {
                synchronized(statusLock) { currentState = "idle" }
                reportLiveProgress(force = true, overrideState = "idle")
                notifier.cancelNotification()
                return
            }
            if (failFastAbort.get()) {
                speedBps.set(0L)
                return
            }
            speedBps.set(0L)
            markRunComplete(prefs, runProfileKey)
        }

        private fun buildRetryQueueFromFailedItems(profileKey: String): List<ScanItem> {
            val arr = loadFailedItemsArray(ctx, profileKey)
            val out = mutableListOf<ScanItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val abs = obj.optString("path", "").trim()
                val rel = obj.optString("relativePath", "").trim()
                if (abs.isEmpty() || rel.isEmpty()) continue
                val f = File(abs)
                if (!f.exists() || !f.isFile || f.length() <= 0L) {
                    removeFailedItem(ctx, abs, profileKey)
                    continue
                }
                val mtimeSec = (f.lastModified() / 1000L).coerceAtLeast(0L)
                out.add(ScanItem(f, rel, f.length(), mtimeSec))
            }
            return out
        }

        private fun uploadItemWithRecovery(
            primaryBase: String,
            fallbackBase: String,
            token: String,
            taskId: String,
            item: ScanItem,
            chunkSizeBytes: Int,
            workerIdx: Int = -1,
            runProfileKey: String = ""
        ) {
            try {
                uploadItemChunked(primaryBase, fallbackBase, token, taskId, item, chunkSizeBytes, forceReset = false, workerIdx = workerIdx, runProfileKey = runProfileKey)
            } catch (e: BackupHttpException) {
                if (e.httpCode == 400 && !stopRequested.get() && !isProfileMismatch(runProfileKey)) {
                    appendLog("Resetting stale session for ${item.file.name}")
                    val freshHash = sha256File(item.file)
                    item.sha256 = freshHash
                    putCachedSha256(ctx, item.file, freshHash)
                    saveHashCache(ctx)
                    uploadItemChunked(primaryBase, fallbackBase, token, taskId, item, chunkSizeBytes, forceReset = true, workerIdx = workerIdx, runProfileKey = runProfileKey)
                } else {
                    throw e
                }
            }
        }

        private fun markRunComplete(prefs: android.content.SharedPreferences, runProfileKey: String) {
            if (isProfileMismatch(runProfileKey)) {
                notifier.cancelNotification()
                return
            }
            val now = System.currentTimeMillis()
            synchronized(statusLock) {
                if (filesFailed == 0) {
                    lastSuccessAt = now
                    prefs.edit().putLong("lastSuccessAt", now).apply()
                    currentState = "completed"
                    lastError = ""
                } else if (filesUploaded > 0 || filesSkipped > 0) {
                    lastSuccessAt = now
                    prefs.edit().putLong("lastSuccessAt", now).apply()
                    currentState = "partial"
                    if (lastError.isBlank()) {
                        lastError = "$filesFailed file(s) failed to back up."
                    }
                } else {
                    currentState = "error"
                }
                currentFile = ""
                speedBps.set(0L)
                persistSummaryLocked(prefs)
            }
            val summary = "$filesUploaded uploaded, $filesSkipped skipped" + if (filesFailed > 0) ", $filesFailed failed" else ""
            appendLog("Backup finished: $summary", ctx, runProfileKey)
            if (filesFailed > 0) {
                notifier.stopForeground(detachOnly = true)
                notifier.updateNotification(
                    "My-Server Backup Needs Attention",
                    "$filesFailed file(s) failed to back up.",
                    isPaused = false,
                    progress = 0,
                    max = 0,
                    showControls = false,
                    ongoing = false
                )
            } else {
                notifier.cancelNotification()
            }
            reportLiveProgress(force = true)
        }

        fun reportLiveProgress(force: Boolean = false, overrideState: String? = null) {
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
            val nowScanMs = System.currentTimeMillis()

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
                        val mtimeMs = f.lastModified()
                        if (mtimeMs > 0L && (nowScanMs - mtimeMs) < STABILIZATION_WINDOW_MS) continue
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
                        val mtimeSec = (mtimeMs / 1000L).coerceAtLeast(0L)
                        results.add(ScanItem(f, rel, f.length(), mtimeSec))
                        synchronized(statusLock) { filesScanned = results.size }
                    }
                }
            }

            for (dir in sourceDirs) {
                walk(dir, dir)
            }
            val finalResults = disambiguateCollidingRelativePaths(results)
            // Newest media first so recent photos appear in Gallery right away
            finalResults.sortByDescending { it.mtimeSec }
            return finalResults
        }

        private fun disambiguateCollidingRelativePaths(items: MutableList<ScanItem>): MutableList<ScanItem> {
            val relCounts = HashMap<String, Int>(items.size)
            for (item in items) {
                val key = item.relativePath.lowercase(Locale.ROOT)
                relCounts[key] = (relCounts[key] ?: 0) + 1
            }
            if (relCounts.values.none { it > 1 }) {
                return items
            }
            val usedLower = HashSet<String>(items.size)
            for (item in items) {
                val key = item.relativePath.lowercase(Locale.ROOT)
                if ((relCounts[key] ?: 0) == 1) {
                    usedLower.add(key)
                }
            }
            val sortedItems = items.sortedBy { it.file.absolutePath }
            val resolved = ArrayList<ScanItem>(items.size)
            for (item in sortedItems) {
                val key = item.relativePath.lowercase(Locale.ROOT)
                if ((relCounts[key] ?: 0) <= 1) {
                    resolved.add(item)
                    continue
                }
                val slashIdx = item.relativePath.lastIndexOf('/')
                val dirPart = if (slashIdx >= 0) item.relativePath.substring(0, slashIdx + 1) else ""
                val baseName = if (slashIdx >= 0) item.relativePath.substring(slashIdx + 1) else item.relativePath
                val dotIdx = baseName.lastIndexOf('.')
                val stem = if (dotIdx > 0) baseName.substring(0, dotIdx) else baseName
                val ext = if (dotIdx > 0) baseName.substring(dotIdx) else ""
                val parentRaw = (item.file.parentFile?.absolutePath ?: item.file.absolutePath).lowercase(Locale.ROOT)
                val parentBytes = parentRaw.toByteArray(Charsets.UTF_8)
                val dirHash = sha256Bytes(parentBytes, parentBytes.size).take(6)
                var candidate = "$dirPart${stem}_$dirHash$ext"
                var suffix = 2
                while (usedLower.contains(candidate.lowercase(Locale.ROOT))) {
                    candidate = "$dirPart${stem}_${dirHash}_$suffix$ext"
                    suffix++
                }
                usedLower.add(candidate.lowercase(Locale.ROOT))
                resolved.add(item.copy(relativePath = candidate))
            }
            return resolved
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
            bodyJson: JSONObject?,
            readTimeoutMs: Int = 30000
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
                        readTimeout = readTimeoutMs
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
                    if (code in listOf(429, 502, 503, 504) && candidates.size > 1) {
                        lastEx = BackupHttpException(code, rawResp, parseFriendlyError(code, rawResp))
                        continue
                    }
                    if (code !in 200..299) {
                        throw BackupHttpException(code, rawResp, parseFriendlyError(code, rawResp))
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
            fallbackTaskId: String,
            targetFolder: String
        ): Pair<String, String> {
            val devName = (Build.MODEL ?: "Android Phone").trim().ifEmpty { "Android Phone" }
            val appVer = try {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0.1"
            } catch (_: Exception) {
                "1.0.1"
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
            return try {
                val taskResp = executeJsonRequest(primaryBase, fallbackBase, token, "POST", "/api/v1/tasks", taskPayload)
                val serverTaskId = taskResp.optString("task_id", taskId).trim().ifEmpty { taskId }
                canonicalDeviceId to serverTaskId
            } catch (e: BackupHttpException) {
                val isFolderAclDenied = e.rawBody.contains("disk atau folder", ignoreCase = true) ||
                    e.rawBody.contains("di luar hak akses", ignoreCase = true)
                if (e.httpCode == 403 && fallbackTaskId != taskId && !isFolderAclDenied) {
                    val fallbackPayload = JSONObject().apply {
                        put("task_id", fallbackTaskId)
                        put("device_id", canonicalDeviceId)
                        put("task_name", "$devName Backup")
                        put("target_folder", targetFolder)
                        put("sync_mode", "one_way")
                    }
                    val fbResp = executeJsonRequest(primaryBase, fallbackBase, token, "POST", "/api/v1/tasks", fallbackPayload)
                    val serverTaskId = fbResp.optString("task_id", fallbackTaskId).trim().ifEmpty { fallbackTaskId }
                    canonicalDeviceId to serverTaskId
                } else {
                    throw e
                }
            }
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
            val backoffsMs = longArrayOf(1500L, 3000L, 6000L)
            var resp: JSONObject? = null
            var lastErr: Exception? = null
            for (attempt in 0..2) {
                try {
                    resp = executeJsonRequest(
                        primaryBase,
                        fallbackBase,
                        token,
                        "POST",
                        "/api/v1/backup/check-hashes",
                        payload,
                        readTimeoutMs = 90000
                    )
                    break
                } catch (e: BackupHttpException) {
                    if (e.httpCode == 401 || e.httpCode == 403 || e.httpCode == 404 || e.httpCode == 400) {
                        throw e
                    }
                    lastErr = e
                } catch (e: Exception) {
                    lastErr = e
                }
                if (attempt < 2 && !stopRequested.get()) {
                    appendLog("check-hashes retry ${attempt + 1}/3: ${lastErr?.message ?: "timeout"}")
                    try { Thread.sleep(backoffsMs[attempt]) } catch (_: InterruptedException) { break }
                }
            }
            val finalResp = resp ?: throw (lastErr ?: RuntimeException("check-hashes failed"))
            if (!finalResp.has("needed_files") && !finalResp.has("missing_or_modified")) {
                throw RuntimeException("Invalid deduplication response from server")
            }
            if (finalResp.has("total_checked")) {
                val checkedCount = finalResp.optInt("total_checked", -1)
                if (checkedCount != batch.size) {
                    throw RuntimeException("Deduplication count mismatch from server ($checkedCount vs ${batch.size})")
                }
            }
            val out = HashSet<String>()
            val neededArr = finalResp.optJSONArray("needed_files")
            if (neededArr != null) {
                for (i in 0 until neededArr.length()) {
                    val obj = neededArr.optJSONObject(i)
                    val rel = obj?.optString("relative_path", "") ?: neededArr.optString(i, "")
                    if (rel.isNotEmpty()) out.add(rel)
                }
                return out
            }
            val legacyArr = finalResp.optJSONArray("missing_or_modified")
            if (legacyArr != null) {
                for (i in 0 until legacyArr.length()) {
                    val rel = legacyArr.optString(i, "")
                    if (rel.isNotEmpty()) out.add(rel)
                }
                return out
            }
            throw RuntimeException("Invalid deduplication payload from server")
        }

        private fun uploadItemChunked(
            primaryBase: String,
            fallbackBase: String,
            token: String,
            taskId: String,
            item: ScanItem,
            chunkSizeBytes: Int,
            forceReset: Boolean = false,
            workerIdx: Int = -1,
            runProfileKey: String = ""
        ) {
            val totalChunks = ((item.fileSize + chunkSizeBytes - 1L) / chunkSizeBytes).toInt().coerceAtLeast(1)
            val initPayload = JSONObject().apply {
                put("task_id", taskId)
                put("relative_path", item.relativePath)
                put("file_size", item.fileSize)
                put("file_hash", item.sha256)
                put("total_chunks", totalChunks)
                put("force_reset", forceReset)
            }
            val initResp = executeBackupStepWithRetry(
                label = "init-upload",
                itemName = item.file.name,
                primaryBase = primaryBase,
                fallbackBase = fallbackBase,
                token = token,
                path = "/api/v1/backup/init-upload",
                payload = initPayload,
                readTimeoutMs = 30000,
                runProfileKey = runProfileKey
            )
            val uploadId = initResp.optString("upload_id", "").trim()
            if (uploadId.isEmpty()) throw RuntimeException("Server did not return upload_id")

            val alreadyUploaded = HashSet<Int>()
            val uploadedArr = initResp.optJSONArray("uploaded_chunks")
            if (uploadedArr != null) {
                for (i in 0 until uploadedArr.length()) {
                    alreadyUploaded.add(uploadedArr.optInt(i, -1))
                }
            }

            val buf = ByteArray(chunkSizeBytes)
            var totalBytesRead = 0L
            FileInputStream(item.file).use { fis ->
                for (chunkIdx in 0 until totalChunks) {
                    if (stopRequested.get() || (runProfileKey.isNotEmpty() && isProfileMismatch(runProfileKey))) throw RuntimeException("Backup stopped")
                    waitWhilePaused()
                    if (stopRequested.get() || (runProfileKey.isNotEmpty() && isProfileMismatch(runProfileKey))) throw RuntimeException("Backup stopped")

                    var offset = 0
                    while (offset < chunkSizeBytes) {
                        val read = fis.read(buf, offset, chunkSizeBytes - offset)
                        if (read <= 0) break
                        offset += read
                    }
                    if (offset <= 0) break
                    totalBytesRead += offset.toLong()

                    if (alreadyUploaded.contains(chunkIdx)) {
                        bytesUploaded.addAndGet(offset.toLong())
                        if (workerIdx >= 0) {
                            val wPct = ((totalBytesRead * 100L) / item.fileSize.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                            activeWorkerFiles[workerIdx] = JSONObject().apply {
                                put("worker", workerIdx)
                                put("name", item.file.name)
                                put("pct", wPct)
                                put("state", "uploading")
                            }
                        }
                        continue
                    }
                    val chunkHash = sha256Bytes(buf, offset)
                    postChunkWithRetry(primaryBase, fallbackBase, token, uploadId, chunkIdx, chunkHash, buf, offset)
                    if (workerIdx >= 0) {
                        val wPct = ((totalBytesRead * 100L) / item.fileSize.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                        activeWorkerFiles[workerIdx] = JSONObject().apply {
                            put("worker", workerIdx)
                            put("name", item.file.name)
                            put("pct", wPct)
                            put("state", "uploading")
                        }
                    }
                    reportLiveProgress(force = false)
                }
            }
            if (totalBytesRead != item.fileSize) {
                throw RuntimeException("File changed on device during upload")
            }

            val commitPayload = JSONObject().apply {
                put("upload_id", uploadId)
                put("modified_time", item.mtimeSec)
            }
            val commitTimeoutMs = (60_000L + (item.fileSize / (1024L * 1024L)) * 250L)
                .coerceIn(60_000L, 300_000L)
                .toInt()
            executeBackupStepWithRetry(
                label = "commit-file",
                itemName = item.file.name,
                primaryBase = primaryBase,
                fallbackBase = fallbackBase,
                token = token,
                path = "/api/v1/backup/commit-file",
                payload = commitPayload,
                readTimeoutMs = commitTimeoutMs,
                runProfileKey = runProfileKey
            )
        }

        private fun executeBackupStepWithRetry(
            label: String,
            itemName: String,
            primaryBase: String,
            fallbackBase: String,
            token: String,
            path: String,
            payload: JSONObject,
            readTimeoutMs: Int,
            runProfileKey: String
        ): JSONObject {
            val backoffsMs = longArrayOf(1500L, 4000L)
            var lastErr: Exception? = null
            for (attempt in 0..backoffsMs.size) {
                if (stopRequested.get() || (runProfileKey.isNotEmpty() && isProfileMismatch(runProfileKey))) {
                    throw RuntimeException("Backup stopped")
                }
                waitWhilePaused()
                if (stopRequested.get() || (runProfileKey.isNotEmpty() && isProfileMismatch(runProfileKey))) {
                    throw RuntimeException("Backup stopped")
                }
                try {
                    return executeJsonRequest(primaryBase, fallbackBase, token, "POST", path, payload, readTimeoutMs = readTimeoutMs)
                } catch (e: BackupHttpException) {
                    val retryable = (e.httpCode == 429 || (e.httpCode in 500..599 && e.httpCode != 507))
                    if (!retryable || attempt >= backoffsMs.size) {
                        throw e
                    }
                    lastErr = e
                } catch (e: java.io.IOException) {
                    if (attempt >= backoffsMs.size) {
                        throw e
                    }
                    lastErr = e
                }
                val delayMs = backoffsMs[attempt] + (System.nanoTime() and 0xFFL)
                appendLog("$label retry ${attempt + 1}/${backoffsMs.size} for $itemName")
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    throw RuntimeException("Backup stopped")
                }
            }
            throw lastErr ?: RuntimeException("$label failed for $itemName")
        }

        private fun postChunkWithRetry(
            primaryBase: String,
            fallbackBase: String,
            token: String,
            uploadId: String,
            chunkIndex: Int,
            chunkHash: String,
            data: ByteArray,
            length: Int
        ) {
            val backoffsMs = longArrayOf(1000L, 3000L, 7000L)
            var lastErr: Exception? = null
            for (attempt in 0..MAX_CHUNK_RETRIES) {
                if (stopRequested.get()) throw RuntimeException("Backup stopped")
                waitWhilePaused()
                if (stopRequested.get()) throw RuntimeException("Backup stopped")
                try {
                    val t0 = System.nanoTime()
                    postChunkMultipart(primaryBase, fallbackBase, token, uploadId, chunkIndex, chunkHash, data, length)
                    val elapsedSec = ((System.nanoTime() - t0).coerceAtLeast(1_000_000L)) / 1e9
                    speedBps.set((length / elapsedSec).toLong())
                    bytesUploaded.addAndGet(length.toLong())
                    return
                } catch (e: BackupHttpException) {
                    val retryable = (e.httpCode == 429 || (e.httpCode in 500..599 && e.httpCode != 507))
                    if (!retryable || attempt >= MAX_CHUNK_RETRIES) {
                        throw e
                    }
                    lastErr = e
                } catch (e: java.io.IOException) {
                    if (attempt >= MAX_CHUNK_RETRIES) {
                        throw e
                    }
                    lastErr = e
                }
                val baseDelay = backoffsMs[attempt.coerceAtMost(backoffsMs.size - 1)]
                val jitter = (System.nanoTime() and 0xFFL)
                appendLog("Chunk $chunkIndex retry ${attempt + 1}/$MAX_CHUNK_RETRIES...")
                try {
                    Thread.sleep(baseDelay + jitter)
                } catch (_: InterruptedException) {
                    break
                }
            }
            throw lastErr ?: RuntimeException("Chunk $chunkIndex upload failed")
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
                if (conn.responseCode in 200..299) primaryBase else fallbackBase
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
                        setRequestProperty("Connection", "keep-alive")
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
                    if (code in listOf(429, 502, 503, 504) && candidates.size > 1) {
                        lastEx = BackupHttpException(code, raw, parseFriendlyError(code, raw))
                        continue
                    }
                    if (code !in 200..299) {
                        throw BackupHttpException(code, raw, parseFriendlyError(code, raw))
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
}
