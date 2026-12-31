package com.algithaproject.myserver.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts the Turbo Remote Phone host silently after device reboot or app update
 * when the user enabled "Always On" mode (Turbo Shizuku/Root only).
 */
class ScreenHostBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val appCtx = context.applicationContext
        if (!ScrcpySessionManager.isAlwaysOnEnabled(appCtx)) return
        if (ScrcpySessionManager.getSavedHostConfigJson(appCtx).isNullOrBlank()) return
        if (ScrcpySessionManager.activeCount() > 0) return
        TurboScreenHostService.startAutoHost(appCtx)
    }
}
