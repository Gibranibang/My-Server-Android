package com.algithaproject.myserver.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Material Round (wavy-dot) seekbar matching My-Server Web/Desktop & Music Player 1:1.
 * Draws an animated lime wave while playing, straightens when paused/scrubbing,
 * and stops its animation callback whenever idle or detached.
 */
class MaterialRoundSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var max: Int = 1000
        set(value) {
            field = value.coerceAtLeast(1)
            progress = progress.coerceIn(0, field)
            invalidate()
        }

    var progress: Int = 0
        set(value) {
            val clamped = value.coerceIn(0, max)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var isWavePlaying: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                lastFrameNs = 0L
                scheduleNextFrameIfNeeded()
                invalidate()
            }
        }

    var onSeekStart: (() -> Unit)? = null
    var onSeekChanged: ((progress: Int, fromUser: Boolean) -> Unit)? = null
    var onSeekStop: ((progress: Int) -> Unit)? = null

    private var isScrubbing = false
    private var waveAmp = 0f
    private var wavePhase = 0f
    private var lastFrameNs = 0L
    private var frameScheduled = false

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private val trackInactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(61, 244, 246, 248) // rgba(244,246,248,0.24)
        strokeWidth = dp(4f)
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }

    private val trackActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A6D957")
        strokeWidth = dp(4f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        style = Paint.Style.STROKE
    }

    private val thumbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A6D957")
        style = Paint.Style.FILL
    }

    private val thumbStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#111D04")
        strokeWidth = dp(1.5f)
        style = Paint.Style.STROKE
    }

    private val wavePath = Path()

    private val animRunnable = Runnable {
        frameScheduled = false
        if (!isAttachedToWindow || visibility != VISIBLE) return@Runnable
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = dp(36f).toInt()
        val h = resolveSize(desiredH, heightMeasureSpec)
        val w = resolveSize((dp(160f)).toInt(), widthMeasureSpec)
        setMeasuredDimension(w, h)
    }

    private fun scheduleNextFrameIfNeeded() {
        if (frameScheduled || !isAttachedToWindow || visibility != VISIBLE) return
        val targetAmp = if (isWavePlaying && !isScrubbing) 1f else 0f
        if ((isWavePlaying && !isScrubbing) || abs(targetAmp - waveAmp) >= 0.008f) {
            frameScheduled = true
            postOnAnimation(animRunnable)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val nowNs = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0.016f else ((nowNs - lastFrameNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
        lastFrameNs = nowNs

        val targetAmp = if (isWavePlaying && !isScrubbing) 1f else 0f
        waveAmp += (targetAmp - waveAmp) * min(1f, dt * 8.5f)
        if (abs(targetAmp - waveAmp) < 0.008f) waveAmp = targetAmp
        if (isWavePlaying && !isScrubbing) {
            wavePhase += dt * 5.2f
        }

        val cy = h * 0.5f
        val dotR = dp(if (isScrubbing) 8.5f else 7f)
        val pad = dp(8.5f)
        val frac = (progress.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        val dotTx = pad + frac * max(0f, w - pad * 2f)

        // Inactive track
        if (dotTx < w - pad) {
            canvas.drawLine(dotTx, cy, w - pad, cy, trackInactivePaint)
        }

        // Active wavy track
        if (dotTx > pad) {
            wavePath.reset()
            val ampPx = waveAmp * dp(3.5f)
            val wavelengthPx = dp(28f).coerceAtLeast(12f)
            val freq = (PI * 2.0 / wavelengthPx.toDouble()).toFloat()
            val step = max(1.5f, 2f * density)
            var x = pad
            var first = true
            while (x <= dotTx) {
                val y = cy + sin((x * freq - wavePhase).toDouble()).toFloat() * ampPx
                if (first) {
                    wavePath.moveTo(x, y)
                    first = false
                } else {
                    wavePath.lineTo(x, y)
                }
                x += step
            }
            val endY = cy + sin((dotTx * freq - wavePhase).toDouble()).toFloat() * ampPx
            wavePath.lineTo(dotTx, endY)
            canvas.drawPath(wavePath, trackActivePaint)
        }

        // Round dot thumb
        canvas.drawCircle(dotTx, cy, dotR, thumbFillPaint)
        canvas.drawCircle(dotTx, cy, dotR, thumbStrokePaint)

        if ((isWavePlaying && !isScrubbing) || abs(targetAmp - waveAmp) >= 0.008f) {
            scheduleNextFrameIfNeeded()
        } else {
            lastFrameNs = 0L
        }
    }

    private fun progressFromX(x: Float): Int {
        val pad = dp(8.5f)
        val usable = (width.toFloat() - pad * 2f).coerceAtLeast(1f)
        val frac = ((x - pad) / usable).coerceIn(0f, 1f)
        return (frac * max).toInt().coerceIn(0, max)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isScrubbing = true
                onSeekStart?.invoke()
                val next = progressFromX(event.x)
                progress = next
                onSeekChanged?.invoke(next, true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val next = progressFromX(event.x)
                progress = next
                onSeekChanged?.invoke(next, true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isScrubbing = false
                parent?.requestDisallowInterceptTouchEvent(false)
                val finalProg = progressFromX(event.x)
                progress = finalProg
                onSeekStop?.invoke(finalProg)
                lastFrameNs = 0L
                scheduleNextFrameIfNeeded()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(animRunnable)
        frameScheduled = false
        super.onDetachedFromWindow()
    }
}
