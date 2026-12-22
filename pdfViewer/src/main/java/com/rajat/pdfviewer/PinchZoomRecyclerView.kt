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
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.core.graphics.withTranslation
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

class PinchZoomRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    private var activePointerId = INVALID_POINTER_ID
    private val scaleDetector = ScaleGestureDetector(context, ScaleListener())
    private val gestureDetector = GestureDetector(context, GestureListener())

    private var scaleFactor = 1f
    private var isZoomEnabled = true
    private var maxZoom = MAX_ZOOM
    private var zoomDuration = ZOOM_DURATION
    private var isZoomingInProgress = false
    private var zoomAnimator: ValueAnimator? = null

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var posX = 0f
    private var posY = 0f
    private var ignoreScaleAfterPointerUp = false
    private var pinchStartScale = 1f
    private var pinchStartSpan = 1f
    private var pinchStartFocusX = 0f
    private var pinchStartFocusY = 0f
    private var pinchContentFocusX = 0f
    private var pinchContentFocusY = 0f
    private var multiPageScrollResidualY = 0f
    private var blockPanUntilNextDown = false

    private var zoomChangeListener: ((Boolean, Float) -> Unit)? = null
    private var zoomEndListener: ((Float) -> Unit)? = null

    init {
        setWillNotDraw(false)
        layoutManager = ZoomableLinearLayoutManager(context) { getZoomScale() }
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

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!isZoomEnabled) return super.onTouchEvent(ev)

        if (ev.actionMasked == MotionEvent.ACTION_POINTER_UP) {
            ignoreScaleAfterPointerUp = true
        }

        gestureDetector.onTouchEvent(ev)
        scaleDetector.onTouchEvent(ev)

        if (isZoomingInProgress) {
            return true
        }

        val superHandled = if (scaleFactor <= 1f) super.onTouchEvent(ev) else false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isVerticallyScrollable() || scaleFactor > 1f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                multiPageScrollResidualY = 0f
                blockPanUntilNextDown = false
                lastTouchX = ev.x
                lastTouchY = ev.y
                activePointerId = ev.getPointerId(0)
            }

            MotionEvent.ACTION_MOVE -> {
                if (isVerticallyScrollable() || scaleFactor > 1f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (!scaleDetector.isInProgress && scaleFactor > 1f) {
                    val pointerIndex = ev.findPointerIndex(activePointerId)
                    if (pointerIndex != -1) {
                        val x = ev.getX(pointerIndex)
                        val y = ev.getY(pointerIndex)
                        if (blockPanUntilNextDown) {
                            lastTouchX = x
                            lastTouchY = y
                            return superHandled || scaleFactor > 1f
                        }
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
                    lastTouchX = ev.getX(newPointerIndex)
                    lastTouchY = ev.getY(newPointerIndex)
                    activePointerId = ev.getPointerId(newPointerIndex)
                }
                blockPanUntilNextDown = true
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                activePointerId = INVALID_POINTER_ID
                ignoreScaleAfterPointerUp = false
                multiPageScrollResidualY = 0f
                blockPanUntilNextDown = false
            }
        }

        return superHandled || scaleFactor > 1f
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        return if (isZoomingInProgress) true else super.onInterceptTouchEvent(ev)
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
        return (getBaseScrollOffset() * scaleFactor - posY).roundToInt()
    }

    override fun computeVerticalScrollRange(): Int {
        return (super.computeVerticalScrollRange() * scaleFactor).roundToInt()
    }

    private inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            zoomAnimator?.cancel()
            isZoomingInProgress = true
            ignoreScaleAfterPointerUp = false
            pinchStartScale = scaleFactor
            pinchStartSpan = detector.currentSpan.takeIf { it > 0f } ?: 1f
            pinchStartFocusX = detector.focusX
            pinchStartFocusY = detector.focusY
            multiPageScrollResidualY = 0f
            pinchContentFocusX = (pinchStartFocusX - posX) / scaleFactor
            pinchContentFocusY = if (isSinglePage()) {
                (pinchStartFocusY - posY) / scaleFactor
            } else {
                (getCurrentMultiPageVisualOffset() + pinchStartFocusY) / scaleFactor
            }
            suppressLayout(true)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (ignoreScaleAfterPointerUp) return true
            val spanRatio = detector.currentSpan / pinchStartSpan
            if (spanRatio in 0.98f..1.02f) return true

            val newScale = (pinchStartScale * spanRatio).coerceIn(1f, maxZoom)
            if (newScale != scaleFactor) {
                scaleFactor = newScale

                posX = pinchStartFocusX - pinchContentFocusX * scaleFactor
                if (isSinglePage()) {
                    posY = pinchStartFocusY - pinchContentFocusY * scaleFactor
                } else {
                    val desiredVisualOffset = pinchContentFocusY * scaleFactor - pinchStartFocusY
                    val visualDelta = desiredVisualOffset - getCurrentMultiPageVisualOffset()
                    applyMultiPageVisualOffsetDelta(visualDelta)
                }

                clampPosition()
                invalidate()
                awakenScrollBars()

                zoomChangeListener?.invoke(isZoomedIn(), scaleFactor)
            }

            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            isZoomingInProgress = false
            ignoreScaleAfterPointerUp = false
            suppressLayout(false)
            zoomEndListener?.invoke(scaleFactor)
        }
    }

    override fun fling(velocityX: Int, velocityY: Int): Boolean {
        return if (scaleFactor > 1f) {
            super.fling(0, (velocityY / scaleFactor).roundToInt())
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
        posY = posY.coerceIn(-maxPosY, maxPosY)
    }

    private fun getSinglePageContentHeight(): Float {
        val childHeight = getChildAt(0)?.height ?: height
        return childHeight * scaleFactor
    }

    private fun isVerticallyScrollable(): Boolean {
        if (isSinglePage()) return false
        return super.canScrollVertically(1) || super.canScrollVertically(-1)
    }

    private fun getCurrentMultiPageVisualOffset(): Float {
        return getBaseScrollOffset() * scaleFactor - posY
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
            val beforeOffset = getBaseScrollOffset()
            scrollBy(0, unscaledScroll)
            val consumedVisualScroll = (getBaseScrollOffset() - beforeOffset) * scaleFactor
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

    private fun getBaseScrollOffset(): Float {
        return super.computeVerticalScrollOffset().toFloat()
    }

    private fun isSinglePage(): Boolean {
        return (adapter?.itemCount ?: 0) <= 1
    }

    private inner class GestureListener : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!isZoomEnabled) return false

            val targetScale = when {
                scaleFactor < 1.5f -> 1.5f
                scaleFactor < maxZoom -> maxZoom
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
        val startScale = scaleFactor
        val focusXInContent = (focusX - posX) / scaleFactor
        val focusYInContent = if (isSinglePage()) {
            (focusY - posY) / scaleFactor
        } else {
            (getCurrentMultiPageVisualOffset() + focusY) / scaleFactor
        }
        multiPageScrollResidualY = 0f

        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { animator ->
                val fraction = animator.animatedValue as Float
                val newScale = startScale + (targetScale - startScale) * fraction
                scaleFactor = newScale

                posX = focusX - focusXInContent * scaleFactor
                if (isSinglePage()) {
                    posY = focusY - focusYInContent * scaleFactor
                } else {
                    val desiredVisualOffset = focusYInContent * scaleFactor - focusY
                    val visualDelta = desiredVisualOffset - getCurrentMultiPageVisualOffset()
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
        private const val MAX_ZOOM = 3.0f
        private const val HARD_MAX_ZOOM = 5.0f
        private const val ZOOM_DURATION = 260L
    }
}
