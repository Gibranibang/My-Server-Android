package com.algithaproject.myserver.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground Service (`specialUse`, `targetSdk=35`) that keeps Turbo Mode
 * (`ScrcpyShizukuHost`) alive when My-Server is backgrounded on aggressive ROMs.
 *
 * Holds a `PARTIAL_WAKE_LOCK` and low-latency `WifiLock` for the lifetime of the
 * active stream and exposes Privacy Pause / Resume and Stop notification controls.
 * Strictly avoids audio focus changes so Listen Together playback is unaffected.
 */
class TurboScreenHostService : Service() {

    companion object {
        const val ACTION_START = "com.algithaproject.myserver.TURBO_HOST_START"
        const val ACTION_AUTO_START = "com.algithaproject.myserver.TURBO_HOST_AUTO_START"
        const val ACTION_STOP = "com.algithaproject.myserver.TURBO_HOST_STOP"
        const val ACTION_REFRESH = "com.algithaproject.myserver.TURBO_HOST_REFRESH"
        const val ACTION_TOGGLE_PRIVACY = "com.algithaproject.myserver.TURBO_HOST_PRIVACY"

        private const val EXTRA_GENERATION = "extra_generation"
        private const val EXTRA_FROM_USER = "extra_from_user"
        private const val CHANNEL_ID = "myserver_screen_host"
        private const val NOTIF_ID = 4921
        private const val WAKELOCK_TAG = "MyServer:TurboScreenHostCpu"
        private const val WIFILOCK_TAG = "MyServer:TurboScreenHostWifi"
        private const val WAKELOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L

        private val generationSeq = AtomicLong(0L)

        @Volatile
        var activeGeneration: Long = 0L
            private set

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val appCtx = context.applicationContext
            val gen = generationSeq.incrementAndGet()
            activeGeneration = gen
            try {
                val intent = Intent(appCtx, TurboScreenHostService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_GENERATION, gen)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            } catch (_: Throwable) {
            }
        }

