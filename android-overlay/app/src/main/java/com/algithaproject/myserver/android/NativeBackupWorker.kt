package com.algithaproject.myserver.android

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * WorkManager periodic worker for MyServer Native Backup.
 * Survives Android Doze Mode and device reboots when scheduled backup is enabled.
 */
class NativeBackupWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : Worker(appContext, workerParams) {

    override fun doWork(): Result {
        val cfg = NativeBackupService.getConfigJson(applicationContext)
        if (!cfg.optBoolean("enabled", false)) {
            return Result.success()
        }
        val svcIntent = Intent(applicationContext, NativeBackupService::class.java).apply {
            action = NativeBackupService.ACTION_START_NOW
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                applicationContext.startForegroundService(svcIntent)
            } else {
                applicationContext.startService(svcIntent)
            }
            Result.success()
        } catch (_: Exception) {
            // Android 12+ may restrict background foreground-service start in edge cases;
            // fall back cleanly to retry without crashing the periodic work chain.
            Result.retry()
        }
    }
}
