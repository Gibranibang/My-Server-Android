package com.algithaproject.myserver.android

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lightweight AccessibilityService for automatic background clipboard sync.
 * Detects copy actions via:
 * 1. Android 13-15 SystemUI clipboard overlay (TYPE_WINDOW_STATE_CHANGED) and toasts.
 * 2. 2x TYPE_VIEW_TEXT_SELECTION_CHANGED pattern (selection highlight -> collapse on Copy).
 * 3. TYPE_VIEW_CLICKED on Copy/Cut buttons (including container-wrapped child TextViews).
 * 4. Sefirah-style synchronous ClipboardQuickSendActivity launch + runForNextEventAlso 2nd pass.
 */
class ClipboardAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var activeInstance: ClipboardAccessibilityService? = null

        @Volatile
        var pass2Cancelled: Boolean = false

        fun cancelPass2() {
            pass2Cancelled = true
        }

        fun isAccessibilityEnabled(context: Context): Boolean {
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                enabled.contains("ClipboardAccessibilityService", ignoreCase = true)
            } catch (_: Exception) {
                false
            }
        }

        fun requestDisableSelf(context: Context, triggeredByProtectedApp: Boolean = false): Boolean {
            val appCtx = context.applicationContext
            ClipboardSyncClient.setProtectedAppActive(false)
            ClipboardSyncClient.setSyncPaused(appCtx, true)
            if (PrivilegedBridge.hasWriteSecureSettings(appCtx)) {
                if (triggeredByProtectedApp) {
                    ClipboardSyncClient.setAutoReenablePending(appCtx, true)
                    ClipboardSyncClient.setSawProtectedAfterPause(appCtx, true)
                } else if (ClipboardSyncClient.getProtectedPackages(appCtx).isNotEmpty()) {
                    ClipboardSyncClient.setAutoReenablePending(appCtx, true)
                    ClipboardSyncClient.setSawProtectedAfterPause(appCtx, false)
                }
            }
            val inst = activeInstance
            val disabled = if (inst != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    inst.disableSelf()
                    true
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
            ClipboardSyncClient.showAccessPausedNotification(appCtx)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                ClipboardAccessTileService.requestTileRefresh(appCtx)
            }
            if (ClipboardSyncService.isRunning) {
                try {
                    appCtx.startService(
                        Intent(appCtx, ClipboardSyncService::class.java).apply {
                            action = ClipboardSyncService.ACTION_REFRESH_NOTIFICATION
                        }
                    )
                } catch (_: Exception) {
                }
            }
            return disabled
        }
    }

    private var lastDetectionMs: Long = 0L
    private var lastSelectionActiveMs: Long = 0L
    private var lastSelectionPkg: String = ""
    private var selectionChangedCount: Int = 0
    private var runForNextEventAlso: Boolean = false
    private var lastEventType: Int = 0
    private var lastEventHadCopyWord: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        ClipboardSyncClient.setProtectedAppActive(false)
        ClipboardSyncClient.setSyncPaused(this, false)
        ClipboardSyncClient.setAutoReenablePending(this, false)
        ClipboardSyncClient.setSawProtectedAfterPause(this, false)
        ClipboardSyncClient.cancelAccessPausedNotification(this)
        ClipboardSyncClient.logDebug("A11Y", "service_connected")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ClipboardAccessTileService.requestTileRefresh(this)
        }
        if (ClipboardSyncService.isRunning) {
            try {
                startService(
                    Intent(this, ClipboardSyncService::class.java).apply {
                        action = ClipboardSyncService.ACTION_REFRESH_NOTIFICATION
                    }
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun isImeOrSystemOverlayPackage(pkg: String): Boolean {
        if (pkg.isBlank() || pkg == "com.android.systemui") return true
        val lower = pkg.lowercase()
        if (lower.contains("inputmethod") || lower.contains("keyboard") ||
            lower.contains("gboard") || lower.contains("swiftkey")
        ) {
            return true
        }
        val defaultIme = try {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
        } catch (_: Exception) {
            ""
        }
        return defaultIme.isNotEmpty() && defaultIme.startsWith("$pkg/")
    }

    private fun hasCopyKeywordInEventTexts(event: AccessibilityEvent): Boolean {
        val texts = mutableListOf<String>()
        event.text?.forEach { cs -> cs?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it.lowercase()) } }
        event.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it.lowercase()) }
        return texts.any { t ->
            t.contains("copied") || t.contains("disalin") ||
                t.contains("clipboard") || t.contains("papan klip") ||
                t == "copy" || t == "salin" || t == "cut" || t == "potong" ||
                t.contains("gambar disalin") || t.contains("image copied")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val pkg = event.packageName?.toString() ?: ""
        val evType = event.eventType

        if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (!isImeOrSystemOverlayPackage(pkg)) {
                if (ClipboardSyncClient.isProtectedPackage(this, pkg)) {
                    ClipboardSyncClient.setProtectedAppActive(true)
                    if (ClipboardSyncClient.isAutoDisableA11yOnProtected(this)) {
                        requestDisableSelf(this, triggeredByProtectedApp = true)
                    }
                    lastEventType = evType
                    lastEventHadCopyWord = false
                    return
                } else if (pkg != packageName) {
                    ClipboardSyncClient.setProtectedAppActive(false)
                }
            }
            val hadCopy = hasCopyKeywordInEventTexts(event)
            lastEventType = evType
            lastEventHadCopyWord = hadCopy
            if (hadCopy &&
                pkg != packageName &&
                !ClipboardSyncClient.isSyncPaused(this) &&
                !ClipboardSyncClient.isProtectedAppActive() &&
                (System.currentTimeMillis() - ClipboardSyncClient.getLastRemoteWriteMs(this) >= 4000L)
            ) {
                triggerCopyCapture("win_state_copy:$pkg")
            }
            return
        }

        if (ClipboardSyncClient.isSyncPaused(this) ||
            ClipboardSyncClient.isProtectedAppActive() ||
            ClipboardSyncClient.isProtectedPackage(this, pkg)
        ) {
            return
        }

        if (!ClipboardSyncClient.isSendTextEnabled(this) && !ClipboardSyncClient.isSendImageEnabled(this)) return
        if (pkg == packageName) return

        val now = System.currentTimeMillis()
        if (now - ClipboardSyncClient.getLastRemoteWriteMs(this) < 4000L) return

        // Sefirah Copy captured - 1.1: TYPE_WINDOW_CONTENT_CHANGED right after a Copy window state.
        if (evType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (lastEventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && lastEventHadCopyWord) {
                lastEventHadCopyWord = false
                triggerCopyCapture("win_content_after_copy:$pkg")
            } else if (runForNextEventAlso) {
                val elapsed = now - lastDetectionMs
                if (pass2Cancelled || elapsed > 1200L) {
                    runForNextEventAlso = false
                } else if (elapsed >= 180L && !ClipboardQuickSendActivity.isRunning) {
                    runForNextEventAlso = false
                    launchQuickClipboardRead("pass2_content:$pkg")
                }
            }
            lastEventType = evType
            return
        }

        if (evType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED) {
            lastEventType = evType
            lastEventHadCopyWord = false
            if (pkg == "com.android.systemui") return
            if (handleTextSelectionChanged(event, pkg, now)) {
                triggerCopyCapture("selection_2x:$pkg")
            }
            return
        }

        val isSystemUi = pkg == "com.android.systemui"
        if (isSystemUi &&
            evType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
            evType != AccessibilityEvent.TYPE_ANNOUNCEMENT
        ) {
            lastEventType = evType
            return
        }

        val copyTrigger = isCopyEvent(event)
        lastEventType = evType
        lastEventHadCopyWord = copyTrigger

        if (copyTrigger) {
            triggerCopyCapture("copy_ev:$evType:$pkg")
            return
        }

        if (runForNextEventAlso) {
            val elapsed = now - lastDetectionMs
            if (pass2Cancelled || elapsed > 1200L) {
                runForNextEventAlso = false
            } else if (elapsed >= 180L && !ClipboardQuickSendActivity.isRunning) {
                runForNextEventAlso = false
                launchQuickClipboardRead("pass2_next:$evType:$pkg")
            }
        }
    }

    private fun triggerCopyCapture(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastDetectionMs < 150L) return
        lastDetectionMs = now
        pass2Cancelled = false
        if (tryDirectClipboardPush()) {
            runForNextEventAlso = false
            return
        }
        runForNextEventAlso = true
        launchQuickClipboardRead(reason)
    }

    private fun launchQuickClipboardRead(reason: String) {
        if (ClipboardQuickSendActivity.isRunning ||
            ClipboardSyncClient.isSyncPaused(this) ||
            ClipboardSyncClient.isProtectedAppActive()
        ) {
            return
        }
        ClipboardSyncClient.logDebug("A11Y", "launch:$reason")
        try {
            val intent = Intent(applicationContext, ClipboardQuickSendActivity::class.java).apply {
                putExtra("silent", true)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
            startActivity(intent)
        } catch (e: Exception) {
            ClipboardSyncClient.logDebug("A11Y", "launch_err:${e.javaClass.simpleName}:${e.message}")
        }
    }

    private fun handleTextSelectionChanged(event: AccessibilityEvent, pkg: String, now: Long): Boolean {
        val from = event.fromIndex
        val to = event.toIndex
        if (from >= 0 && to >= 0) {
            if (from != to) {
                lastSelectionActiveMs = now
                lastSelectionPkg = pkg
                selectionChangedCount = 1
                return false
            }
            val wasSelectedRecently = lastSelectionPkg == pkg &&
                lastSelectionActiveMs > 0L &&
                (now - lastSelectionActiveMs) <= 4000L
            if (wasSelectedRecently) {
                lastSelectionActiveMs = 0L
                selectionChangedCount = 0
                return true
            }
            return false
        }

        if (pkg != lastSelectionPkg || (now - lastSelectionActiveMs) > 2500L) {
            selectionChangedCount = 0
        }
        selectionChangedCount++
        lastSelectionActiveMs = now
        lastSelectionPkg = pkg
        if (selectionChangedCount >= 2) {
            selectionChangedCount = 0
            return true
        }
        return false
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        if (activeInstance === this) activeInstance = null
        mainHandler.removeCallbacksAndMessages(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ClipboardAccessTileService.requestTileRefresh(this)
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun collectNodeTexts(node: AccessibilityNodeInfo?, depth: Int, out: MutableList<String>) {
        if (node == null) return
        try {
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it.lowercase()) }
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it.lowercase()) }
            if (depth < 2) {
                val count = minOf(node.childCount, 8)
                for (i in 0 until count) {
                    val child = try {
                        node.getChild(i)
                    } catch (_: Exception) {
                        null
                    }
                    if (child != null) {
                        try {
                            collectNodeTexts(child, depth + 1, out)
                        } finally {
                            @Suppress("DEPRECATION")
                            try { child.recycle() } catch (_: Exception) {}
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun isCopyEvent(event: AccessibilityEvent): Boolean {
        val type = event.eventType
        val texts = mutableListOf<String>()
        event.text?.forEach { cs -> cs?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it.lowercase()) } }
        event.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it.lowercase()) }

        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val src = try {
                event.source
            } catch (_: Exception) {
                null
            }
            if (src != null) {
                try {
                    collectNodeTexts(src, 0, texts)
                } finally {
                    @Suppress("DEPRECATION")
                    try { src.recycle() } catch (_: Exception) {}
                }
            }
            return texts.any { t ->
                t == "copy" || t == "salin" || t == "cut" || t == "potong" ||
                    t.contains("copy ") || t.contains(" copy") ||
                    t.contains("salin ") || t.contains(" salin") ||
                    t.contains("copied") || t.contains("disalin")
            }
        }

        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_ANNOUNCEMENT
        ) {
            return texts.any { t ->
                t.contains("copied") || t.contains("disalin") ||
                    t.contains("clipboard") || t.contains("papan klip") ||
                    t.contains("gambar disalin") || t.contains("image copied")
            }
        }
        return false
    }

    private fun tryDirectClipboardPush(): Boolean {
        try {
            if (PrivilegedBridge.isShizukuAuthorized() && ClipboardSyncClient.isSendTextEnabled(this)) {
                val shizukuClip = PrivilegedBridge.readClipboardViaShizuku(this)
                if (shizukuClip != null && !ClipboardSyncClient.isSensitiveClip(shizukuClip) && shizukuClip.itemCount > 0) {
                    val shizukuText = shizukuClip.getItemAt(0).coerceToText(this)?.toString()?.trim() ?: ""
                    if (shizukuText.isNotEmpty() && !shizukuText.startsWith("content://")) {
                        ClipboardSyncClient.pushTextAsync(this, shizukuText, force = false)
                        return true
                    }
                }
            }
        } catch (_: Exception) {
        }
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            val clip = cm.primaryClip ?: return false
            if (ClipboardSyncClient.isSensitiveClip(clip)) return false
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
