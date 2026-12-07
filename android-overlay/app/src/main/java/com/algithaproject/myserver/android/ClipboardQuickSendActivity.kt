package com.algithaproject.myserver.android

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast

/**
 * Transparent 80ms helper Activity triggered by Quick Settings Tile or Notification
 * "Send Clipboard" button. Acquires brief focus (satisfying Android 10+ clipboard rule),
 * reads primaryClip, uploads to MyServer Backend -> Desktop, and finishes immediately.
 */
class ClipboardQuickSendActivity : Activity() {

    private var dispatched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            if (text.isNotEmpty()) {
                ClipboardSyncClient.pushTextAsync(this, text, force = true) { ok ->
                    runOnUiThread {
                        Toast.makeText(
                            applicationContext,
                            if (ok) "Clipboard sent to Desktop" else "Failed to send clipboard",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } else {
                Toast.makeText(applicationContext, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
        } finally {
            finish()
        }
    }
}