        fun startAutoHost(context: Context) {
            val appCtx = context.applicationContext
            val gen = generationSeq.incrementAndGet()
            activeGeneration = gen
            try {
                val intent = Intent(appCtx, TurboScreenHostService::class.java).apply {
                    action = ACTION_AUTO_START
                    putExtra(EXTRA_GENERATION, gen)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            } catch (_: Throwable) {
            }
        }

        fun refresh(context: Context) {
            if (!isRunning) return
            val appCtx = context.applicationContext
            try {
                val intent = Intent(appCtx, TurboScreenHostService::class.java).apply {
                    action = ACTION_REFRESH
                }
                appCtx.startService(intent)
            } catch (_: Throwable) {
            }
        }

        fun stop(context: Context) {
            val stopGen = activeGeneration
            if (!isRunning && stopGen == 0L) return
            val appCtx = context.applicationContext
            try {
                val intent = Intent(appCtx, TurboScreenHostService::class.java).apply {
                    action = ACTION_STOP
                    putExtra(EXTRA_GENERATION, stopGen)
                    putExtra(EXTRA_FROM_USER, false)
                }
                appCtx.startService(intent)
            } catch (_: Throwable) {
                try {
                    appCtx.stopService(Intent(appCtx, TurboScreenHostService::class.java))
                } catch (_: Throwable) {
                }
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var serviceGeneration: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val fromUser = intent.getBooleanExtra(EXTRA_FROM_USER, false)
                val intentGen = intent.getLongExtra(EXTRA_GENERATION, 0L)
                // Guard against stale async ACTION_STOP intents killing a newly started session.
                if (!fromUser && intentGen != 0L && intentGen != activeGeneration) {
                    return if (activeGeneration != 0L && ScrcpySessionManager.activeCount() > 0) {
                        START_STICKY
                    } else {
                        START_NOT_STICKY
                    }
                }
                if (fromUser && ScrcpySessionManager.activeCount() > 0) {
                    ScrcpySessionManager.stopAll(fromService = true, reason = "notification_stop")
                }
                if (ScrcpySessionManager.activeCount() == 0) {
                    activeGeneration = 0L
                    shutdownService()
                }
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PRIVACY -> {
                val nextPaused = !ScrcpySessionManager.anyPrivacyPaused()
                ScrcpySessionManager.setPrivacyPausedAll(nextPaused)
                updateNotification()
                return START_STICKY
            }
            ACTION_REFRESH -> {
                if (isRunning) {
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_START -> {
                val intentGen = intent.getLongExtra(EXTRA_GENERATION, 0L)
                if (intentGen > 0L) {
                    serviceGeneration = intentGen
                    if (intentGen > activeGeneration) {
                        activeGeneration = intentGen
                    }
                } else if (serviceGeneration == 0L) {
                    serviceGeneration = activeGeneration
                }
                startForegroundContract()
                isRunning = true
                acquireWakeLock()
                acquireWifiLock()
                updateNotification()
                return START_STICKY
            }
            ACTION_AUTO_START -> {
                val intentGen = intent.getLongExtra(EXTRA_GENERATION, 0L)
                if (intentGen > 0L) {
                    serviceGeneration = intentGen
                    if (intentGen > activeGeneration) {
                        activeGeneration = intentGen
                    }
                } else if (serviceGeneration == 0L) {
                    serviceGeneration = activeGeneration
                }
                startForegroundContract()
                isRunning = true
                acquireWakeLock()
                acquireWifiLock()
                updateNotification()
                tryAutoStartHost()
                return START_STICKY
            }
            null -> {
                if (ScrcpySessionManager.activeCount() == 0) {
                    if (ScrcpySessionManager.isAlwaysOnEnabled(applicationContext)) {
                        startForegroundContract()
                        isRunning = true
                        acquireWakeLock()
                        acquireWifiLock()
                        updateNotification()
                        tryAutoStartHost()
                        return START_STICKY
                    }
                    shutdownService()
                    return START_NOT_STICKY
                }
                startForegroundContract()
                isRunning = true
                acquireWakeLock()
                acquireWifiLock()
                updateNotification()
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundContract() {
        ensureChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Remote Phone Streaming",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Active screen sharing session controls"
                    setShowBadge(false)
                }
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            20,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val privacyIntent = Intent(this, TurboScreenHostService::class.java).apply {
            action = ACTION_TOGGLE_PRIVACY
        }
        val privacyPi = PendingIntent.getService(
            this,
            21,
            privacyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, TurboScreenHostService::class.java).apply {
            action = ACTION_STOP
            putExtra(EXTRA_FROM_USER, true)
        }
        val stopPi = PendingIntent.getService(
            this,
            22,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val activeStreams = ScrcpySessionManager.activeCount()
        val anyPaused = ScrcpySessionManager.anyPrivacyPaused()
        val modeLabel = if (ScrcpySessionManager.primaryActiveMode().equals(PrivilegedBridge.MODE_ROOT, ignoreCase = true)) {
            "Root"
        } else {
            "Shizuku"
        }
        val statusText = when {
            anyPaused -> "Privacy Pause active (screen blacked out)"
            activeStreams > 1 -> "Sharing $activeStreams screens (Turbo · $modeLabel)"
            else -> "Sharing phone screen (Turbo · $modeLabel)"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("My-Server Remote Phone")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(
                android.R.drawable.ic_lock_lock,
                if (anyPaused) "Resume" else "Privacy Pause",
                privacyPi
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi)
            .build()
    }

    private fun updateNotification() {
        try {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            mgr?.notify(NOTIF_ID, buildNotification())
        } catch (_: Throwable) {
        }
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
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) {
                wl.release()
            }
        } catch (_: Throwable) {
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
        } catch (_: Throwable) {
        }
    }

    private fun releaseWifiLock() {
        try {
            val lock = wifiLock
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun tryAutoStartHost() {
        val appCtx = applicationContext
        if (ScrcpySessionManager.activeCount() > 0) return
        val savedRaw = ScrcpySessionManager.getSavedHostConfigJson(appCtx) ?: run {
            shutdownService()
            return
        }
        Thread({
            for (attempt in 0 until 4) {
                if (ScrcpySessionManager.activeCount() > 0) return@Thread
                if (!ScrcpySessionManager.isAlwaysOnEnabled(appCtx)) {
                    shutdownService()
                    return@Thread
                }
                if (ScrcpyShizukuHost.isTurboAvailable()) {
                    try {
                        val obj = org.json.JSONObject(savedRaw)
                        val ipsArr = org.json.JSONArray()
                        for (ip in ScreenStreamNativeBridge.collectLocalIpv4Addresses()) {
                            ipsArr.put(ip)
                        }
                        obj.put("localIps", ipsArr)
                        if (!obj.has("platform")) obj.put("platform", "android")
                        val execMode = when {
                            PrivilegedBridge.isShizukuAuthorized() -> PrivilegedBridge.MODE_SHIZUKU
                            PrivilegedBridge.isRootAvailable() -> PrivilegedBridge.MODE_ROOT
                            else -> "standard"
                        }
                        obj.put("engine", execMode)
                        val ok = ScrcpyShizukuHost.start(appCtx, obj.toString())
                        if (ok) {
                            updateNotification()
                            return@Thread
                        }
                    } catch (_: Throwable) {
                    }
                }
                if (attempt < 3) {
                    try { Thread.sleep(5000L) } catch (_: Throwable) { return@Thread }
                }
            }
            if (ScrcpySessionManager.activeCount() == 0) {
                shutdownService()
            }
        }, "MyServer-TurboAutoStart").apply {
            isDaemon = true
            start()
        }
    }

    private fun shutdownService() {
        isRunning = false
        releaseWifiLock()
        releaseWakeLock()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        releaseWifiLock()
        releaseWakeLock()
        val isCurrentGen = serviceGeneration != 0L && serviceGeneration == activeGeneration
        if (isCurrentGen) {
            isRunning = false
            activeGeneration = 0L
            if (ScrcpySessionManager.activeCount() > 0) {
                ScrcpySessionManager.stopAll(fromService = true, reason = "service_destroy")
            }
        }
        super.onDestroy()
    }
}
