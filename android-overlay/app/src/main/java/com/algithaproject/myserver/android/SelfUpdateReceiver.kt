package com.algithaproject.myserver.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.File

/**
 * Handles commit callbacks from Android PackageInstaller Session API
 * for in-app self-updates without storing APKs in the public Download folder.
 */
class SelfUpdateReceiver : BroadcastReceiver() {
    companion object {
        const val TAG = "MyServerSelfUpdate"
        const val ACTION_INSTALL_RESULT = "com.algithaproject.myserver.android.ACTION_SELF_UPDATE_RESULT"
        const val NOTIF_ID = 88421
        const val CHANNEL_ID = "myserver_downloads"
        const val CACHE_SUBDIR = "app_update"

        fun cleanupCache(context: Context) {
            try {
                val dir = File(context.cacheDir, CACHE_SUBDIR)
                if (dir.exists()) {
                    dir.listFiles()?.forEach { f ->
                        try { f.delete() } catch (_: Throwable) {}
                    }
                    try { dir.delete() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }

        fun emitStateToJs(state: String, pct: Int, downloaded: Long, total: Long, message: String) {
            val act = MainActivity.activeMainRef?.get() ?: return
            val payload = JSONObject().apply {
                put("state", state)
                put("pct", pct)
                put("downloaded", downloaded)
                put("total", total)
                put("message", message)
            }.toString()
            act.runOnUiThread {
                try {
                    val js = "window.__onSelfUpdateProgress && window.__onSelfUpdateProgress(${JSONObject.quote(payload)});"
                    act.activeWebView?.evaluateJavascript(js, null)
                } catch (_: Throwable) {}
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_RESULT) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val rawMsg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent == null) {
                    cleanupCache(context)
                    try { notifMgr?.cancel(NOTIF_ID) } catch (_: Throwable) {}
                    emitStateToJs("error", 0, 0L, 0L, "System installer intent unavailable")
                    return
                }
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                emitStateToJs("confirming", 100, 0L, 0L, "Tap Update in the system installer...")
                // Post a tappable fallback notification in case OEM ROM blocks background launch
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notifMgr != null) {
                        if (notifMgr.getNotificationChannel(CHANNEL_ID) == null) {
                            notifMgr.createNotificationChannel(
                                NotificationChannel(CHANNEL_ID, "My-Server Downloads", NotificationManager.IMPORTANCE_LOW)
                            )
                        }
                    }
                    val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
                    val pi = PendingIntent.getActivity(context, NOTIF_ID, confirmIntent, piFlags)
                    val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle("My-Server update ready")
                        .setContentText("Tap to confirm update installation")
                        .setContentIntent(pi)
                        .setAutoCancel(true)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .build()
                    notifMgr?.notify(NOTIF_ID, notif)
                } catch (_: Throwable) {}
                try {
                    context.startActivity(confirmIntent)
                } catch (ex: Throwable) {
                    Log.w(TAG, "Direct confirm launch blocked, notification posted", ex)
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                cleanupCache(context)
                try { notifMgr?.cancel(NOTIF_ID) } catch (_: Throwable) {}
                emitStateToJs("done", 100, 0L, 0L, "Update installed")
                Handler(Looper.getMainLooper()).post {
                    try { Toast.makeText(context.applicationContext, "My-Server updated successfully", Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
                }
            }

            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                cleanupCache(context)
                try { notifMgr?.cancel(NOTIF_ID) } catch (_: Throwable) {}
                emitStateToJs("cancelled", 0, 0L, 0L, "Update cancelled")
            }

            else -> {
                cleanupCache(context)
                try { notifMgr?.cancel(NOTIF_ID) } catch (_: Throwable) {}
                val friendly = when (status) {
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "Installation blocked by system"
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "Update signature mismatch with installed app"
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "APK is incompatible with this device"
                    PackageInstaller.STATUS_FAILURE_INVALID -> "Downloaded APK is corrupted or invalid"
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough storage space to install update"
                    else -> if (rawMsg.isNotBlank()) rawMsg else "Update failed (code $status)"
                }
                Log.e(TAG, "Self-update failed: status=$status msg=$rawMsg")
                emitStateToJs("error", 0, 0L, 0L, friendly)
                Handler(Looper.getMainLooper()).post {
                    try { Toast.makeText(context.applicationContext, friendly, Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
                }
            }
        }
    }
}
