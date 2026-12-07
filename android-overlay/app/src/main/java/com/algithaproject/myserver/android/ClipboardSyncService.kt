package com.algithaproject.myserver.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground Service for 100% automatic background Screenshot Sync (Android -> Desktop)
 * and 2-way SSE Clipboard Sync (Desktop Ctrl+C -> Android Clipboard).
 */
class ClipboardSyncService : Service() {

    companion object {
        const val ACTION_START = "com.algithaproject.myserver.android.CLIP_SYNC_START"
        const val ACTION_STOP = "com.algithaproject.myserver.android.CLIP_SYNC_STOP"
        private const val CHANNEL_ID = "myserver_clipboard_sync_channel"
        private const val NOTIFICATION_ID = 4109
    }

    private var screenshotObserver: ContentObserver? = null
    private var lastScreenshotUri: String = ""
    private val running = AtomicBoolean(false)
    private var sseThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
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
        startSseReceiver()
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
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                if (uri == null || !ClipboardSyncClient.isAutoScreenshotEnabled(this@ClipboardSyncService)) return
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
                            if (rel.contains("Screenshots", ignoreCase = true) ||
                                name.contains("screenshot", ignoreCase = true)
                            ) {
                                lastScreenshotUri = uriStr
                                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                                if (bytes != null && bytes.isNotEmpty()) {
                                    ClipboardSyncClient.pushImageBytesAsync(
                                        this@ClipboardSyncService,
                                        bytes,
                                        name.ifEmpty { "screenshot_${System.currentTimeMillis()}.png" },
                                        mime
                                    )
                                }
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

    private fun startSseReceiver() {
        if (!running.compareAndSet(false, true)) return
        sseThread = Thread {
            var lastClipId = ""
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
                                        val id = item.optString("id", "")
                                        val dev = item.optString("device_name", "")
                                        val kind = item.optString("kind", "")
                                        if (id.isNotEmpty() && id != lastClipId && !dev.equals("Android", ignoreCase = true) && kind == "text") {
                                            lastClipId = id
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
                                        }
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
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "MyServer Clipboard & Screenshot Sync",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Auto-syncs screenshots and clipboard between Android and Desktop"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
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
