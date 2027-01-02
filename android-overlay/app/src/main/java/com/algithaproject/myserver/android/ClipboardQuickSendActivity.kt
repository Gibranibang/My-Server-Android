package com.algithaproject.myserver.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import java.util.Locale

/**
 * Exported ACTION_SEND helper Activity for sharing text/images straight to clipboard sync.
 * Only accepts ACTION_SEND (never reads primaryClip and ignores any `silent` extra).
 * Internal silent/tile/notification clipboard reads live in non-exported ClipboardSilentReadActivity.
 */
class ClipboardQuickSendActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun showAppToast(msg: String) {
        val appCtx = applicationContext
        mainHandler.post {
            try {
                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
    }

    private fun finishSilently() {
        try {
            finishAndRemoveTask()
        } catch (_: Exception) {
            finish()
        }
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun configureNonIntrusiveWindow() {
        try {
            setContentView(
                View(this).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    alpha = 0f
                }
            )
            window?.attributes = window?.attributes?.apply {
                dimAmount = 0f
                flags = flags or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            }
        } catch (_: Exception) {
        }
    }

    private fun isAllowedExternalContentUri(uri: Uri): Boolean {
        if (!"content".equals(uri.scheme, ignoreCase = true)) return false
        val auth = uri.authority?.lowercase(Locale.ROOT).orEmpty()
        val ownPkg = packageName.lowercase(Locale.ROOT)
        if (auth.isEmpty()) return false
        if (auth == ownPkg || auth.startsWith("$ownPkg.")) {
            return SelfShareUriGuard.isAuthorizedSelfUri(this, uri)
        }
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureNonIntrusiveWindow()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        processIncomingIntent(intent)
    }

    override fun onNewIntent(newIntent: Intent?) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        processIncomingIntent(newIntent)
    }

    private fun processIncomingIntent(inIntent: Intent?) {
        if (inIntent != null && inIntent.action == Intent.ACTION_SEND) {
            handleShareSendIntent(inIntent)
        } else {
            ClipboardSyncClient.logDebug("QS", "rejected_non_send_action=${inIntent?.action ?: "null"}")
        }
        finishSilently()
    }

    private fun handleShareSendIntent(inIntent: Intent) {
        val type = inIntent.type ?: ""
        val appCtx = applicationContext
        try {
            if (type.startsWith("text/", ignoreCase = true)) {
                val text = inIntent.getStringExtra(Intent.EXTRA_TEXT)?.trim() ?: ""
                if (text.isNotEmpty()) {
                    ClipboardSyncClient.pushTextAsync(appCtx, text, force = true) { ok ->
                        showAppToast(if (ok) "Text sent to devices" else "Could not send text")
                    }
                } else {
                    showAppToast("Shared text is empty")
                }
            } else if (type.startsWith("image/", ignoreCase = true)) {
                @Suppress("DEPRECATION")
                val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    inIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    inIntent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null && isAllowedExternalContentUri(uri)) {
                    ClipboardSyncClient.pushClipboardImageUriAsync(appCtx, uri, force = true) { ok ->
                        showAppToast(if (ok) "Image sent to devices" else "Could not send image")
                    }
                } else if (uri != null) {
                    ClipboardSyncClient.logDebug("QS", "rejected_uri_scheme_or_auth")
                    showAppToast("Unsupported shared image source")
                } else {
                    showAppToast("No image found")
                }
            }
        } catch (_: Exception) {
            showAppToast("Could not share to devices")
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
