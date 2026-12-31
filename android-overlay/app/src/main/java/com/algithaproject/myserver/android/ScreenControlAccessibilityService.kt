package com.algithaproject.myserver.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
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
        const val NAV_MENU = 6
        const val NAV_NOTIFICATIONS = 7
        const val NAV_QUICK_SETTINGS = 8
        const val NAV_COLLAPSE = 9
        const val NAV_MUTE = 11
        const val NAV_MEDIA_PLAY_PAUSE = 12

        @Volatile
        private var activeInstance: ScreenControlAccessibilityService? = null

        @Volatile
        var isServiceConnected: Boolean = false
            private set

        private val gestureBusy = AtomicBoolean(false)
        private val dragLock = Any()
        private const val MAX_HOLD_MS = 15_000L

        private var activeStroke: GestureDescription.StrokeDescription? = null
        private var pointerHeld: Boolean = false
        private var pointerDownMs: Long = 0L
        private var strokeInFlight: Boolean = false
        private var pendingUp: Boolean = false
        private var lastStrokeX: Float = 0f
        private var lastStrokeY: Float = 0f
        private var pendingTargetX: Float = 0f
        private var pendingTargetY: Float = 0f
        private var fallbackDownXNorm: Float = 0.5f
        private var fallbackDownYNorm: Float = 0.5f

        @Volatile private var shiftLeft: Boolean = false
        @Volatile private var shiftRight: Boolean = false
        @Volatile private var capsLock: Boolean = false
        @Volatile private var ctrlLeft: Boolean = false
        @Volatile private var ctrlRight: Boolean = false
        @Volatile private var altLeft: Boolean = false
        @Volatile private var altRight: Boolean = false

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

        fun beginPointer(xNorm: Float, yNorm: Float): Boolean {
            val svc = activeInstance ?: return false
            return svc.handlePointerDown(xNorm, yNorm)
        }

        fun movePointer(xNorm: Float, yNorm: Float): Boolean {
            val svc = activeInstance ?: return false
            return svc.handlePointerMove(xNorm, yNorm)
        }

        fun endPointer(xNorm: Float, yNorm: Float): Boolean {
            val svc = activeInstance ?: return false
            return svc.handlePointerUp(xNorm, yNorm)
        }

        fun dispatchKeyScancode(scancode: Int, pressed: Boolean, extended: Boolean): Boolean {
            val svc = activeInstance ?: return false
            return svc.handleKeyScancode(scancode, pressed, extended)
        }

        fun dispatchTextInput(text: String): Boolean {
            val svc = activeInstance ?: return false
            return svc.handleTextInsert(text)
        }

        fun releaseAllModifiers() {
            shiftLeft = false
            shiftRight = false
            ctrlLeft = false
            ctrlRight = false
            altLeft = false
            altRight = false
        }

        fun releaseAllPointers() {
            releaseAllModifiers()
            var deferredSvc: ScreenControlAccessibilityService? = null
            var deferredStroke: GestureDescription.StrokeDescription? = null
            var deferredX = 0f
            var deferredY = 0f
            synchronized(dragLock) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activeStroke != null && !strokeInFlight) {
                    deferredSvc = activeInstance
                    deferredStroke = activeStroke
                    deferredX = lastStrokeX
                    deferredY = lastStrokeY
                    activeStroke = null
                    pointerHeld = false
                    pendingUp = false
                } else if (pointerHeld && strokeInFlight) {
                    pointerHeld = false
                    pendingUp = true
                    return
                } else {
                    activeStroke = null
                    pointerHeld = false
                    pendingUp = false
                    strokeInFlight = false
                }
            }
            val svc = deferredSvc
            val stroke = deferredStroke
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && svc != null && stroke != null) {
                val path = Path().apply { moveTo(deferredX, deferredY) }
                try {
                    val endStroke = stroke.continueStroke(path, 0L, 12L, false)
                    val gesture = GestureDescription.Builder().addStroke(endStroke).build()
                    svc.dispatchGesture(gesture, null, null)
                } catch (_: Throwable) {
                }
            }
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
        releaseAllPointers()
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        isServiceConnected = false
        synchronized(dragLock) {
            activeStroke = null
            pointerHeld = false
            pendingUp = false
            strokeInFlight = false
        }
        releaseAllModifiers()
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
        if (actionCode == NAV_VOL_UP || actionCode == NAV_VOL_DOWN || actionCode == NAV_MUTE) {
            return try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
                val dir = when (actionCode) {
                    NAV_VOL_UP -> AudioManager.ADJUST_RAISE
                    NAV_VOL_DOWN -> AudioManager.ADJUST_LOWER
                    else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) AudioManager.ADJUST_TOGGLE_MUTE else AudioManager.ADJUST_MUTE
                }
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
                true
            } catch (_: Throwable) {
                false
            }
        }
        if (actionCode == NAV_MEDIA_PLAY_PAUSE) {
            return try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
                am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
                am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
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
            NAV_NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
            NAV_QUICK_SETTINGS -> GLOBAL_ACTION_QUICK_SETTINGS
            NAV_COLLAPSE -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE else GLOBAL_ACTION_BACK
            else -> return false
        }
        return try {
            performGlobalAction(globalAction)
        } catch (_: Throwable) {
            false
        }
    }

    private fun isShiftActive(): Boolean = shiftLeft || shiftRight
    private fun isCtrlActive(): Boolean = ctrlLeft || ctrlRight
    private fun isAltActive(): Boolean = altLeft || altRight

    private fun withFocusedInput(action: (AccessibilityNodeInfo) -> Boolean): Boolean {
        val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return false
        var node: AccessibilityNodeInfo? = null
        return try {
            node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            // Never inspect or overwrite obscured password fields via ACTION_SET_TEXT.
            if (node.isPassword) return false
            action(node)
        } catch (_: Throwable) {
            false
        } finally {
            try { node?.recycle() } catch (_: Throwable) {}
            try { root.recycle() } catch (_: Throwable) {}
        }
    }

    private fun readNodeTextAndSelection(node: AccessibilityNodeInfo): Triple<String, Int, Int> {
        val showingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && try {
            node.isShowingHintText
        } catch (_: Throwable) {
            false
        }
        val cur = if (showingHint) "" else (node.text?.toString() ?: "")
        val rawStart = node.textSelectionStart
        val rawEnd = node.textSelectionEnd
        val lo: Int
        val hi: Int
        if (rawStart in 0..cur.length && rawEnd in 0..cur.length) {
            lo = min(rawStart, rawEnd)
            hi = max(rawStart, rawEnd)
        } else {
            lo = cur.length
            hi = cur.length
        }
        return Triple(cur, lo, hi)
    }

    private fun applyNodeTextAndCursor(node: AccessibilityNodeInfo, nextText: String, cursorPos: Int): Boolean {
        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, nextText)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)) {
            return false
        }
        val clamped = cursorPos.coerceIn(0, nextText.length)
        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, clamped)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, clamped)
        }
        try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        } catch (_: Throwable) {
        }
        return true
    }

    private fun handleTextInsert(text: String): Boolean {
        if (text.isEmpty() || text.length > 300) return false
        return withFocusedInput { node ->
            val (cur, lo, hi) = readNodeTextAndSelection(node)
            val next = cur.substring(0, lo) + text + cur.substring(hi)
            applyNodeTextAndCursor(node, next, lo + text.length)
        }
    }

    private fun scancodeToChar(scancode: Int, uppercase: Boolean, shifted: Boolean): String? {
        return when (scancode) {
            0x02 -> if (shifted) "!" else "1"
            0x03 -> if (shifted) "@" else "2"
            0x04 -> if (shifted) "#" else "3"
            0x05 -> if (shifted) "$" else "4"
            0x06 -> if (shifted) "%" else "5"
            0x07 -> if (shifted) "^" else "6"
            0x08 -> if (shifted) "&" else "7"
            0x09 -> if (shifted) "*" else "8"
            0x0A -> if (shifted) "(" else "9"
            0x0B -> if (shifted) ")" else "0"
            0x0C -> if (shifted) "_" else "-"
            0x0D -> if (shifted) "+" else "="
            0x10 -> if (uppercase) "Q" else "q"
            0x11 -> if (uppercase) "W" else "w"
            0x12 -> if (uppercase) "E" else "e"
            0x13 -> if (uppercase) "R" else "r"
            0x14 -> if (uppercase) "T" else "t"
            0x15 -> if (uppercase) "Y" else "y"
            0x16 -> if (uppercase) "U" else "u"
            0x17 -> if (uppercase) "I" else "i"
            0x18 -> if (uppercase) "O" else "o"
            0x19 -> if (uppercase) "P" else "p"
            0x1A -> if (shifted) "{" else "["
            0x1B -> if (shifted) "}" else "]"
            0x1E -> if (uppercase) "A" else "a"
            0x1F -> if (uppercase) "S" else "s"
            0x20 -> if (uppercase) "D" else "d"
            0x21 -> if (uppercase) "F" else "f"
            0x22 -> if (uppercase) "G" else "g"
            0x23 -> if (uppercase) "H" else "h"
            0x24 -> if (uppercase) "J" else "j"
            0x25 -> if (uppercase) "K" else "k"
            0x26 -> if (uppercase) "L" else "l"
            0x27 -> if (shifted) ":" else ";"
            0x28 -> if (shifted) "\"" else "'"
            0x29 -> if (shifted) "~" else "`"
            0x2B -> if (shifted) "|" else "\\"
            0x2C -> if (uppercase) "Z" else "z"
            0x2D -> if (uppercase) "X" else "x"
            0x2E -> if (uppercase) "C" else "c"
            0x2F -> if (uppercase) "V" else "v"
            0x30 -> if (uppercase) "B" else "b"
            0x31 -> if (uppercase) "N" else "n"
            0x32 -> if (uppercase) "M" else "m"
            0x33 -> if (shifted) "<" else ","
            0x34 -> if (shifted) ">" else "."
            0x35 -> if (shifted) "?" else "/"
            0x39 -> " "
            else -> null
        }
    }

    private fun handleKeyScancode(scancode: Int, pressed: Boolean, extended: Boolean): Boolean {
        when {
            !extended && scancode == 0x2A -> { shiftLeft = pressed; return true }
            !extended && scancode == 0x36 -> { shiftRight = pressed; return true }
            !extended && scancode == 0x1D -> { ctrlLeft = pressed; return true }
            extended && scancode == 0x1D -> { ctrlRight = pressed; return true }
            !extended && scancode == 0x38 -> { altLeft = pressed; return true }
            extended && scancode == 0x38 -> { altRight = pressed; return true }
            !extended && scancode == 0x3A -> { if (pressed) capsLock = !capsLock; return true }
        }
        if (!pressed) return true

        if (extended && (scancode == 0x5B || scancode == 0x5C)) {
            return performNav(NAV_HOME)
        }
        if (!extended && scancode == 0x01) {
            return performNav(NAV_BACK)
        }
        if (isCtrlActive() && !isAltActive() && !extended) {
            return when (scancode) {
                0x1E -> withFocusedInput { node ->
                    val (cur, _, _) = readNodeTextAndSelection(node)
                    val args = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cur.length)
                    }
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
                }
                0x2E -> withFocusedInput { it.performAction(AccessibilityNodeInfo.ACTION_COPY) }
                0x2F -> withFocusedInput { it.performAction(AccessibilityNodeInfo.ACTION_PASTE) }
                0x2D -> withFocusedInput { it.performAction(AccessibilityNodeInfo.ACTION_CUT) }
                else -> false
            }
        }
        if (isAltActive()) return false

        if (!extended && scancode == 0x0E) {
            return withFocusedInput { node ->
                val (cur, lo, hi) = readNodeTextAndSelection(node)
                if (lo != hi) {
                    applyNodeTextAndCursor(node, cur.substring(0, lo) + cur.substring(hi), lo)
                } else if (lo > 0) {
                    val delStart = if (lo >= 2 && Character.isLowSurrogate(cur[lo - 1]) && Character.isHighSurrogate(cur[lo - 2])) lo - 2 else lo - 1
                    applyNodeTextAndCursor(node, cur.substring(0, delStart) + cur.substring(lo), delStart)
                } else {
                    false
                }
            }
        }
        if (extended && scancode == 0x53) {
            return withFocusedInput { node ->
                val (cur, lo, hi) = readNodeTextAndSelection(node)
                if (lo != hi) {
                    applyNodeTextAndCursor(node, cur.substring(0, lo) + cur.substring(hi), lo)
                } else if (lo < cur.length) {
                    val delEnd = if (lo + 1 < cur.length && Character.isHighSurrogate(cur[lo]) && Character.isLowSurrogate(cur[lo + 1])) lo + 2 else lo + 1
                    applyNodeTextAndCursor(node, cur.substring(0, lo) + cur.substring(delEnd), lo)
                } else {
                    false
                }
            }
        }
        if (extended && (scancode == 0x4B || scancode == 0x4D || scancode == 0x47 || scancode == 0x4F)) {
            return withFocusedInput { node ->
                val (cur, lo, hi) = readNodeTextAndSelection(node)
                val nextPos = when (scancode) {
                    0x4B -> if (lo != hi) lo else max(0, lo - 1)
                    0x4D -> if (lo != hi) hi else min(cur.length, hi + 1)
                    0x47 -> 0
                    else -> cur.length
                }
                val args = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, nextPos)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, nextPos)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
            }
        }
        if (!extended && scancode == 0x1C) {
            return withFocusedInput { node ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                ) {
                    true
                } else if (node.isMultiLine) {
                    val (cur, lo, hi) = readNodeTextAndSelection(node)
                    applyNodeTextAndCursor(node, cur.substring(0, lo) + "\n" + cur.substring(hi), lo + 1)
                } else {
                    false
                }
            }
        }

        if (!extended) {
            val shifted = isShiftActive()
            val uppercase = shifted xor capsLock
            val ch = scancodeToChar(scancode, uppercase = uppercase, shifted = shifted) ?: return false
            return handleTextInsert(ch)
        }
        return false
    }

    private fun handlePointerDown(xNorm: Float, yNorm: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            synchronized(dragLock) {
                fallbackDownXNorm = xNorm.coerceIn(0f, 1f)
                fallbackDownYNorm = yNorm.coerceIn(0f, 1f)
                pointerHeld = true
            }
            return true
        }
        val (w, h) = screenSize()
        val px = clampCoord(xNorm, w)
        val py = clampCoord(yNorm, h)
        var initialStroke: GestureDescription.StrokeDescription? = null
        synchronized(dragLock) {
            if (strokeInFlight || activeStroke != null) {
                return false
            }
            lastStrokeX = px
            lastStrokeY = py
            pendingTargetX = px
            pendingTargetY = py
            pointerHeld = true
            pendingUp = false
            pointerDownMs = SystemClock.uptimeMillis()
            val path = Path().apply { moveTo(px, py) }
            initialStroke = GestureDescription.StrokeDescription(path, 0L, 40L, true)
            strokeInFlight = true
            gestureBusy.set(true)
        }
        return dispatchContinuousStroke(initialStroke!!)
    }

    private fun handlePointerMove(xNorm: Float, yNorm: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false
        }
        val (w, h) = screenSize()
        val px = clampCoord(xNorm, w)
        val py = clampCoord(yNorm, h)
        var nextStroke: GestureDescription.StrokeDescription? = null
        synchronized(dragLock) {
            if (!pointerHeld) return false
            pendingTargetX = px
            pendingTargetY = py
            if (!strokeInFlight && activeStroke != null) {
                nextStroke = buildNextContinuationLocked(willContinue = true, durMs = 24L)
            }
        }
        return if (nextStroke != null) dispatchContinuousStroke(nextStroke!!) else true
    }

    private fun handlePointerUp(xNorm: Float, yNorm: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            val downX: Float
            val downY: Float
            synchronized(dragLock) {
                if (!pointerHeld) return false
                pointerHeld = false
                downX = fallbackDownXNorm
                downY = fallbackDownYNorm
            }
            val ux = xNorm.coerceIn(0f, 1f)
            val uy = yNorm.coerceIn(0f, 1f)
            return if (abs(ux - downX) < 0.02f && abs(uy - downY) < 0.02f) {
                performTap(ux, uy)
            } else {
                performDrag(downX, downY, ux, uy, 160L)
            }
        }
        val (w, h) = screenSize()
        val px = clampCoord(xNorm, w)
        val py = clampCoord(yNorm, h)
        var closingStroke: GestureDescription.StrokeDescription? = null
        var fallbackTap = false
        synchronized(dragLock) {
            pendingTargetX = px
            pendingTargetY = py
            pointerHeld = false
            pendingUp = true
            if (!strokeInFlight) {
                if (activeStroke != null) {
                    pendingUp = false
                    closingStroke = buildNextContinuationLocked(willContinue = false, durMs = 16L)
                } else {
                    pendingUp = false
                    fallbackTap = true
                }
            }
        }
        if (closingStroke != null) {
            return dispatchContinuousStroke(closingStroke!!)
        }
        return if (fallbackTap) performTap(xNorm, yNorm) else true
    }

    private fun buildNextContinuationLocked(
        willContinue: Boolean,
        durMs: Long
    ): GestureDescription.StrokeDescription? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val prev = activeStroke ?: return null
        val sx = lastStrokeX
        val sy = lastStrokeY
        val ex = pendingTargetX
        val ey = pendingTargetY
        val path = Path().apply {
            moveTo(sx, sy)
            if (hypot((ex - sx).toDouble(), (ey - sy).toDouble()) >= 0.5) {
                lineTo(ex, ey)
            }
        }
        lastStrokeX = ex
        lastStrokeY = ey
        val next = prev.continueStroke(path, 0L, durMs, willContinue)
        activeStroke = if (willContinue) next else null
        strokeInFlight = true
        gestureBusy.set(true)
        return next
    }

    private fun dispatchContinuousStroke(stroke: GestureDescription.StrokeDescription): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val ok = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        var next: GestureDescription.StrokeDescription? = null
                        synchronized(dragLock) {
                            strokeInFlight = false
                            if (activeStroke == null && !pointerHeld && !pendingUp) {
                                gestureBusy.set(false)
                                return
                            }
                            if (activeStroke == null) {
                                activeStroke = stroke
                            }
                            val timedOut = pointerHeld &&
                                (SystemClock.uptimeMillis() - pointerDownMs) >= MAX_HOLD_MS
                            if (pendingUp || timedOut) {
                                pendingUp = false
                                pointerHeld = false
                                next = buildNextContinuationLocked(willContinue = false, durMs = 16L)
                            } else if (pointerHeld) {
                                val dist = hypot(
                                    (pendingTargetX - lastStrokeX).toDouble(),
                                    (pendingTargetY - lastStrokeY).toDouble()
                                )
                                val dur = if (dist >= 1.5) 24L else 80L
                                next = buildNextContinuationLocked(willContinue = true, durMs = dur)
                            } else {
                                activeStroke = null
                                gestureBusy.set(false)
                            }
                        }
                        if (next != null) {
                            dispatchContinuousStroke(next!!)
                        }
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        synchronized(dragLock) {
                            activeStroke = null
                            pointerHeld = false
                            pendingUp = false
                            strokeInFlight = false
                        }
                        gestureBusy.set(false)
                    }
                },
                null
            )
            if (!ok) {
                synchronized(dragLock) {
                    activeStroke = null
                    pointerHeld = false
                    pendingUp = false
                    strokeInFlight = false
                }
                gestureBusy.set(false)
            }
            ok
        } catch (_: Throwable) {
            synchronized(dragLock) {
                activeStroke = null
                pointerHeld = false
                pendingUp = false
                strokeInFlight = false
            }
            gestureBusy.set(false)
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
