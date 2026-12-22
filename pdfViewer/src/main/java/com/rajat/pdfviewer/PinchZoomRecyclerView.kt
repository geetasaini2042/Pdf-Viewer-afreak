package com.rajat.pdfviewer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.core.graphics.withTranslation
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.roundToInt

class PinchZoomRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    private var activePointerId = INVALID_POINTER_ID
    private val scaleDetector = ScaleGestureDetector(context, ScaleListener())
    private val gestureDetector = GestureDetector(context, GestureListener())
    private val scroller = OverScroller(context)
    private val viewConfig = ViewConfiguration.get(context)
    private val minFlingVelocity = viewConfig.scaledMinimumFlingVelocity
    private val maxFlingVelocity = viewConfig.scaledMaximumFlingVelocity

    private var velocityTracker: VelocityTracker? = null
    private var lastFlingX = 0
    private var lastFlingY = 0
    private var lastScrolledDy = 0

    private var scaleFactor = 1f
    private var isZoomEnabled = true
    private var maxZoom = MAX_ZOOM
    private var zoomDuration = ZOOM_DURATION
    private var isZoomingInProgress = false
    private var wasPinchingInGesture = false
    private var ignoreScaleAfterPointerUp = false
    private var zoomAnimator: ValueAnimator? = null

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var posX = 0f
    private var posY = 0f
    private var prevFocusX = 0f
    private var prevFocusY = 0f
    private var multiPageScrollResidualY = 0f

    private var zoomChangeListener: ((Boolean, Float) -> Unit)? = null
    private var zoomEndListener: ((Float) -> Unit)? = null

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (scroller.computeScrollOffset()) {
                val currX = scroller.currX
                val currY = scroller.currY
                val dx = (currX - lastFlingX).toFloat()
                val dy = (currY - lastFlingY).toFloat()
                lastFlingX = currX
                lastFlingY = currY

                val oldPosX = posX
                val oldPosY = posY
                lastScrolledDy = 0

                posX += dx
                if (isSinglePage()) {
                    posY += dy
                } else {
                    applyMultiPageVisualOffsetDelta(-dy)
                }
                clampPosition()
                invalidate()
                awakenScrollBars()

                val attemptedMove = abs(dx) >= 1f || abs(dy) >= 1f
                val moved = posX != oldPosX || posY != oldPosY || lastScrolledDy != 0

                if (!scroller.isFinished && (!attemptedMove || moved)) {
                    postOnAnimation(this)
                } else {
                    scroller.abortAnimation()
                }
            }
        }
    }

    init {
        setWillNotDraw(false)
        layoutManager = ZoomableLinearLayoutManager(context) { 1f }
    }

    fun setZoomEnabled(enabled: Boolean) {
        isZoomEnabled = enabled
    }

    fun isZoomedIn(): Boolean = scaleFactor > 1f

    fun getZoomScale(): Float = scaleFactor

    fun getMaxZoomScale(): Float = maxZoom

    fun setMaxZoomScale(maxZoomScale: Float) {
        maxZoom = maxZoomScale.coerceIn(1f, HARD_MAX_ZOOM)
        if (scaleFactor > maxZoom) {
            scaleFactor = maxZoom
            clampPosition()
            invalidate()
            zoomChangeListener?.invoke(isZoomedIn(), scaleFactor)
        }
    }

    fun setOnZoomChangeListener(listener: (isZoomedIn: Boolean, scale: Float) -> Unit) {
        zoomChangeListener = listener
    }

    fun setOnZoomEndListener(listener: (scale: Float) -> Unit) {
        zoomEndListener = listener
    }

    fun setOnZoomSettledListener(listener: (scale: Float) -> Unit) {
        zoomEndListener = listener
    }

    override fun onScrolled(dx: Int, dy: Int) {
        super.onScrolled(dx, dy)
        lastScrolledDy += dy
    }

    override fun onDetachedFromWindow() {
        stopFling()
        zoomAnimator?.cancel()
        recycleVelocityTracker()
        super.onDetachedFromWindow()
    }

    private fun stopFling() {
        removeCallbacks(flingRunnable)
        if (!scroller.isFinished) {
            scroller.abortAnimation()
        }
    }

    private fun startFling(velocityX: Int, velocityY: Int) {
        stopFling()
        lastFlingX = 0
        lastFlingY = 0
        scroller.fling(
            0, 0,
            velocityX, velocityY,
            Int.MIN_VALUE, Int.MAX_VALUE,
            Int.MIN_VALUE, Int.MAX_VALUE
        )
        postOnAnimation(flingRunnable)
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!isZoomEnabled) return super.onTouchEvent(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopFling()
                wasPinchingInGesture = false
                ignoreScaleAfterPointerUp = false
                if (velocityTracker == null) {
                    velocityTracker = VelocityTracker.obtain()
                } else {
                    velocityTracker?.clear()
                }
                velocityTracker?.addMovement(ev)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                stopFling()
                ignoreScaleAfterPointerUp = false
                velocityTracker?.clear()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                ignoreScaleAfterPointerUp = true
                velocityTracker?.clear()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress && scaleFactor > 1f) {
                    velocityTracker?.addMovement(ev)
                }
            }
        }

        gestureDetector.onTouchEvent(ev)
        scaleDetector.onTouchEvent(ev)

        if (isZoomingInProgress || scaleDetector.isInProgress) {
            if (ev.actionMasked == MotionEvent.ACTION_POINTER_UP && ev.pointerCount <= 2) {
                val pointerIndex = ev.actionIndex
                val newPointerIndex = if (pointerIndex == 0) 1 else 0
                if (newPointerIndex < ev.pointerCount) {
                    lastTouchX = ev.getX(newPointerIndex)
                    lastTouchY = ev.getY(newPointerIndex)
                    activePointerId = ev.getPointerId(newPointerIndex)
                }
                isZoomingInProgress = false
            }
            return true
        }

        val superHandled = if (scaleFactor <= 1f) super.onTouchEvent(ev) else false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isVerticallyScrollable() || scaleFactor > 1f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                multiPageScrollResidualY = 0f
                lastTouchX = ev.x
                lastTouchY = ev.y
                activePointerId = ev.getPointerId(0)
            }

            MotionEvent.ACTION_MOVE -> {
                if (isVerticallyScrollable() || scaleFactor > 1f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (scaleFactor > 1f) {
                    val pointerIndex = ev.findPointerIndex(activePointerId)
                    if (pointerIndex != -1) {
                        val x = ev.getX(pointerIndex)
                        val y = ev.getY(pointerIndex)
                        val dx = x - lastTouchX
                        val dy = y - lastTouchY
                        posX += dx
                        if (isSinglePage()) {
                            posY += dy
                        } else {
                            applyMultiPageVisualOffsetDelta(-dy)
                        }
                        clampPosition()
                        invalidate()
                        awakenScrollBars()

                        lastTouchX = x
                        lastTouchY = y
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIndex = ev.actionIndex
                val pointerId = ev.getPointerId(pointerIndex)
                if (pointerId == activePointerId) {
                    val newPointerIndex = if (pointerIndex == 0) 1 else 0
                    if (newPointerIndex < ev.pointerCount) {
                        lastTouchX = ev.getX(newPointerIndex)
                        lastTouchY = ev.getY(newPointerIndex)
                        activePointerId = ev.getPointerId(newPointerIndex)
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (scaleFactor > 1f && !wasPinchingInGesture) {
                    velocityTracker?.let { vt ->
                        vt.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                        val vx = vt.xVelocity.roundToInt()
                        val vy = vt.yVelocity.roundToInt()
                        if (abs(vx) > minFlingVelocity || abs(vy) > minFlingVelocity) {
                            startFling(vx, vy)
                        }
                    }
                }
                recycleVelocityTracker()
                activePointerId = INVALID_POINTER_ID
                ignoreScaleAfterPointerUp = false
                wasPinchingInGesture = false
                multiPageScrollResidualY = 0f
            }

            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                recycleVelocityTracker()
                activePointerId = INVALID_POINTER_ID
                ignoreScaleAfterPointerUp = false
                wasPinchingInGesture = false
                multiPageScrollResidualY = 0f
            }
        }

        return superHandled || scaleFactor > 1f
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        return if (isZoomingInProgress || scaleFactor > 1f) true else super.onInterceptTouchEvent(ev)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.withTranslation(posX, posY) {
            scale(scaleFactor, scaleFactor)
            super.onDraw(this)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        canvas.withTranslation(posX, posY) {
            scale(scaleFactor, scaleFactor)
            super.dispatchDraw(this)
        }
    }

    override fun canScrollVertically(direction: Int): Boolean {
        if (scaleFactor > 1f) {
            if (!isSinglePage()) {
                val hasBottomOverflowRoom = posY > -(height * (scaleFactor - 1f)).coerceAtLeast(0f)
                return when {
                    direction > 0 -> super.canScrollVertically(direction) || hasBottomOverflowRoom
                    direction < 0 -> super.canScrollVertically(direction) || posY < 0f
                    else -> super.canScrollVertically(1) || super.canScrollVertically(-1) || posY != 0f
                }
            }
            return super.canScrollVertically(direction)
        }
        return !isSinglePage() && super.canScrollVertically(direction)
    }

    override fun computeVerticalScrollOffset(): Int {
        return (super.computeVerticalScrollOffset() * scaleFactor - posY).roundToInt()
    }

    override fun computeVerticalScrollRange(): Int {
        return (super.computeVerticalScrollRange() * scaleFactor).roundToInt()
    }

    private inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            zoomAnimator?.cancel()
            stopFling()
            isZoomingInProgress = true
            wasPinchingInGesture = true
            ignoreScaleAfterPointerUp = false
            prevFocusX = detector.focusX
            prevFocusY = detector.focusY
            multiPageScrollResidualY = 0f
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (ignoreScaleAfterPointerUp) return true
            val rawFactor = detector.scaleFactor
            if (!rawFactor.isFinite() || rawFactor <= 0f) return true

            val focusX = detector.focusX
            val focusY = detector.focusY
            val oldScale = scaleFactor
            val newScale = (oldScale * rawFactor).coerceIn(1f, maxZoom)

            val localX = (prevFocusX - posX) / oldScale
            val localY = (prevFocusY - posY) / oldScale

            scaleFactor = newScale
            posX = focusX - localX * newScale

            if (isSinglePage()) {
                posY = focusY - localY * newScale
            } else {
                val visualDelta = posY + localY * newScale - focusY
                applyMultiPageVisualOffsetDelta(visualDelta)
            }

            clampPosition()
            invalidate()
            awakenScrollBars()

            prevFocusX = focusX
            prevFocusY = focusY

            if (newScale != oldScale) {
                zoomChangeListener?.invoke(isZoomedIn(), scaleFactor)
            }
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            isZoomingInProgress = false
            ignoreScaleAfterPointerUp = false
            zoomEndListener?.invoke(scaleFactor)
        }
    }

    override fun fling(velocityX: Int, velocityY: Int): Boolean {
        return if (scaleFactor > 1f) {
            false
        } else {
            super.fling(velocityX, velocityY)
        }
    }

    private fun clampPosition() {
        val contentWidth = width * scaleFactor
        posX = posX.coerceIn(-(contentWidth - width).coerceAtLeast(0f), 0f)

        if (!isSinglePage()) {
            val maxBottomOverflow = (height * (scaleFactor - 1f)).coerceAtLeast(0f)
            posY = posY.coerceIn(-maxBottomOverflow, 0f)
            return
        }
        val contentHeight = getSinglePageContentHeight()
        val maxPosY = (contentHeight - height).coerceAtLeast(0f)
        posY = posY.coerceIn(-maxPosY, 0f)
    }

    private fun getSinglePageContentHeight(): Float {
        val childHeight = getChildAt(0)?.height ?: height
        return childHeight * scaleFactor
    }

    private fun isVerticallyScrollable(): Boolean {
        if (isSinglePage()) return false
        return super.canScrollVertically(1) || super.canScrollVertically(-1)
    }

    private fun applyMultiPageVisualOffsetDelta(delta: Float) {
        if (isSinglePage() || delta == 0f) return

        var remainingDelta = delta

        if (posY < 0f && remainingDelta < 0f) {
            val overflowToConsume = minOf(-posY, -remainingDelta)
            posY += overflowToConsume
            remainingDelta += overflowToConsume
        }

        val desiredVisualDelta = remainingDelta + multiPageScrollResidualY
        val unscaledScroll = (desiredVisualDelta / scaleFactor).toInt()
        if (unscaledScroll != 0) {
            lastScrolledDy = 0
            scrollBy(0, unscaledScroll)
            val consumedVisualScroll = lastScrolledDy * scaleFactor
            multiPageScrollResidualY = desiredVisualDelta - consumedVisualScroll
        } else {
            multiPageScrollResidualY = desiredVisualDelta
        }

        if (multiPageScrollResidualY > 0f && !super.canScrollVertically(1)) {
            posY -= multiPageScrollResidualY
            multiPageScrollResidualY = 0f
        } else if (multiPageScrollResidualY < 0f && !super.canScrollVertically(-1)) {
            multiPageScrollResidualY = 0f
        }
    }

    private fun isSinglePage(): Boolean {
        return (adapter?.itemCount ?: 0) <= 1
    }

    private inner class GestureListener : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!isZoomEnabled) return false

            val targetScale = when {
                scaleFactor < 1.8f -> 2.2f
                scaleFactor < maxZoom - 0.1f -> maxZoom
                else -> 1f
            }
            zoomTo(targetScale, e.x, e.y, zoomDuration)
            return true
        }
    }

    fun zoomIn() {
        if (!isZoomEnabled) return
        val targetScale = (scaleFactor + 0.5f).coerceAtMost(maxZoom)
        zoomTo(targetScale, width / 2f, height / 2f, zoomDuration)
    }

    fun zoomOut() {
        if (!isZoomEnabled) return
        val targetScale = (scaleFactor - 0.5f).coerceAtLeast(1f)
        zoomTo(targetScale, width / 2f, height / 2f, zoomDuration)
    }

    fun resetZoom() {
        if (!isZoomEnabled) return
        zoomTo(1f, width / 2f, height / 2f, zoomDuration)
    }

    private fun zoomTo(targetScale: Float, focusX: Float, focusY: Float, duration: Long) {
        zoomAnimator?.cancel()
        stopFling()
        val startScale = scaleFactor
        multiPageScrollResidualY = 0f

        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener { animator ->
                val fraction = animator.animatedValue as Float
                val oldScale = scaleFactor
                val newScale = startScale + (targetScale - startScale) * fraction

                val localX = (focusX - posX) / oldScale
                val localY = (focusY - posY) / oldScale

                scaleFactor = newScale
                posX = focusX - localX * newScale

                if (isSinglePage()) {
                    posY = focusY - localY * newScale
                } else {
                    val visualDelta = posY + localY * newScale - focusY
                    applyMultiPageVisualOffsetDelta(visualDelta)
                }

                clampPosition()
                invalidate()
                awakenScrollBars()

                zoomChangeListener?.invoke(isZoomedIn(), scaleFactor)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    zoomEndListener?.invoke(scaleFactor)
                }
            })
            start()
        }
    }

    companion object {
        private const val INVALID_POINTER_ID = -1
        private const val MAX_ZOOM = 3.5f
        private const val HARD_MAX_ZOOM = 5.0f
        private const val ZOOM_DURATION = 240L
    }
}
