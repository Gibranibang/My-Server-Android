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
import android.database.ContentObserver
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
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground Service for 100% automatic 2-way Screenshot & Clipboard Sync
 * between Android and Desktop (SSE + 4s fallback poll + MediaStore observer).
 */
class ClipboardSyncService : Service() {

    companion object {
        const val ACTION_START = "com.algithaproject.myserver.android.CLIP_SYNC_START"
        const val ACTION_STOP = "com.algithaproject.myserver.android.CLIP_SYNC_STOP"
        private const val CHANNEL_ID = "myserver_clipboard_sync_channel"
        private const val ALERT_CHANNEL_ID = "myserver_clipboard_alerts"
        private const val NOTIFICATION_ID = 4109
        private const val NOTIFICATION_ID_IMAGE = 4110
    }

    private var screenshotObserver: ContentObserver? = null
    private val uploadedMediaIds = LinkedHashSet<Long>()
    private val scanHandler = Handler(Looper.getMainLooper())
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    private var sseThread: Thread? = null
    private var pollThread: Thread? = null
    @Volatile
    private var lastClipId: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEverything()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification())
        registerScreenshotObserver()
        startSyncLoops()
        return START_STICKY
    }

    override fun onDestroy() {
        stopEverything()
        super.onDestroy()
    }

    private fun stopEverything() {
        running.set(false)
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

    private fun registerScreenshotObserver() {
        if (screenshotObserver != null) return
        val observer = object : ContentObserver(scanHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                if (!ClipboardSyncClient.isAutoScreenshotEnabled(this@ClipboardSyncService)) return
                // Delay 700ms and 1800ms so Android finishes writing the file and clears IS_PENDING=1.
                scanHandler.postDelayed({ scanExecutor.execute { scanRecentScreenshots() } }, 700L)
                scanHandler.postDelayed({ scanExecutor.execute { scanRecentScreenshots() } }, 1800L)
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
        if (!ClipboardSyncClient.isAutoScreenshotEnabled(this)) return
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
                    val bytes = contentResolver.openInputStream(itemUri)?.use { it.readBytes() }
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
            while (running.get()) {
                val baseUrl = ClipboardSyncClient.getBackendUrl(this)
                val token = ClipboardSyncClient.getAuthToken(this)
                if (baseUrl.isEmpty() || token.isEmpty()) {
                    try { Thread.sleep(5000) } catch (_: InterruptedException) { break }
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
                        var eventType = ""
                        while (running.get()) {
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
                    try { Thread.sleep(6000) } catch (_: InterruptedException) { break }
                } finally {
                    conn?.disconnect()
                }
            }
        }.apply {
            isDaemon = true
            name = "myserver-android-clip-sse"
            start()
        }

        pollThread = Thread {
            while (running.get()) {
                try { Thread.sleep(4000) } catch (_: InterruptedException) { break }
                if (!running.get()) break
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
                        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val obj = JSONObject(body)
                        val dataObj = obj.optJSONObject("data")
                        val item = dataObj?.optJSONObject("item") ?: obj.optJSONObject("item")
                        if (item != null) {
                            handleIncomingItem(baseUrl, token, item)
                        }
                    }
                } catch (_: Exception) {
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

        if (kind == "text") {
            val text = item.optString("text", "")
            if (text.isNotEmpty()) {
                ClipboardSyncClient.setLastReceivedText(this, text)
                Handler(Looper.getMainLooper()).post {
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("MyServer Desktop", text))
                    } catch (_: Exception) {
                    }
                }
            }
        } else if (kind == "image") {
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
            val bytes = conn.inputStream.use { it.readBytes() }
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

            Handler(Looper.getMainLooper()).post {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newUri(contentResolver, "MyServer Screenshot", savedUri))
                } catch (_: Exception) {
                }
            }

            showReceivedImageNotification(savedUri, bytes)
        } catch (_: Exception) {
        } finally {
            conn?.disconnect()
        }
    }

    private fun showReceivedImageNotification(savedUri: Uri, bytes: ByteArray) {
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
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            val builder = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setContentTitle("Screenshot from Desktop")
                .setContentText("Saved to Pictures/MyServer & copied to clipboard")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setAutoCancel(true)
                .setContentIntent(pending)
            if (bmp != null) {
                builder.setLargeIcon(bmp)
                builder.setStyle(NotificationCompat.BigPictureStyle().bigPicture(bmp))
            }
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID_IMAGE, builder.build())
        } catch (_: Exception) {
        }
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "MyServer Clipboard & Screenshot Sync",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Auto-syncs screenshots and clipboard between Android and Desktop"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)

            val alertCh = NotificationChannel(
                ALERT_CHANNEL_ID,
                "MyServer Received Screenshots",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Alerts when a screenshot arrives from Desktop"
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
            .setContentTitle("MyServer Clipboard Sync")
            .setContentText("Auto-screenshot & Desktop sync active")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "Send Clipboard", sendPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }
}
