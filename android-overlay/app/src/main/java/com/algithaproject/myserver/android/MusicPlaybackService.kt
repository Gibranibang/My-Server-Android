package com.algithaproject.myserver.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.LruCache
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Foreground MediaStyle notification & MediaSession controller for My-Server Music Player.
 * Keeps background WebView audio playback responsive and surfaces Prev / Play-Pause / Next / Close
 * controls in the Android status bar shade and lockscreen.
 */
class MusicPlaybackService : Service() {

    companion object {
        const val ACTION_UPDATE = "com.algithaproject.myserver.android.MUSIC_UPDATE"
        const val ACTION_PLAY_PAUSE = "com.algithaproject.myserver.android.MUSIC_PLAY_PAUSE"
        const val ACTION_NEXT = "com.algithaproject.myserver.android.MUSIC_NEXT"
        const val ACTION_PREV = "com.algithaproject.myserver.android.MUSIC_PREV"
        const val ACTION_STOP = "com.algithaproject.myserver.android.MUSIC_STOP"
        const val EXTRA_PAYLOAD_JSON = "payload_json"
        const val EXTRA_STARTED_AS_FOREGROUND = "com.algithaproject.myserver.android.MUSIC_STARTED_AS_FOREGROUND"

        private const val CHANNEL_ID = "myserver_music_playback"
        private const val NOTIFICATION_ID = 4115
        private const val WAKELOCK_TAG = "myserver:music_playback"
        private const val WAKELOCK_TIMEOUT_MS = 4L * 60L * 60L * 1000L
        private const val WIFILOCK_TAG = "myserver:music_wifi"
        private const val FOREGROUND_DETACH_GRACE_MS = 25_000L

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var isKeepAliveActive: Boolean = false

        private val artCache = LruCache<String, Bitmap>(8)
    }

    private var mediaSession: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val artExecutor = Executors.newSingleThreadExecutor()

