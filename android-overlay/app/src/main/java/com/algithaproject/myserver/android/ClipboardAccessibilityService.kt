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
 * Ignores own package, SystemUI, and recent remote writes to prevent focus-steal loops.
 */
class ClipboardAccessibilityService : AccessibilityService() {

    private var lastCheckMs: Long = 0L
    private var lastQuickLaunchMs: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || (!ClipboardSyncClient.isSendTextEnabled(this) && !ClipboardSyncClient.isSendImageEnabled(this))) return

        val pkg = event.packageName?.toString() ?: ""
        if (pkg == packageName || pkg == "com.android.systemui") return

        val now = System.currentTimeMillis()
        if (now - ClipboardSyncClient.getLastRemoteWriteMs(this) < 4000L) return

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

    override fun onUnbind(intent: Intent?): Boolean {
        mainHandler.removeCallbacksAndMessages(null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun isCopyEvent(event: AccessibilityEvent): Boolean {
        val type = event.eventType
        val texts = mutableListOf<String>()
        event.text?.forEach { cs -> cs?.toString()?.let { texts.add(it.lowercase()) } }
        event.contentDescription?.toString()?.let { texts.add(it.lowercase()) }

        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val src = try {
                event.source
            } catch (_: Exception) {
                null
            }
            if (src != null) {
                try {
                    src.text?.toString()?.let { texts.add(it.lowercase()) }
                    src.contentDescription?.toString()?.let { texts.add(it.lowercase()) }
                } catch (_: Exception) {
                } finally {
                    @Suppress("DEPRECATION")
                    try { src.recycle() } catch (_: Exception) {}
                }
            }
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
                t.contains("copied") || t.contains("disalin") || t.contains("papan klip") ||
                    t.contains("gambar disalin") || t.contains("image copied")
            }
        }
        return false
    }

    private fun tryDirectClipboardPush(): Boolean {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            val clip = cm.primaryClip ?: return false
            if (clip.itemCount <= 0) return false
            val item = clip.getItemAt(0)
            val uri = item.uri
            val uriMime = if (uri != null) (contentResolver.getType(uri) ?: "") else ""
            if (uri != null && (uriMime.startsWith("image/", true) || clip.description?.hasMimeType("image/*") == true)) {
                if (ClipboardSyncClient.isSendImageEnabled(this)) {
                    ClipboardSyncClient.pushClipboardImageUriAsync(this, uri, force = false)
                    return true
                }
                return false
            }
            if (!ClipboardSyncClient.isSendTextEnabled(this)) return false
            val text = item.coerceToText(this)?.toString()?.trim() ?: return false
            if (text.isNotEmpty() && !text.startsWith("content://")) {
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
