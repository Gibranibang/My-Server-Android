package com.algithaproject.myserver.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Dedicated AccessibilityService strictly for Remote Phone touch gesture injection
 * and global navigation actions (Back, Home, Recents, Notifications).
 *
 * Completely isolated from `ClipboardAccessibilityService.kt`.
 */
class ScreenControlAccessibilityService : AccessibilityService() {

    companion object {
        const val NAV_BACK = 0
        const val NAV_HOME = 1
        const val NAV_RECENTS = 2
        const val NAV_VOL_UP = 3
        const val NAV_VOL_DOWN = 4
        const val NAV_POWER = 5

        @Volatile
        private var activeInstance: ScreenControlAccessibilityService? = null

        @Volatile
        var isServiceConnected: Boolean = false
            private set

        private val gestureBusy = AtomicBoolean(false)

        fun isEnabledInSettings(context: Context): Boolean {
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                val target = "${context.packageName}/${ScreenControlAccessibilityService::class.java.name}"
                enabled.split(':').any { it.trim().equals(target, ignoreCase = true) }
            } catch (_: Throwable) {
                false
            }
        }

        fun dispatchTap(xNorm: Float, yNorm: Float): Boolean {
            val svc = activeInstance ?: return false
            return svc.performTap(xNorm, yNorm)
        }

        fun dispatchDrag(
            x1Norm: Float,
            y1Norm: Float,
            x2Norm: Float,
            y2Norm: Float,
            durationMs: Long = 160L
        ): Boolean {
            val svc = activeInstance ?: return false
            return svc.performDrag(x1Norm, y1Norm, x2Norm, y2Norm, durationMs)
        }

        fun dispatchScroll(dx: Int, dy: Int): Boolean {
            val svc = activeInstance ?: return false
            return svc.performScroll(dx, dy)
        }

        fun performNavAction(actionCode: Int): Boolean {
            val svc = activeInstance ?: return false
            return svc.performNav(actionCode)
        }

        fun releaseAllPointers() {
            gestureBusy.set(false)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        isServiceConnected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Gesture-only service; does not inspect UI content or clipboard.
    }

    override fun onInterrupt() {
        gestureBusy.set(false)
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        isServiceConnected = false
        gestureBusy.set(false)
        super.onDestroy()
    }

    private fun screenSize(): Pair<Float, Float> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val b = wm.currentWindowMetrics.bounds
            max(1, b.width()).toFloat() to max(1, b.height()).toFloat()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(dm)
            max(1, dm.widthPixels).toFloat() to max(1, dm.heightPixels).toFloat()
        }
    }

    private fun clampCoord(norm: Float, size: Float): Float {
        if (norm.isNaN()) return size * 0.5f
        return (norm.coerceIn(0f, 1f) * size).coerceIn(1f, max(1f, size - 1f))
    }

    private fun performTap(xNorm: Float, yNorm: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val (w, h) = screenSize()
        val x = clampCoord(xNorm, w)
        val y = clampCoord(yNorm, h)
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 42L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchSafe(gesture)
    }

    private fun performDrag(
        x1Norm: Float,
        y1Norm: Float,
        x2Norm: Float,
        y2Norm: Float,
        durationMs: Long
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val (w, h) = screenSize()
        val x1 = clampCoord(x1Norm, w)
        val y1 = clampCoord(y1Norm, h)
        val x2 = clampCoord(x2Norm, w)
        val y2 = clampCoord(y2Norm, h)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val clampedDur = durationMs.coerceIn(40L, 800L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, clampedDur)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchSafe(gesture)
    }

    private fun performScroll(dx: Int, dy: Int): Boolean {
        if (abs(dx) < 2 && abs(dy) < 2) return false
        val fx = (dx.toFloat() / 800f).coerceIn(-0.35f, 0.35f)
        val fy = (dy.toFloat() / 800f).coerceIn(-0.35f, 0.35f)
        val startX = 0.5f
        val startY = 0.5f
        val endX = min(0.9f, max(0.1f, startX + fx))
        val endY = min(0.9f, max(0.1f, startY + fy))
        return performDrag(startX, startY, endX, endY, 180L)
    }

    private fun performNav(actionCode: Int): Boolean {
        if (actionCode == NAV_VOL_UP || actionCode == NAV_VOL_DOWN) {
            return try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
                val dir = if (actionCode == NAV_VOL_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
                true
            } catch (_: Throwable) {
                false
            }
        }
        val globalAction = when (actionCode) {
            NAV_BACK -> GLOBAL_ACTION_BACK
            NAV_HOME -> GLOBAL_ACTION_HOME
            NAV_RECENTS -> GLOBAL_ACTION_RECENTS
            NAV_POWER -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) GLOBAL_ACTION_POWER_DIALOG else return false
            else -> return false
        }
        return try {
            performGlobalAction(globalAction)
        } catch (_: Throwable) {
            false
        }
    }

    private fun dispatchSafe(gesture: GestureDescription): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        if (!gestureBusy.compareAndSet(false, true)) {
            return false
        }
        return try {
            val ok = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        gestureBusy.set(false)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        gestureBusy.set(false)
                    }
                },
                null
            )
            if (!ok) gestureBusy.set(false)
            ok
        } catch (_: Throwable) {
            gestureBusy.set(false)
            false
        }
    }
}
