package com.rajat.pdfviewer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.core.graphics.withTranslation
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.ceil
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
    private var lastLayoutScaleFactor = 1f
    private var isZoomEnabled = true
    private var minZoom = MIN_ZOOM
    private var maxZoom = MAX_ZOOM
    private var zoomDuration = ZOOM_DURATION
    private var isZoomingInProgress = false
    private var wasPinchingInGesture = false
    private var ignoreScaleAfterPointerUp = false
    private var isAdjustingZoomOutBounds = false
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
        clipToPadding = false
        clipChildren = false
        layoutManager = DriveLinearLayoutManager(context)
    }

    private inner class DriveLinearLayoutManager(context: Context) : LinearLayoutManager(context) {
        override fun calculateExtraLayoutSpace(state: State, extraLayoutSpace: IntArray) {
            super.calculateExtraLayoutSpace(state, extraLayoutSpace)
            if (scaleFactor < 0.999f && height > 0) {
                val neededBottom = ceil(height * (1f / scaleFactor - 1f)).toInt() + dpToPx(64f).toInt()
                extraLayoutSpace[1] += neededBottom
            }
        }
    }

    fun setZoomEnabled(enabled: Boolean) {
        isZoomEnabled = enabled
    }

    fun isZoomedIn(): Boolean = scaleFactor > 1.001f

    fun isZoomedOut(): Boolean = scaleFactor < 0.999f

    private fun isScaled(): Boolean = abs(scaleFactor - 1f) > 0.001f

    fun getZoomScale(): Float = scaleFactor

    fun getMinZoomScale(): Float = minZoom

    fun setMinZoomScale(minZoomScale: Float) {
        minZoom = minZoomScale.coerceIn(HARD_MIN_ZOOM, 1f)
        if (scaleFactor < minZoom) {
            scaleFactor = minZoom
            clampPosition()
            enforceZoomOutBounds()
            syncZoomOutLayoutIfNeeded(true)
            invalidate()
            zoomChangeListener?.invoke(isZoomedIn(), scaleFactor)
        }
    }

    fun getMaxZoomScale(): Float = maxZoom

    fun setMaxZoomScale(maxZoomScale: Float) {
        maxZoom = maxZoomScale.coerceIn(1f, HARD_MAX_ZOOM)
        if (scaleFactor > maxZoom) {
            scaleFactor = maxZoom
            clampPosition()
            syncZoomOutLayoutIfNeeded(true)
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

    fun ensureZoomOutBounds() {
        enforceZoomOutBounds()
    }

    fun getCurrentVisiblePageIndex(): Int {
        val lm = layoutManager as? LinearLayoutManager ?: return -1
        val count = adapter?.itemCount ?: 0
        if (count <= 0) return -1
        if (count == 1) return 0

        val canScrollUp = super.canScrollVertically(-1)
        val canScrollDown = canScrollContentDown()

        if (!canScrollUp && posY >= -2f) {
            return 0
        }
        if (!canScrollDown && canScrollUp) {
            return (count - 1).coerceAtLeast(0)
        }

        val firstPos = lm.findFirstVisibleItemPosition()
        val lastPos = lm.findLastVisibleItemPosition()
        if (firstPos == NO_POSITION || lastPos == NO_POSITION) return -1

        val viewportCenterY = (height / 2f - posY) / scaleFactor
        var bestPos = firstPos
        var bestDist = Float.MAX_VALUE

        for (pos in firstPos..lastPos) {
            val child = lm.findViewByPosition(pos) ?: continue
            val top = lm.getDecoratedTop(child).toFloat()
            val bottom = lm.getDecoratedBottom(child).toFloat()
            if (viewportCenterY in top..bottom) {
                return pos.coerceIn(0, count - 1)
            }
            val childCenter = (top + bottom) / 2f
            val dist = abs(viewportCenterY - childCenter)
            if (dist < bestDist) {
                bestDist = dist
                bestPos = pos
            }
        }
        return bestPos.coerceIn(0, count - 1)
    }

    private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density

    private fun syncZoomOutLayoutIfNeeded(force: Boolean = false) {
        val currentNeedsExtra = scaleFactor < 0.999f
        val previousNeededExtra = lastLayoutScaleFactor < 0.999f
        if (!currentNeedsExtra && !previousNeededExtra) return

        val diff = abs(scaleFactor - lastLayoutScaleFactor)
        if (force || currentNeedsExtra != previousNeededExtra || diff >= 0.05f) {
            lastLayoutScaleFactor = scaleFactor
            if (!isInLayout) {
                requestLayout()
            } else {
                post { requestLayout() }
            }
        }
    }

    private fun isEntireContentFittingVertically(): Boolean {
        if (scaleFactor >= 0.999f || height <= 0) return false
        val count = adapter?.itemCount ?: return false
        if (count <= 0) return false
        val lm = layoutManager as? LinearLayoutManager ?: return false
        val firstView = lm.findViewByPosition(0) ?: return false
        val lastView = lm.findViewByPosition(count - 1) ?: return false
        val rawHeight = (lm.getDecoratedBottom(lastView) + paddingBottom) - lm.getDecoratedTop(firstView)
        return rawHeight * scaleFactor <= height
    }

    private fun getMaxDownScrollUnscaled(): Int? {
        if (scaleFactor >= 0.999f || height <= 0) return null
        val count = adapter?.itemCount ?: return null
        if (count <= 0) return null
        val lm = layoutManager as? LinearLayoutManager ?: return null
        val lastView = lm.findViewByPosition(count - 1) ?: return null
        val lastBottom = (lm.getDecoratedBottom(lastView) + paddingBottom).toFloat()
        val visibleBottomUnscaled = (height - posY) / scaleFactor
        return (lastBottom - visibleBottomUnscaled).toInt().coerceAtLeast(0)
    }

    private fun canScrollContentDown(): Boolean {
        if (!super.canScrollVertically(1)) return false
        if (scaleFactor < 0.999f) {
            val maxDown = getMaxDownScrollUnscaled()
            if (maxDown != null) return maxDown > 1
        }
        return true
    }

    private fun enforceZoomOutBounds() {
        if (isAdjustingZoomOutBounds || isInLayout || height <= 0) return
        if (scaleFactor >= 0.999f) return
        val count = adapter?.itemCount ?: 0
        if (count <= 0) return
        val lm = layoutManager as? LinearLayoutManager ?: return

        val firstView = lm.findViewByPosition(0)
        val lastView = lm.findViewByPosition(count - 1)

        if (firstView != null && lastView != null) {
            val contentTop = lm.getDecoratedTop(firstView).toFloat()
            val contentBottom = (lm.getDecoratedBottom(lastView) + paddingBottom).toFloat()
            val rawContentHeight = contentBottom - contentTop
            if (rawContentHeight * scaleFactor <= height) {
                val targetPosY = (height - rawContentHeight * scaleFactor) / 2f - contentTop * scaleFactor
                if (abs(posY - targetPosY) > 0.5f) {
                    posY = targetPosY
                    invalidate()
                }
                return
            }
        }

        if (posY != 0f) {
            posY = 0f
            invalidate()
        }

        if (lastView != null) {
            val lastBottom = (lm.getDecoratedBottom(lastView) + paddingBottom).toFloat()
            val visibleBottomUnscaled = height / scaleFactor
            val shortfall = visibleBottomUnscaled - lastBottom
            if (shortfall > 1f && super.canScrollVertically(-1)) {
                isAdjustingZoomOutBounds = true
                try {
                    scrollBy(0, -ceil(shortfall).toInt())
                } finally {
                    isAdjustingZoomOutBounds = false
                }
            }
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (scaleFactor < 0.999f) {
            post { enforceZoomOutBounds() }
        }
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

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL &&
            event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)
        ) {
            val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            val isCtrl = (event.metaState and KeyEvent.META_CTRL_ON) != 0
            val isShift = (event.metaState and KeyEvent.META_SHIFT_ON) != 0

            if (isZoomEnabled && isCtrl && vScroll != 0f) {
                stopFling()
                zoomAnimator?.cancel()
                val factor = if (vScroll > 0f) 1.15f else (1f / 1.15f)
                val target = (scaleFactor * factor).coerceIn(minZoom, maxZoom)
                applyScaleImmediate(target, event.x, event.y)
                return true
            }

            val stepPx = dpToPx(64f)
            val visualDx = when {
                hScroll != 0f -> hScroll * stepPx
                isShift && vScroll != 0f -> -vScroll * stepPx
                else -> 0f
            }
            val visualDy = if (!isShift && vScroll != 0f) -vScroll * stepPx else 0f

            if (visualDx != 0f || visualDy != 0f) {
                stopFling()
                scrollContentBy(visualDx, visualDy)
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    fun scrollContentBy(visualScrollX: Float, visualScrollY: Float) {
        if (visualScrollX == 0f && visualScrollY == 0f) return
        stopFling()
        posX -= visualScrollX
        if (isSinglePage()) {
            posY -= visualScrollY
        } else if (isScaled()) {
            applyMultiPageVisualOffsetDelta(visualScrollY)
        } else if (visualScrollY != 0f) {
            scrollBy(0, visualScrollY.roundToInt())
        }
        clampPosition()
        invalidate()
        awakenScrollBars()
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
                if (!scaleDetector.isInProgress && isScaled()) {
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

        val superHandled = if (!isScaled()) super.onTouchEvent(ev) else false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isVerticallyScrollable() || isScaled()) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                multiPageScrollResidualY = 0f
                lastTouchX = ev.x
                lastTouchY = ev.y
                activePointerId = ev.getPointerId(0)
            }

            MotionEvent.ACTION_MOVE -> {
                if (isVerticallyScrollable() || isScaled()) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (isScaled()) {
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
                if (isScaled() && !wasPinchingInGesture) {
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

        return superHandled || isScaled()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        return if (isZoomingInProgress || isScaled()) true else super.onInterceptTouchEvent(ev)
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
        if (isScaled()) {
            if (!isSinglePage()) {
                if (isEntireContentFittingVertically()) return false
                val hasBottomOverflowRoom = scaleFactor > 1f &&
                    posY > -(height * (scaleFactor - 1f)).coerceAtLeast(0f)
                return when {
                    direction > 0 -> canScrollContentDown() || hasBottomOverflowRoom
                    direction < 0 -> super.canScrollVertically(direction) || posY < 0f
                    else -> canScrollContentDown() || super.canScrollVertically(-1) || posY != 0f
                }
            }
            return super.canScrollVertically(direction)
        }
        return !isSinglePage() && super.canScrollVertically(direction)
    }

    override fun computeVerticalScrollOffset(): Int {
        return (super.computeVerticalScrollOffset() * scaleFactor - posY).roundToInt().coerceAtLeast(0)
    }

    override fun computeVerticalScrollRange(): Int {
        return (super.computeVerticalScrollRange() * scaleFactor).roundToInt()
    }

    private fun applyScaleImmediate(targetScale: Float, focusX: Float, focusY: Float) {
        val oldScale = scaleFactor
        val newScale = targetScale.coerceIn(minZoom, maxZoom)
        if (newScale == oldScale) return

        val localX = (focusX - posX) / oldScale
        val localY = (focusY - posY) / oldScale

        scaleFactor = newScale
        posX = focusX - localX * newScale

        if (isSinglePage()) {
            posY = focusY - localY * newScale
        } else if (newScale < 0.999f) {
            val desiredVisualOffset = posY + localY * newScale - focusY
            posY = 0f
            applyMultiPageVisualOffsetDelta(desiredVisualOffset)
        } else {
            val visualDelta = posY + localY * newScale - focusY
            applyMultiPageVisualOffsetDelta(visualDelta)
        }

        clampPosition()
        enforceZoomOutBounds()
        syncZoomOutLayoutIfNeeded()
        invalidate()
        awakenScrollBars()
        zoomChangeListener?.invoke(isZoomedIn(), scaleFactor)
        zoomEndListener?.invoke(scaleFactor)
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
            val newScale = (oldScale * rawFactor).coerceIn(minZoom, maxZoom)

            val localX = (prevFocusX - posX) / oldScale
            val localY = (prevFocusY - posY) / oldScale

            scaleFactor = newScale
            posX = focusX - localX * newScale

            if (isSinglePage()) {
                posY = focusY - localY * newScale
            } else if (newScale < 0.999f) {
                val desiredVisualOffset = posY + localY * newScale - focusY
                posY = 0f
                applyMultiPageVisualOffsetDelta(desiredVisualOffset)
            } else {
                val visualDelta = posY + localY * newScale - focusY
                applyMultiPageVisualOffsetDelta(visualDelta)
            }

            clampPosition()
            enforceZoomOutBounds()
            syncZoomOutLayoutIfNeeded()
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
            enforceZoomOutBounds()
            syncZoomOutLayoutIfNeeded(true)
            zoomEndListener?.invoke(scaleFactor)
        }
    }

    override fun fling(velocityX: Int, velocityY: Int): Boolean {
        return if (isScaled()) {
            false
        } else {
            super.fling(velocityX, velocityY)
        }
    }

    private fun clampPosition() {
        val contentWidth = width * scaleFactor
        posX = if (contentWidth <= width) {
            (width - contentWidth) / 2f
        } else {
            posX.coerceIn(width - contentWidth, 0f)
        }

        if (!isSinglePage()) {
            if (scaleFactor < 0.999f) {
                val lm = layoutManager as? LinearLayoutManager
                val count = adapter?.itemCount ?: 0
                if (lm != null && count > 0) {
                    val firstView = lm.findViewByPosition(0)
                    val lastView = lm.findViewByPosition(count - 1)
                    if (firstView != null && lastView != null) {
                        val contentTop = lm.getDecoratedTop(firstView).toFloat()
                        val contentBottom = (lm.getDecoratedBottom(lastView) + paddingBottom).toFloat()
                        val rawHeight = contentBottom - contentTop
                        if (rawHeight * scaleFactor <= height) {
                            posY = (height - rawHeight * scaleFactor) / 2f - contentTop * scaleFactor
                            return
                        }
                    }
                }
                posY = 0f
                return
            }
            val maxBottomOverflow = (height * (scaleFactor - 1f)).coerceAtLeast(0f)
            posY = posY.coerceIn(-maxBottomOverflow, 0f)
            return
        }
        val contentHeight = getSinglePageContentHeight()
        posY = if (contentHeight <= height && scaleFactor < 1f) {
            (height - contentHeight) / 2f
        } else {
            val maxPosY = (contentHeight - height).coerceAtLeast(0f)
            posY.coerceIn(-maxPosY, maxPosY)
        }
    }

    private fun getSinglePageContentHeight(): Float {
        val childHeight = getChildAt(0)?.height ?: height
        return childHeight * scaleFactor
    }

    private fun isVerticallyScrollable(): Boolean {
        if (isSinglePage()) return false
        return canScrollContentDown() || super.canScrollVertically(-1)
    }

    private fun applyMultiPageVisualOffsetDelta(delta: Float) {
        if (isSinglePage() || delta == 0f || isEntireContentFittingVertically()) return

        var remainingDelta = delta

        if (posY < 0f && remainingDelta < 0f) {
            val overflowToConsume = minOf(-posY, -remainingDelta)
            posY += overflowToConsume
            remainingDelta += overflowToConsume
        }

        val desiredVisualDelta = remainingDelta + multiPageScrollResidualY
        var unscaledScroll = (desiredVisualDelta / scaleFactor).toInt()
        if (unscaledScroll > 0 && scaleFactor < 0.999f) {
            val maxDown = getMaxDownScrollUnscaled()
            if (maxDown != null) {
                unscaledScroll = minOf(unscaledScroll, maxDown)
            }
        }

        if (unscaledScroll != 0) {
            lastScrolledDy = 0
            scrollBy(0, unscaledScroll)
            val consumedVisualScroll = lastScrolledDy * scaleFactor
            multiPageScrollResidualY = desiredVisualDelta - consumedVisualScroll
        } else {
            multiPageScrollResidualY = desiredVisualDelta
        }

        if (multiPageScrollResidualY > 0f && !canScrollContentDown()) {
            if (scaleFactor > 1f) {
                posY -= multiPageScrollResidualY
            }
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
                scaleFactor < 0.98f -> 1f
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
        val targetScale = (scaleFactor * 1.25f).coerceAtMost(maxZoom)
        zoomTo(targetScale, width / 2f, height / 2f, zoomDuration)
    }

    fun zoomOut() {
        if (!isZoomEnabled) return
        val targetScale = (scaleFactor / 1.25f).coerceAtLeast(minZoom)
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
                } else if (newScale < 0.999f) {
                    val desiredVisualOffset = posY + localY * newScale - focusY
                    posY = 0f
                    applyMultiPageVisualOffsetDelta(desiredVisualOffset)
                } else {
                    val visualDelta = posY + localY * newScale - focusY
                    applyMultiPageVisualOffsetDelta(visualDelta)
                }

                clampPosition()
                enforceZoomOutBounds()
                syncZoomOutLayoutIfNeeded()
                invalidate()
                awakenScrollBars()

                zoomChangeListener?.invoke(isZoomedIn(), scaleFactor)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    enforceZoomOutBounds()
                    syncZoomOutLayoutIfNeeded(true)
                    zoomEndListener?.invoke(scaleFactor)
                }
            })
            start()
        }
    }

    companion object {
        private const val INVALID_POINTER_ID = -1
        private const val MIN_ZOOM = 0.5f
        private const val HARD_MIN_ZOOM = 0.4f
        private const val MAX_ZOOM = 3.5f
        private const val HARD_MAX_ZOOM = 5.0f
        private const val ZOOM_DURATION = 240L
    }
}
