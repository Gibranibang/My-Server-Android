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
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast

/**
 * Isolated 1x1 translucent helper Activity (taskAffinity="", launchMode="singleInstance").
 * Uses FLAG_NOT_TOUCH_MODAL and dimAmount = 0f so it never blocks touch input or dims
 * the screen while briefly acquiring focus to read Android 10+ primaryClip.
 */
class ClipboardQuickSendActivity : Activity() {

    private var dispatched = false
    private var silent = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val safetyTimeoutRunnable = Runnable { finishSilently() }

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
        mainHandler.removeCallbacks(safetyTimeoutRunnable)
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
            window?.apply {
                setLayout(1, 1)
                setGravity(Gravity.TOP or Gravity.START)
                setDimAmount(0f)
                addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                )
            }
        } catch (_: Exception) {
        }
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
        mainHandler.removeCallbacks(safetyTimeoutRunnable)
        val settleDelay = if (silent) 80L else 0L
        if (settleDelay > 0L) {
            mainHandler.postDelayed({
                readAndPushClipboard()
                finishSilently()
            }, settleDelay)
        } else {
            readAndPushClipboard()
            finishSilently()
        }
    }

    private fun readAndPushClipboard() {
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
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
