package com.algithaproject.myserver.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.File

/**
 * Android Foreground Service that supervises the bundled native Syncthing binary
 * (`nativeLibraryDir/libsyncthing.so`) so folder synchronization continues reliably
 * in the background.
 */
class SyncthingService : Service() {

    companion object {
        const val ACTION_START = "com.algithaproject.myserver.android.SYNCTHING_START"
        const val ACTION_STOP = "com.algithaproject.myserver.android.SYNCTHING_STOP"
        private const val CHANNEL_ID = "myserver_syncthing_channel"
        private const val NOTIFICATION_ID = 4108
        private const val GUI_ADDRESS = "127.0.0.1:8384"
    }

    private var syncthingProcess: Process? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSyncthingProcess()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForeground(NOTIFICATION_ID, buildNotification("Native Syncthing is running"))
                startSyncthingProcess()
                return START_STICKY
            }
        }
    }

    private fun startSyncthingProcess() {
        if (syncthingProcess?.isAlive == true) return

        val binary = File(applicationInfo.nativeLibraryDir, "libsyncthing.so")
        if (!binary.exists()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        val homeDir = File(filesDir, "syncthing").apply { mkdirs() }
        val pb = ProcessBuilder(
            binary.absolutePath,
            "serve",
            "--no-browser",
            "--no-upgrade",
            "--home=${homeDir.absolutePath}",
            "--gui-address=$GUI_ADDRESS"
        )
        pb.environment()["STNORESTART"] = "1"
        pb.environment()["HOME"] = homeDir.absolutePath
        pb.redirectErrorStream(true)

        try {
            syncthingProcess = pb.start()
        } catch (_: Exception) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopSyncthingProcess() {
        syncthingProcess?.let { proc ->
            try {
                proc.destroy()
            } catch (_: Exception) {
            }
        }
        syncthingProcess = null
    }

    override fun onDestroy() {
        stopSyncthingProcess()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MyServer Native Syncthing",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background folder synchronization for MyServer"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, SyncthingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MyServer Syncthing")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }
}
