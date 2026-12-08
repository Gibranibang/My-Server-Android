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

/**
 * Lightweight AccessibilityService for automatic background clipboard sync.
 * Preserves canRetrieveWindowContent for accurate copy detection while supporting
 * protected apps, sensitive clipboard filtering, and 1-tap disableSelf pause.
 */
class ClipboardAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var activeInstance: ClipboardAccessibilityService? = null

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

        fun requestDisableSelf(context: Context): Boolean {
            val appCtx = context.applicationContext
            ClipboardSyncClient.setProtectedAppActive(false)
            ClipboardSyncClient.setSyncPaused(appCtx, true)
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

    private var lastCheckMs: Long = 0L
    private var lastQuickLaunchMs: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        ClipboardSyncClient.setProtectedAppActive(false)
        ClipboardSyncClient.setSyncPaused(this, false)
        ClipboardSyncClient.cancelAccessPausedNotification(this)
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val pkg = event.packageName?.toString() ?: ""

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (!isImeOrSystemOverlayPackage(pkg)) {
                if (ClipboardSyncClient.isProtectedPackage(this, pkg)) {
                    ClipboardSyncClient.setProtectedAppActive(true)
                    if (ClipboardSyncClient.isAutoDisableA11yOnProtected(this)) {
                        requestDisableSelf(this)
                    }
                    return
                } else if (pkg != packageName) {
                    ClipboardSyncClient.setProtectedAppActive(false)
                }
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
                if (ClipboardSyncClient.isSyncPaused(this) || ClipboardSyncClient.isProtectedAppActive()) {
                    return@postDelayed
                }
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
