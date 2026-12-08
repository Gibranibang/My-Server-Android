package com.algithaproject.myserver.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * Isolated translucent Activity for Android text selection menu (ACTION_PROCESS_TEXT).
 * Shows "Send to MyServer" beside Copy and Cut when enabled in Settings,
 * sends the selected text in the background, and exits without opening MainActivity.
 */
class ClipboardProcessTextActivity : Activity() {

    private fun showAppToast(msg: String) {
        val appCtx = applicationContext
        Handler(Looper.getMainLooper()).post {
            try {
                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)

        val inIntent = intent
        val selected = inIntent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim() ?: ""
        if (selected.isNotEmpty()) {
            ClipboardSyncClient.pushTextAsync(applicationContext, selected, force = true) { ok ->
                showAppToast(if (ok) "Sent to devices" else "Could not send text")
            }
        } else {
            showAppToast("Selected text is empty")
        }

        try {
            finishAndRemoveTask()
        } catch (_: Exception) {
            finish()
        }
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
