package com.algithaproject.myserver.android

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.os.Build

/**
 * Framework JobScheduler service for periodic MyServer Native Backup.
 * Requires zero third-party WorkManager/Startup initializers so release APKs
 * launch cleanly under R8 minification while surviving Doze Mode and reboots.
 */
class NativeBackupJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        try {
            if (!NativeBackupService.shouldStartScheduledRun(applicationContext)) {
                return false
            }
            val svcIntent = Intent(applicationContext, NativeBackupService::class.java).apply {
                action = NativeBackupService.ACTION_SCHEDULED_RUN
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                svcIntent.putExtra(NativeBackupService.EXTRA_STARTED_AS_FOREGROUND, true)
                applicationContext.startForegroundService(svcIntent)
            } else {
                applicationContext.startService(svcIntent)
            }
        } catch (_: Throwable) {
        } finally {
            try {
                jobFinished(params, false)
            } catch (_: Throwable) {
            }
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        return false
    }
}