    private var curKey: String = ""
    private var curTitle: String = "My-Server Music"
    private var curArtist: String = ""
    private var curAlbum: String = "My-Server"
    private var curSource: String = "server"
    private var curPath: String = ""
    private var curCoverUrl: String = ""
    private var curAuthToken: String = ""
    private var curDurationMs: Long = 0L
    private var curPositionMs: Long = 0L
    private var curSpeed: Float = 1.0f
    private var curPlaying: Boolean = false
    private var curKeepForeground: Boolean = false
    private var curBitmap: Bitmap? = null
    private var curArtCacheKey: String = ""
    private var inForeground: Boolean = false
    private val detachForegroundRunnable = Runnable { detachForegroundNow() }
    @Volatile
    private var artFetchSeq: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannel()
        initMediaSession()
    }

    private fun ensureImmediateForegroundForContract() {
        if (inForeground) return
        try {
            ensureChannel()
            val notif = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            inForeground = true
        } catch (_: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedAsForeground = intent?.getBooleanExtra(EXTRA_STARTED_AS_FOREGROUND, false) == true
        if (startedAsForeground && !inForeground && intent?.action != ACTION_UPDATE) {
            ensureImmediateForegroundForContract()
        }
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> {
                MainActivity.dispatchNativeMediaAction("toggle")
                if (startedAsForeground && !curPlaying && !curKeepForeground) detachForegroundNow()
                return START_NOT_STICKY
            }
            ACTION_NEXT -> {
                MainActivity.dispatchNativeMediaAction("next")
                if (startedAsForeground && !curPlaying && !curKeepForeground) detachForegroundNow()
                return START_NOT_STICKY
            }
            ACTION_PREV -> {
                MainActivity.dispatchNativeMediaAction("prev")
                if (startedAsForeground && !curPlaying && !curKeepForeground) detachForegroundNow()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                MainActivity.dispatchNativeMediaAction("stop")
                stopAndDismiss()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val raw = intent.getStringExtra(EXTRA_PAYLOAD_JSON)
                if (raw.isNullOrBlank()) {
                    if (startedAsForeground && !inForeground) {
                        ensureImmediateForegroundForContract()
                        stopAndDismiss()
                    }
                    return START_NOT_STICKY
                }
                handleUpdatePayload(raw, startedAsForeground)
                return START_NOT_STICKY
            }
            else -> {
                if (!curPlaying && curKey.isEmpty()) {
                    stopAndDismiss()
                }
                return START_NOT_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!curPlaying) {
            stopAndDismiss()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        isKeepAliveActive = false
        curKeepForeground = false
        mainHandler.removeCallbacks(detachForegroundRunnable)
        releaseWakeLock()
        releaseWifiLock()
        try {
            artExecutor.shutdownNow()
        } catch (_: Throwable) {}
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Throwable) {}
        mediaSession = null
        inForeground = false
        super.onDestroy()
    }

    private fun stopAndDismiss() {
        curPlaying = false
        curKeepForeground = false
        isKeepAliveActive = false
        curKey = ""
        mainHandler.removeCallbacks(detachForegroundRunnable)
        releaseWakeLock()
        releaseWifiLock()
        try {
            updatePlaybackState()
        } catch (_: Throwable) {}
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {}
        inForeground = false
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {}
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Music Player",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Playback controls for My-Server Music Player"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(ch)
    }

    private fun initMediaSession() {
        if (mediaSession != null) return
        val ms = MediaSession(this, "MyServerMusicSession")
        ms.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                MainActivity.dispatchNativeMediaAction("play")
            }

            override fun onPause() {
                MainActivity.dispatchNativeMediaAction("pause")
            }

            override fun onSkipToNext() {
                MainActivity.dispatchNativeMediaAction("next")
            }

            override fun onSkipToPrevious() {
                MainActivity.dispatchNativeMediaAction("prev")
            }

            override fun onStop() {
                MainActivity.dispatchNativeMediaAction("stop")
                stopAndDismiss()
            }

            override fun onSeekTo(pos: Long) {
                MainActivity.dispatchNativeMediaAction("seek", pos.toDouble() / 1000.0)
            }
        })
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            ms.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
        }
        ms.isActive = true
        mediaSession = ms
    }

    private fun handleUpdatePayload(rawJson: String, startedAsForeground: Boolean = false) {
        val obj = try {
            JSONObject(rawJson)
        } catch (_: Throwable) {
            if (startedAsForeground && !inForeground) {
                ensureImmediateForegroundForContract()
                if (!curPlaying && !curKeepForeground) detachForegroundNow()
            }
            return
        }
        val hasTrack = obj.optBoolean("hasTrack", false)
        if (!hasTrack) {
            if (startedAsForeground && !inForeground) {
                ensureImmediateForegroundForContract()
            }
            stopAndDismiss()
            return
        }
        val nextKey = obj.optString("key", "")
        val nextTitle = obj.optString("title", "").ifBlank { "My-Server Music" }
        val nextArtist = obj.optString("artist", "")
        val nextAlbum = obj.optString("album", "").ifBlank {
            if (obj.optString("source", "server") == "phone") "Phone Library" else "Server Library"
        }
        val nextSource = obj.optString("source", "server")
        val nextPath = obj.optString("path", "")
        val nextCoverUrl = obj.optString("coverUrl", "")
        val nextToken = obj.optString("authToken", "").ifBlank {
            ClipboardSyncClient.getAuthToken(this)
        }
        val nextDurMs = (obj.optDouble("duration", 0.0) * 1000.0).toLong().coerceAtLeast(0L)
        val nextPosMs = (obj.optDouble("position", 0.0) * 1000.0).toLong().coerceAtLeast(0L)
        val nextSpeed = obj.optDouble("speed", 1.0).toFloat().coerceIn(0.25f, 3.0f)
        val nextPlaying = obj.optBoolean("playing", false)
        val nextKeepForeground = obj.optBoolean("keepForeground", false)
        val nextNeedWifiLock = obj.optBoolean("needWifiLock", true)

        val trackChanged = nextKey != curKey || nextPath != curPath
        curKey = nextKey
        curTitle = nextTitle
        curArtist = nextArtist
        curAlbum = nextAlbum
        curSource = nextSource
        curPath = nextPath
        curCoverUrl = nextCoverUrl
        curAuthToken = nextToken
        curDurationMs = nextDurMs
        curPositionMs = nextPosMs
        curSpeed = nextSpeed
        curPlaying = nextPlaying
        curKeepForeground = nextKeepForeground

        val artKey = if (curSource == "phone") "phone:$curPath" else "srv:$curCoverUrl"
        if (trackChanged) {
            val cached = if (artKey.length > 6) artCache.get(artKey) else null
            curBitmap = if (cached != null && !cached.isRecycled) cached else null
            curArtCacheKey = if (curBitmap != null) artKey else ""
        }

        val needKeepAlive = curPlaying || curKeepForeground
        if (needKeepAlive) {
            isKeepAliveActive = true
            mainHandler.removeCallbacks(detachForegroundRunnable)
            acquireWakeLock()
            if (nextNeedWifiLock) {
                acquireWifiLock()
            } else {
                releaseWifiLock()
            }
        }
        updateMediaMetadata()
        updatePlaybackState()
        postOrUpdateNotification()
        if (startedAsForeground && !inForeground) {
            ensureImmediateForegroundForContract()
            if (!curPlaying && !curKeepForeground) detachForegroundNow()
        }

        if (artKey.length > 6 && artKey != curArtCacheKey) {
            fetchArtworkAsync(artKey, curSource, curPath, curCoverUrl, curAuthToken)
        }
    }

    private fun fetchArtworkAsync(
        artKey: String,
        source: String,
        path: String,
        coverUrl: String,
        authToken: String
    ) {
        val seq = ++artFetchSeq
        val cached = artCache.get(artKey)
        if (cached != null && !cached.isRecycled) {
            if (seq == artFetchSeq) {
                curBitmap = cached
                curArtCacheKey = artKey
                updateMediaMetadata()
                postOrUpdateNotification()
            }
            return
        }
        if (artExecutor.isShutdown) return
        artExecutor.execute {
            val bmp: Bitmap? = try {
                if (source == "phone" && path.isNotBlank()) {
                    MainActivity.loadLocalAudioArtBitmap(applicationContext, path, 256)
                } else if (coverUrl.startsWith("http://") || coverUrl.startsWith("https://")) {
                    downloadArtBitmap(coverUrl, authToken, 256)
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
            if (bmp != null && !bmp.isRecycled) {
                artCache.put(artKey, bmp)
            }
            if (seq == artFetchSeq && bmp != null && !bmp.isRecycled && curKey.isNotEmpty()) {
                mainHandler.post {
                    if (!isRunning || seq != artFetchSeq || bmp.isRecycled || curKey.isEmpty()) return@post
                    curBitmap = bmp
                    curArtCacheKey = artKey
                    updateMediaMetadata()
                    postOrUpdateNotification()
                }
            }
        }
    }

    private fun downloadArtBitmap(urlStr: String, authToken: String, maxSize: Int): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                instanceFollowRedirects = true
                if (authToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $authToken")
                }
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > 4 * 1024 * 1024) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (bytes.isEmpty()) return null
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
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val biggest = maxOf(decoded.width, decoded.height)
            if (biggest > maxSize) {
                val scale = maxSize.toFloat() / biggest.toFloat()
                val scaled = Bitmap.createScaledBitmap(
                    decoded,
                    maxOf(1, (decoded.width * scale).toInt()),
                    maxOf(1, (decoded.height * scale).toInt()),
                    true
                )
                if (scaled !== decoded) decoded.recycle()
                scaled
            } else {
                decoded
            }
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun updateMediaMetadata() {
        val ms = mediaSession ?: return
        val mb = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, curTitle)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, curArtist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, curAlbum)
        if (curDurationMs > 0L) {
            mb.putLong(MediaMetadata.METADATA_KEY_DURATION, curDurationMs)
        }
        val bmp = curBitmap
        if (bmp != null && !bmp.isRecycled) {
            mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bmp)
            mb.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, bmp)
        }
        try {
            ms.setMetadata(mb.build())
        } catch (_: Throwable) {}
    }

    private fun updatePlaybackState() {
        val ms = mediaSession ?: return
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP
        val state = if (curKey.isEmpty()) {
            PlaybackState.STATE_STOPPED
        } else if (curPlaying) {
            PlaybackState.STATE_PLAYING
        } else {
            PlaybackState.STATE_PAUSED
        }
        try {
            val ps = PlaybackState.Builder()
                .setActions(actions)
                .setState(state, curPositionMs, if (curPlaying) curSpeed else 0f)
                .build()
            ms.setPlaybackState(ps)
        } catch (_: Throwable) {}
    }

    private fun servicePendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, MusicPlaybackService::class.java).apply {
            this.action = action
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(this, reqCode, intent, flags)
    }

    private fun buildContentIntent(): PendingIntent {
        val launch = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_music_player", true)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(this, 4120, launch, flags)
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val prevAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_vp_prev),
            "Previous",
            servicePendingIntent(ACTION_PREV, 4121)
        ).build()

        val playPauseIcon = if (curPlaying) R.drawable.ic_vp_pause else R.drawable.ic_vp_play
        val playPauseLabel = if (curPlaying) "Pause" else "Play"
        val playPauseAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, playPauseIcon),
            playPauseLabel,
            servicePendingIntent(ACTION_PLAY_PAUSE, 4122)
        ).build()

        val nextAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_vp_next),
            "Next",
            servicePendingIntent(ACTION_NEXT, 4123)
        ).build()

        val stopAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_mp_close),
            "Close",
            servicePendingIntent(ACTION_STOP, 4124)
        ).build()

        val style = Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
        mediaSession?.sessionToken?.let { style.setMediaSession(it) }

        builder
            .setSmallIcon(R.drawable.ic_mp_note)
            .setContentTitle(curTitle)
            .setContentText(curArtist.ifBlank { curAlbum })
            .setSubText(if (curSource == "phone") "Phone" else "Server")
            .setContentIntent(buildContentIntent())
            .setDeleteIntent(servicePendingIntent(ACTION_STOP, 4125))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(curPlaying || curKeepForeground)
            .setStyle(style)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .addAction(stopAction)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setColorized(true)
        }
        builder.setColor(0xFF181C1E.toInt())

        val bmp = curBitmap
        if (bmp != null && !bmp.isRecycled) {
            builder.setLargeIcon(bmp)
        }

        return builder.build()
    }

    private fun postOrUpdateNotification() {
        val notif = try {
            buildNotification()
        } catch (_: Throwable) {
            return
        }
        val nm = getSystemService(NotificationManager::class.java)
        val shouldBeForeground = curPlaying || curKeepForeground
        if (shouldBeForeground) {
            mainHandler.removeCallbacks(detachForegroundRunnable)
            if (!inForeground) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(
                            NOTIFICATION_ID,
                            notif,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notif)
                    }
                    inForeground = true
                } catch (_: Throwable) {
                    try { nm?.notify(NOTIFICATION_ID, notif) } catch (_: Throwable) {}
                }
            } else {
                try { nm?.notify(NOTIFICATION_ID, notif) } catch (_: Throwable) {}
            }
        } else {
            try { nm?.notify(NOTIFICATION_ID, notif) } catch (_: Throwable) {}
            if (inForeground) {
                mainHandler.removeCallbacks(detachForegroundRunnable)
                mainHandler.postDelayed(detachForegroundRunnable, FOREGROUND_DETACH_GRACE_MS)
            }
        }
    }

    private fun detachForegroundNow() {
        if (curPlaying || curKeepForeground) return
        isKeepAliveActive = false
        releaseWakeLock()
        releaseWifiLock()
        if (inForeground) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(false)
                }
            } catch (_: Throwable) {}
            inForeground = false
        }
    }

    private fun acquireWifiLock() {
        try {
            var lock = wifiLock
            if (lock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                lock = wm.createWifiLock(mode, WIFILOCK_TAG).apply {
                    setReferenceCounted(false)
                }
                wifiLock = lock
            }
            if (!lock.isHeld) {
                lock.acquire()
            }
        } catch (_: Throwable) {}
    }

    private fun releaseWifiLock() {
        try {
            val lock = wifiLock
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        } catch (_: Throwable) {}
    }

    private fun acquireWakeLock() {
        try {
            var wl = wakeLock
            if (wl == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                    setReferenceCounted(false)
                }
                wakeLock = wl
            }
            if (!wl.isHeld) {
                wl.acquire(WAKELOCK_TIMEOUT_MS)
            }
        } catch (_: Throwable) {}
    }

    private fun releaseWakeLock() {
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) {
                wl.release()
            }
        } catch (_: Throwable) {}
    }
}
