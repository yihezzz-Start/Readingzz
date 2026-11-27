package com.localcomic.reader.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

/**
 * 包裹竖向阅读列表的容器：双指缩放整页宽度，同时保持竖向滚动可用。
 * 缩放范围为 1x ~ 3x，双指松开后若接近 1x 会自动复位。
 */
class ZoomableScrollContainer @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        private const val MIN_ZOOM = 1f
        private const val MAX_ZOOM = 3f
    }

    private var zoom = MIN_ZOOM
    private var offsetX = 0f
    private var intercepting = false

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f

    private val scaleDetector = ScaleGestureDetector(context, object :
        ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val next = (zoom * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
            if (next == zoom) return true
            val factor = next / zoom
            offsetX = detector.focusX - (detector.focusX - offsetX) * factor
            zoom = next
            applyTransform()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            if (zoom < MIN_ZOOM + 0.02f) {
                zoom = MIN_ZOOM
                offsetX = 0f
                applyTransform()
            }
        }
    })

    init {
        scaleDetector.isQuickScaleEnabled = false
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                intercepting = false
                downX = ev.x
                downY = ev.y
                lastX = ev.x
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (ev.pointerCount >= 2) intercepting = true
            }
            MotionEvent.ACTION_MOVE -> {
                // 放大后允许单指横向拖动查看画面两侧
                if (!intercepting && zoom > MIN_ZOOM && ev.pointerCount == 1) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                        intercepting = true
                        lastX = ev.x
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> intercepting = false
        }
        return intercepting
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (ev.pointerCount == 1) {
                    offsetX += ev.x - lastX
                    lastX = ev.x
                    applyTransform()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                lastX = ev.x
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> intercepting = false
        }
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransform()
    }

    fun onContentScrolled() {
        if (zoom > MIN_ZOOM) applyTransform()
    }

    private fun applyTransform() {
        val child = getChildAt(0) ?: return
        if (width == 0 || height == 0) return

        val maxOffset = width * (zoom - 1f)
        offsetX = offsetX.coerceIn(-maxOffset, 0f)

        child.pivotX = 0f
        child.pivotY = 0f
        child.scaleX = zoom
        child.scaleY = zoom
        child.translationX = offsetX

        // 缩放后调整纵向位移，保证首尾内容仍然可以滚动到
        var progress = 0f
        val list = child as? RecyclerView
        if (list != null) {
            val range = list.computeVerticalScrollRange()
            val maxScroll = range - height
            if (maxScroll > 0) {
                progress = list.computeVerticalScrollOffset().toFloat() / maxScroll
            }
        }
        child.translationY = -progress * height * (zoom - 1f)
    }
}
