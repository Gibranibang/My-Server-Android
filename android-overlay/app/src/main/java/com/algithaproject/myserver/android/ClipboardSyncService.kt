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
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground Service for 2-way Clipboard & Screenshot Sync between Android and Desktop.
 * Uses debounced MediaStore scanning, bounded stream reads, SSE with exponential backoff,
 * adaptive fallback polling, and downsampled RGB_565 notification thumbnails.
 */
class ClipboardSyncService : Service() {

    companion object {
        const val ACTION_START = "com.algithaproject.myserver.android.CLIP_SYNC_START"
        const val ACTION_STOP = "com.algithaproject.myserver.android.CLIP_SYNC_STOP"
        private const val CHANNEL_ID = "myserver_clipboard_sync_channel"
        private const val ALERT_CHANNEL_ID = "myserver_clipboard_alerts"
        private const val NOTIFICATION_ID = 4109
        private const val NOTIFICATION_ID_IMAGE = 4110
        private const val MAX_IMAGE_BYTES = 15 * 1024 * 1024

        @Volatile
        var isRunning: Boolean = false
    }

    private var screenshotObserver: ContentObserver? = null
    private val uploadedMediaIds = LinkedHashSet<Long>()
    private val scanHandler = Handler(Looper.getMainLooper())
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    private val sseConnected = AtomicBoolean(false)
    private var sseThread: Thread? = null
    private var pollThread: Thread? = null
    @Volatile
    private var lastClipId: String = ""
    @Volatile
    private var lastPruneMs: Long = 0L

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
        lastClipId = ClipboardSyncClient.getLastClipId(this)
        ensureChannels()
    }

    private fun startForegroundSafe(): Boolean {
        return try {
            val notif = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopEverything()
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startForegroundSafe()) {
            stopEverything()
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        registerScreenshotObserver()
        startSyncLoops()
        if (!scanExecutor.isShutdown) {
            scanExecutor.execute {
                lastPruneMs = System.currentTimeMillis()
                ClipboardSyncClient.pruneExpiredOwnedImages(this)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        stopEverything()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopEverything()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        stopEverything()
        scanExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun stopEverything() {
        isRunning = false
        running.set(false)
        sseConnected.set(false)
        scanHandler.removeCallbacksAndMessages(null)
        sseThread?.interrupt()
        sseThread = null
        pollThread?.interrupt()
        pollThread = null
        screenshotObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {
            }
        }
        screenshotObserver = null
    }

    private fun readStreamBounded(inp: InputStream, maxBytes: Int): ByteArray? {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        while (true) {
            val n = inp.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            baos.write(buf, 0, n)
        }
        return baos.toByteArray()
    }

    private fun registerScreenshotObserver() {
        if (screenshotObserver != null) return
        val observer = object : ContentObserver(scanHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                if (!ClipboardSyncClient.isSendImageEnabled(this@ClipboardSyncService)) return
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
        if (!ClipboardSyncClient.isSendImageEnabled(this)) return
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

                    val itemUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val bytes = contentResolver.openInputStream(itemUri)?.use { readStreamBounded(it, MAX_IMAGE_BYTES) }
                    if (bytes != null && bytes.isNotEmpty()) {
                        synchronized(uploadedMediaIds) {
                            uploadedMediaIds.add(id)
                            while (uploadedMediaIds.size > 64) {
                                val first = uploadedMediaIds.firstOrNull() ?: break
                                uploadedMediaIds.remove(first)
                            }
                        }
                        ClipboardSyncClient.pushImageBytesAsync(
                            this,
                            bytes,
                            name.ifEmpty { "screenshot_${System.currentTimeMillis()}.png" },
                            mime
                        )
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun startSyncLoops() {
        if (!running.compareAndSet(false, true)) return
        sseThread = Thread {
            var backoffMs = 4000L
            while (running.get()) {
                val wantReceive = ClipboardSyncClient.isReceiveTextEnabled(this) ||
                    ClipboardSyncClient.isReceiveImageEnabled(this)
                val baseUrl = ClipboardSyncClient.getBackendUrl(this)
                val token = ClipboardSyncClient.getAuthToken(this)
                if (!wantReceive || baseUrl.isEmpty() || token.isEmpty()) {
                    sseConnected.set(false)
                    try { Thread.sleep(10000L) } catch (_: InterruptedException) { break }
                    continue
                }
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL("$baseUrl/api/v1/events/stream").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 45000
                        setRequestProperty("Authorization", "Bearer $token")
                        setRequestProperty("Accept", "text/event-stream")
                    }
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                        sseConnected.set(true)
                        backoffMs = 4000L
                        var eventType = ""
                        while (running.get()) {
                            if (!ClipboardSyncClient.isReceiveTextEnabled(this) &&
                                !ClipboardSyncClient.isReceiveImageEnabled(this)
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
                                    val item = dataObj?.optJSONObject("item") ?: obj.optJSONObject("item")
                                    if (item != null) {
                                        handleIncomingItem(baseUrl, token, item)
                                    }
                                } catch (_: Exception) {
                                }
                                eventType = ""
                            }
                        }
                    }
                } catch (_: Exception) {
                    sseConnected.set(false)
                    try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                    backoffMs = (backoffMs * 2L).coerceAtMost(30000L)
                } finally {
                    sseConnected.set(false)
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
                val sleepMs = if (sseConnected.get()) {
                    25000L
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

                val wantReceive = ClipboardSyncClient.isReceiveTextEnabled(this) ||
                    ClipboardSyncClient.isReceiveImageEnabled(this)
                if (!wantReceive) continue
                val baseUrl = ClipboardSyncClient.getBackendUrl(this)
                val token = ClipboardSyncClient.getAuthToken(this)
                if (baseUrl.isEmpty() || token.isEmpty()) continue
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL("$baseUrl/api/v1/clipboard/latest").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 6000
                        readTimeout = 6000
                        setRequestProperty("Authorization", "Bearer $token")
                    }
                    if (conn.responseCode in 200..299) {
                        failStreak = 0
                        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val obj = JSONObject(body)
                        val dataObj = obj.optJSONObject("data")
                        val item = dataObj?.optJSONObject("item") ?: obj.optJSONObject("item")
                        if (item != null) {
                            handleIncomingItem(baseUrl, token, item)
                        }
                    } else {
                        failStreak = (failStreak + 1).coerceAtMost(6)
                    }
                } catch (_: Exception) {
                    failStreak = (failStreak + 1).coerceAtMost(6)
                } finally {
                    conn?.disconnect()
                }
            }
        }.apply {
            isDaemon = true
            name = "myserver-android-clip-poll"
            start()
        }
    }

    @Synchronized
    private fun handleIncomingItem(baseUrl: String, token: String, item: JSONObject) {
        val id = item.optString("id", "")
        val dev = item.optString("device_name", "")
        val kind = item.optString("kind", "")
        if (id.isEmpty() || id == lastClipId || dev.equals("Android", ignoreCase = true)) return
        lastClipId = id
        ClipboardSyncClient.setLastClipId(this, id)

        if (kind == "text") {
            if (!ClipboardSyncClient.isReceiveTextEnabled(this)) return
            val text = item.optString("text", "")
            if (text.isNotEmpty() && !text.startsWith("content://")) {
                ClipboardSyncClient.setLastReceivedText(this, text)
                ClipboardSyncClient.markRemoteWriteNow(this)
                Handler(Looper.getMainLooper()).post {
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("MyServer Desktop", text))
                    } catch (_: Exception) {
                    }
                }
            }
        } else if (kind == "image") {
            if (!ClipboardSyncClient.isReceiveImageEnabled(this)) return
            val imageUrl = item.optString("image_url", "")
            val filename = item.optString("filename", "desktop_screenshot_${System.currentTimeMillis()}.png")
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
        try {
            val fullUrl = "${baseUrl.trimEnd('/')}$imageUrl"
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 20000
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (conn.responseCode !in 200..299) return
            val bytes = conn.inputStream.use { readStreamBounded(it, MAX_IMAGE_BYTES) } ?: return
            if (bytes.isEmpty()) return

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/MyServer")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val savedUri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
            contentResolver.openOutputStream(savedUri)?.use { it.write(bytes) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                contentResolver.update(savedUri, done, null, null)
            }

            ClipboardSyncClient.recordOwnedReceivedImage(this, savedUri.toString(), filename)
            ClipboardSyncClient.pruneExpiredOwnedImages(this)
            ClipboardSyncClient.markRemoteWriteNow(this)
            showReceivedImageNotification(savedUri, bytes)
        } catch (_: Exception) {
        } finally {
            conn?.disconnect()
        }
    }

    private fun decodeSafeNotificationThumbnail(bytes: ByteArray, maxDim: Int = 512): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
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
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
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

    private fun showReceivedImageNotification(savedUri: Uri, bytes: ByteArray) {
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
            thumb = decodeSafeNotificationThumbnail(bytes, 512)
            val builder = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setContentTitle("Screenshot received")
                .setContentText("Saved to Pictures/MyServer")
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
                "Received Screenshots",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifications for screenshots received from desktop"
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
        val sendPending = PendingIntent.getActivity(
            this,
            1,
            Intent(this, ClipboardQuickSendActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this,
            2,
            Intent(this, ClipboardSyncService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Clipboard Sync")
            .setContentText("Syncing with desktop")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "Send clipboard", sendPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }
}
