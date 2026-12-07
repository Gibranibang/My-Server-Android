package com.algithaproject.myserver.android

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast

/**
 * Transparent 80ms helper Activity triggered by Quick Settings Tile, Notification
 * "Send Clipboard" button, or Accessibility copy detection. Acquires brief focus
 * (satisfying Android 10+ clipboard rule), reads primaryClip, uploads to
 * MyServer Backend -> Desktop, and finishes immediately.
 */
class ClipboardQuickSendActivity : Activity() {

    private var dispatched = false
    private var silent = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        silent = intent?.getBooleanExtra("silent", false) ?: false
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || dispatched) return
        dispatched = true
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            val text = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString()?.trim() ?: ""
            } else {
                ""
            }
            if (text.isNotEmpty() && !text.startsWith("content://")) {
                ClipboardSyncClient.pushTextAsync(this, text, force = !silent) { ok ->
                    if (!silent) {
                        runOnUiThread {
                            Toast.makeText(
                                applicationContext,
                                if (ok) "Clipboard sent to Desktop" else "Failed to send clipboard",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            } else if (!silent) {
                Toast.makeText(applicationContext, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
        } finally {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
