package com.algithaproject.myserver.android

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * Isolated translucent helper Activity (taskAffinity="", launchMode="singleInstance").
 * Never pulls MainActivity to the foreground. Handles:
 * 1. Android Share Sheet (ACTION_SEND with text or image content) -> uploads and shows Toast only.
 * 2. Quick Settings Tile / Notification / Accessibility copy trigger -> reads primaryClip
 *    (image URI or text), uploads via streaming I/O, shows Toast only, and exits silently.
 */
class ClipboardQuickSendActivity : Activity() {

    private var dispatched = false
    private var silent = false

    private fun showAppToast(msg: String) {
        val appCtx = applicationContext
        Handler(Looper.getMainLooper()).post {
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        silent = intent?.getBooleanExtra("silent", false) ?: false
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)

        val inIntent = intent
        if (inIntent != null && inIntent.action == Intent.ACTION_SEND) {
            dispatched = true
            handleShareSendIntent(inIntent)
            finishSilently()
        }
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
                if (uri != null) {
                    ClipboardSyncClient.pushClipboardImageUriAsync(appCtx, uri, force = true) { ok ->
                        showAppToast(if (ok) "Image sent to devices" else "Could not send image")
                    }
                } else {
                    showAppToast("No image found")
                }
            }
        } catch (_: Exception) {
            showAppToast("Could not share to devices")
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || dispatched) return
        dispatched = true
        val appCtx = applicationContext
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            if (ClipboardSyncClient.isSensitiveClip(clip)) {
                if (!silent) showAppToast("Skipped sensitive clipboard item")
                return
            }
            val item = if (clip != null && clip.itemCount > 0) clip.getItemAt(0) else null
            val uri = item?.uri
            val uriMime = if (uri != null) (contentResolver.getType(uri) ?: "") else ""
            if (uri != null && (uriMime.startsWith("image/", true) || clip?.description?.hasMimeType("image/*") == true)) {
                ClipboardSyncClient.pushClipboardImageUriAsync(appCtx, uri, force = !silent) { ok ->
                    if (ok) {
                        showAppToast("Image sent to devices")
                    } else if (!silent) {
                        showAppToast("Could not send image")
                    }
                }
            } else {
                val text = item?.coerceToText(this)?.toString()?.trim() ?: ""
                if (text.isNotEmpty() && !text.startsWith("content://")) {
                    ClipboardSyncClient.pushTextAsync(appCtx, text, force = !silent) { ok ->
                        if (ok) {
                            showAppToast("Copied to devices")
                        } else if (!silent) {
                            showAppToast("Could not send clipboard")
                        }
                    }
                } else if (!silent) {
                    showAppToast("Clipboard is empty")
                }
            }
        } catch (_: Exception) {
        } finally {
            finishSilently()
        }
    }
}
