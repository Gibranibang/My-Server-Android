package com.algithaproject.myserver.android

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.view.accessibility.AccessibilityEvent

/**
 * Optional lightweight AccessibilityService that enables zero-tap automatic
 * text clipboard syncing (Copy in any app -> immediately pushed to Desktop Windows Clipboard).
 */
class ClipboardAccessibilityService : AccessibilityService() {

    private var lastCheckMs: Long = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!ClipboardSyncClient.isAutoTextEnabled(this)) return
        val now = System.currentTimeMillis()
        if (now - lastCheckMs < 400L) return
        lastCheckMs = now
        checkAndPushClipboard()
    }

    override fun onInterrupt() {}

    private fun checkAndPushClipboard() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip = cm.primaryClip ?: return
            if (clip.itemCount <= 0) return
            val text = clip.getItemAt(0).coerceToText(this)?.toString()?.trim() ?: return
            if (text.isNotEmpty()) {
                ClipboardSyncClient.pushTextAsync(this, text, force = false)
            }
        } catch (_: Exception) {
        }
    }
}
