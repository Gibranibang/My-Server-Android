package com.algithaproject.myserver.android

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/**
 * Lightweight AccessibilityService that enables zero-tap automatic text clipboard
 * syncing (Copy in any app -> immediately pushed to Desktop Windows Clipboard).
 * On Android 10+ where background primaryClip reads return null, detects Copy/Salin
 * clicks or "Copied" toasts and briefly launches silent ClipboardQuickSendActivity.
 */
class ClipboardAccessibilityService : AccessibilityService() {

    private var lastCheckMs: Long = 0L
    private var lastQuickLaunchMs: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !ClipboardSyncClient.isAutoTextEnabled(this)) return
        val now = System.currentTimeMillis()

        val copyTrigger = isCopyEvent(event)
        if (!copyTrigger && now - lastCheckMs < 400L) return
        lastCheckMs = now

        if (tryDirectClipboardPush()) return

        if (copyTrigger && now - lastQuickLaunchMs >= 1500L) {
            lastQuickLaunchMs = now
            mainHandler.postDelayed({
                try {
                    val intent = Intent(this, ClipboardQuickSendActivity::class.java).apply {
                        putExtra("silent", true)
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_NO_ANIMATION or
                                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                        )
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                }
            }, 200L)
        }
    }

    override fun onInterrupt() {}

    private fun isCopyEvent(event: AccessibilityEvent): Boolean {
        val type = event.eventType
        val texts = mutableListOf<String>()
        event.text?.forEach { cs -> cs?.toString()?.let { texts.add(it.lowercase()) } }
        event.contentDescription?.toString()?.let { texts.add(it.lowercase()) }
        try {
            val src = event.source
            src?.text?.toString()?.let { texts.add(it.lowercase()) }
            src?.contentDescription?.toString()?.let { texts.add(it.lowercase()) }
        } catch (_: Exception) {
        }
        if (texts.isEmpty()) return false

        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            return texts.any { t ->
                t == "copy" || t == "salin" || t == "cut" || t == "potong" ||
                    t.contains("copy ") || t.contains(" copy") ||
                    t.contains("salin ") || t.contains(" salin")
            }
        }
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_ANNOUNCEMENT
        ) {
            return texts.any { t ->
                t.contains("copied") || t.contains("disalin") ||
                    t.contains("papan klip") || t.contains("clipboard")
            }
        }
        return false
    }

    private fun tryDirectClipboardPush(): Boolean {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            val clip = cm.primaryClip ?: return false
            if (clip.itemCount <= 0) return false
            val text = clip.getItemAt(0).coerceToText(this)?.toString()?.trim() ?: return false
            if (text.isNotEmpty()) {
                ClipboardSyncClient.pushTextAsync(this, text, force = false)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
