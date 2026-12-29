package com.algithaproject.myserver.android

import android.app.job.JobParameters
import android.app.job.JobService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Framework JobScheduler service for periodic MyServer Native Backup.
 * Runs the backup cycle directly on a JobService-owned background thread
 * (no startForegroundService() from background on Android 12-15).
 */
class NativeBackupJobService : JobService() {

    @Volatile
    private var activeThread: Thread? = null
    private val stoppedBySystem = AtomicBoolean(false)

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        if (!NativeBackupService.shouldStartScheduledRun(appCtx)) {
            return false
        }
        stoppedBySystem.set(false)
        val t = Thread({
            var reschedule = false
            try {
                reschedule = NativeBackupService.runScheduledFromJob(appCtx) {
                    stoppedBySystem.get()
                }
            } catch (_: Throwable) {
            } finally {
                activeThread = null
                if (!stoppedBySystem.get()) {
                    try {
                        jobFinished(params, reschedule)
                    } catch (_: Throwable) {
                    }
                }
            }
        }, "myserver-native-backup-job").apply {
            isDaemon = true
        }
        activeThread = t
        t.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        stoppedBySystem.set(true)
        NativeBackupService.requestStopFromJob()
        val t = activeThread
        if (t != null) {
            try { t.interrupt() } catch (_: Throwable) {}
            return true
        }
        return false
    }
}
