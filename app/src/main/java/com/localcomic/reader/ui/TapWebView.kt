package com.localcomic.reader.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.webkit.WebView
import kotlin.math.abs

/** 支持中央轻点回调与滚动回调的 WebView。 */
class TapWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : WebView(context, attrs, defStyle) {

    var onCenterTap: (() -> Unit)? = null
    var onScroll: ((Int, Int) -> Unit)? = null

    val scrollRange: Int
        get() = computeVerticalScrollRange()
    val scrollExtent: Int
        get() = computeVerticalScrollExtent()
    val scrollOffset: Int
        get() = computeVerticalScrollOffset()
    val horizontalRange: Int
        get() = computeHorizontalScrollRange()

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
            }
            MotionEvent.ACTION_UP -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                // 滚动模式没有翻页热区，正文任意位置轻点都切换工具栏。
                if (dx < touchSlop && dy < touchSlop) onCenterTap?.invoke()
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        onScroll?.invoke(l, t)
    }
}
