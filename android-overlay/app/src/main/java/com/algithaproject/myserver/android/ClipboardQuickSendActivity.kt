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
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast

/**
 * Isolated transparent helper Activity (taskAffinity="", launchMode="singleInstance").
 * Matches Sefirah's ClipboardChangeActivity pattern: full MATCH_PARENT alpha=0f View
 * with dimAmount=0f, FLAG_NOT_TOUCH_MODAL, and FLAG_LAYOUT_NO_LIMITS so Android 10-15
 * reliably grants window focus to read primaryClip without dimming or blocking touches.
 */
class ClipboardQuickSendActivity : Activity() {

    companion object {
        @Volatile
        var isRunning: Boolean = false
    }

    private var dispatched = false
    private var silent = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val safetyTimeoutRunnable = Runnable {
        ClipboardSyncClient.logDebug("QS", "timeout_no_focus")
        finishSilently()
    }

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
        isRunning = false
        ClipboardAccessibilityService.lastQuickSendFinishedMs = System.currentTimeMillis()
        mainHandler.removeCallbacks(safetyTimeoutRunnable)
        try {
            if (silent) {
                finish()
            } else {
                finishAndRemoveTask()
            }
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isRunning = true
        ClipboardSyncClient.logDebug("QS", "onCreate silent=${intent?.getBooleanExtra("silent", false) ?: false}")
        configureNonIntrusiveWindow()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)

        processIncomingIntent(intent)
    }

    override fun onNewIntent(newIntent: Intent?) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        dispatched = false
        processIncomingIntent(newIntent)
    }

    private fun processIncomingIntent(inIntent: Intent?) {
        silent = inIntent?.getBooleanExtra("silent", false) ?: false
        if (inIntent != null && inIntent.action == Intent.ACTION_SEND) {
            dispatched = true
            handleShareSendIntent(inIntent)
            finishSilently()
            return
        }
        mainHandler.removeCallbacks(safetyTimeoutRunnable)
        mainHandler.postDelayed(safetyTimeoutRunnable, 1200L)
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
        ClipboardSyncClient.logDebug("QS", "focus_ok silent=$silent")
        mainHandler.removeCallbacks(safetyTimeoutRunnable)
        val foundImmediate = readAndPushClipboard()
        if (foundImmediate) {
            ClipboardAccessibilityService.cancelPass2()
            finishSilently()
            return
        }
        if (silent) {
            mainHandler.postDelayed({
                if (readAndPushClipboard()) {
                    ClipboardAccessibilityService.cancelPass2()
                }
                finishSilently()
            }, 60L)
        } else {
            finishSilently()
        }
    }

    private fun readAndPushClipboard(): Boolean {
        val appCtx = applicationContext
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            if (clip == null) {
                ClipboardSyncClient.logDebug("QS", "primaryClip=null")
                return false
            }
            if (ClipboardSyncClient.isSensitiveClip(clip)) {
                if (!silent) showAppToast("Skipped sensitive clipboard item")
                return true
            }
            val item = if (clip.itemCount > 0) clip.getItemAt(0) else null
            val uri = item?.uri
            val uriMime = if (uri != null) (contentResolver.getType(uri) ?: "") else ""
            if (uri != null && (uriMime.startsWith("image/", true) || clip.description?.hasMimeType("image/*") == true)) {
                ClipboardSyncClient.pushClipboardImageUriAsync(appCtx, uri, force = !silent) { ok ->
                    if (ok) {
                        showAppToast("Image sent to devices")
                    } else if (!silent) {
                        showAppToast("Could not send image")
                    }
                }
                return true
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
                    return true
                } else if (!silent) {
                    showAppToast("Clipboard is empty")
                }
            }
        } catch (_: Exception) {
        }
        return false
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
