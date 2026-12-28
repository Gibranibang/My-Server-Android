package com.algithaproject.myserver.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class ZoomablePhotoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    var onSingleTap: (() -> Unit)? = null
    var onVerticalDismissDrag: ((dy: Float, progress: Float) -> Unit)? = null
    var onVerticalDismissCommit: ((dy: Float) -> Unit)? = null
    var onVerticalDismissCancel: (() -> Unit)? = null

    private val matrixValues = FloatArray(9)
    private val displayMatrix = Matrix()
    private val baseMatrix = Matrix()

    private var minScale = 1f
    private var maxScale = 4.5f
    private var currentScale = 1f
    private var translateX = 0f
    private var translateY = 0f
    private var drawableWidth = 0f
    private var drawableHeight = 0f

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private var isPanning = false
    private var isVerticalDismissing = false
    private var edgeOverscrollX = 0f
    private var velocityTracker: VelocityTracker? = null
    private var zoomAnimator: ValueAnimator? = null
    private var dismissAnimator: ValueAnimator? = null

    private val touchSlopPx = dp(12f)
    private val edgeReleaseThresholdPx = dp(44f)
    private val dismissCommitDistPx = dp(96f)

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val target = (currentScale * factor).coerceIn(minScale, maxScale)
                val appliedFactor = if (currentScale > 0f) target / currentScale else 1f
                currentScale = target
                applyZoomAround(appliedFactor, detector.focusX, detector.focusY)
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val target = if (currentScale > 1.15f) 1f else 2.5f
                animateZoomTo(target, e.x, e.y)
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
        isFocusable = true
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        fitToView()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        fitToView()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitToView()
    }

    private fun fitToView() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 1f || vh <= 1f) return
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (dw <= 1f || dh <= 1f) return

        drawableWidth = dw
        drawableHeight = dh
        val scale = min(vw / dw, vh / dh)
        val dx = (vw - dw * scale) * 0.5f
        val dy = (vh - dh * scale) * 0.5f
        baseMatrix.reset()
        baseMatrix.postScale(scale, scale)
        baseMatrix.postTranslate(dx, dy)

        currentScale = 1f
        translateX = 0f
        translateY = 0f
        edgeOverscrollX = 0f
        updateMatrix()
    }

    private fun clampTranslations() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 1f || vh <= 1f || drawableWidth <= 1f || drawableHeight <= 1f) return
        val baseScale = min(vw / drawableWidth, vh / drawableHeight)
        val scaledW = drawableWidth * baseScale * currentScale
        val scaledH = drawableHeight * baseScale * currentScale
        val maxTx = max(0f, (scaledW - vw) * 0.5f)
        val maxTy = max(0f, (scaledH - vh) * 0.5f)
        translateX = translateX.coerceIn(-maxTx, maxTx)
        translateY = translateY.coerceIn(-maxTy, maxTy)
    }

    private fun applyZoomAround(factor: Float, focusX: Float, focusY: Float) {
        val cx = width * 0.5f
        val cy = height * 0.5f
        val dfx = focusX - cx
        val dfy = focusY - cy
        translateX = dfx - (dfx - translateX) * factor
        translateY = dfy - (dfy - translateY) * factor
        if (currentScale <= 1.01f) {
            currentScale = 1f
            translateX = 0f
            translateY = 0f
        } else {
            clampTranslations()
        }
        updateMatrix()
    }

    private fun updateMatrix() {
        displayMatrix.set(baseMatrix)
        val cx = width * 0.5f
        val cy = height * 0.5f
        displayMatrix.postScale(currentScale, currentScale, cx, cy)
        displayMatrix.postTranslate(translateX, translateY)
        imageMatrix = displayMatrix
    }

    private fun animateZoomTo(targetScale: Float, focusX: Float, focusY: Float) {
        zoomAnimator?.cancel()
        val startScale = currentScale
        val startTx = translateX
        val startTy = translateY
        val target = targetScale.coerceIn(minScale, maxScale)

        val endTx: Float
        val endTy: Float
        if (target <= 1.01f) {
            endTx = 0f
            endTy = 0f
        } else {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val ratio = if (startScale > 0f) target / startScale else 1f
            var tx = (focusX - cx) - ((focusX - cx) - startTx) * ratio
            var ty = (focusY - cy) - ((focusY - cy) - startTy) * ratio
            val baseScale = min(width / drawableWidth.coerceAtLeast(1f), height / drawableHeight.coerceAtLeast(1f))
            val maxTx = max(0f, (drawableWidth * baseScale * target - width) * 0.5f)
            val maxTy = max(0f, (drawableHeight * baseScale * target - height) * 0.5f)
            endTx = tx.coerceIn(-maxTx, maxTx)
            endTy = ty.coerceIn(-maxTy, maxTy)
        }

        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                currentScale = startScale + (target - startScale) * f
                translateX = startTx + (endTx - startTx) * f
                translateY = startTy + (endTy - startTy) * f
                updateMatrix()
            }
            start()
        }
    }

    fun resetZoom() {
        zoomAnimator?.cancel()
        dismissAnimator?.cancel()
        currentScale = 1f
        translateX = 0f
        translateY = 0f
        edgeOverscrollX = 0f
        isVerticalDismissing = false
        translationX = 0f
        translationY = 0f
        scaleX = 1f
        scaleY = 1f
        alpha = 1f
        fitToView()
    }

    private fun springBackDismiss() {
        dismissAnimator?.cancel()
        val startX = translationX
        val startY = translationY
        val startScale = scaleX
        dismissAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 230L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                translationX = startX * (1f - f)
                translationY = startY * (1f - f)
                val s = startScale + (1f - startScale) * f
                scaleX = s
                scaleY = s
            }
            start()
        }
        onVerticalDismissCancel?.invoke()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (velocityTracker == null) {
            velocityTracker = VelocityTracker.obtain()
        }
        val screenEv = MotionEvent.obtain(event)
        screenEv.offsetLocation(event.rawX - event.x, event.rawY - event.y)
        velocityTracker?.addMovement(screenEv)
        screenEv.recycle()

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastTouchX = event.rawX
                lastTouchY = event.rawY
                isPanning = false
                isVerticalDismissing = false
                edgeOverscrollX = 0f
                if (currentScale > 1.02f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector.isInProgress || event.pointerCount > 1) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    isVerticalDismissing = false
                    lastTouchX = event.rawX
                    lastTouchY = event.rawY
                    return true
                }
                val dx = event.rawX - lastTouchX
                val dy = event.rawY - lastTouchY
                val totalDx = event.rawX - downRawX
                val totalDy = event.rawY - downRawY
                lastTouchX = event.rawX
                lastTouchY = event.rawY

                if (currentScale > 1.02f) {
                    isPanning = true
                    val vw = width.toFloat()
                    val baseScale = min(
                        vw / drawableWidth.coerceAtLeast(1f),
                        height.toFloat() / drawableHeight.coerceAtLeast(1f)
                    )
                    val maxTx = max(0f, (drawableWidth * baseScale * currentScale - vw) * 0.5f)
                    val nextTx = translateX + dx
                    val clampedTx = nextTx.coerceIn(-maxTx, maxTx)
                    val overflow = nextTx - clampedTx
                    translateX = clampedTx
                    translateY += dy
                    clampTranslations()
                    updateMatrix()

                    if (abs(overflow) > 0.5f) {
                        edgeOverscrollX += overflow
                    } else {
                        edgeOverscrollX = 0f
                    }
                    if (abs(edgeOverscrollX) > edgeReleaseThresholdPx) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                    } else {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                } else {
                    if (!isVerticalDismissing && abs(totalDy) > abs(totalDx) * 1.3f && abs(totalDy) > touchSlopPx) {
                        isVerticalDismissing = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (isVerticalDismissing) {
                        translationX = totalDx * 0.2f
                        translationY = totalDy * 0.9f
                        val absDy = abs(totalDy)
                        val s = max(0.78f, 1f - absDy / 1100f)
                        scaleX = s
                        scaleY = s
                        val progress = (absDy / 340f).coerceIn(0f, 1f)
                        onVerticalDismissDrag?.invoke(totalDy, progress)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val vy = velocityTracker?.let {
                    it.computeCurrentVelocity(1000)
                    it.yVelocity
                } ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null

                if (isVerticalDismissing) {
                    val finalDy = translationY
                    isVerticalDismissing = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (event.actionMasked == MotionEvent.ACTION_UP &&
                        (abs(finalDy) >= dismissCommitDistPx || abs(vy) >= 900f)
                    ) {
                        onVerticalDismissCommit?.invoke(finalDy)
                    } else {
                        springBackDismiss()
                    }
                } else {
                    isPanning = false
                    edgeOverscrollX = 0f
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
        }
        return true
    }

    override fun onDetachedFromWindow() {
        zoomAnimator?.cancel()
        dismissAnimator?.cancel()
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }
}
