package com.localcomic.reader.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.localcomic.reader.R

/**
 * 统一的锚点菜单：从触发点/手指位置弹出，优先右下，空间不足时翻转并保持在屏幕内。
 */
object AnchoredMenu {

    private var current: PopupWindow? = null

    /** 记录按下位置，长按时把手指坐标交给回调。 */
    fun setFingerLongPress(view: View, onLongPress: (Float, Float) -> Unit) {
        var downX = 0f
        var downY = 0f
        view.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                downX = event.rawX
                downY = event.rawY
            }
            false
        }
        view.setOnLongClickListener {
            onLongPress(downX, downY)
            true
        }
    }

    fun showItems(
        activity: Activity,
        root: View,
        x: Float,
        y: Float,
        labels: List<String>,
        onPick: (Int) -> Unit
    ) {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(activity, 14).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(0, dp(activity, 6), 0, dp(activity, 6))
        }
        val popup = PopupWindow(
            card,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            isFocusable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(activity, 8).toFloat()
            animationStyle = R.style.Animation_Dialog_Fade
        }

        labels.forEachIndexed { index, label ->
            val item = TextView(activity).apply {
                text = label
                textSize = 15f
                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(activity, 20), 0, dp(activity, 20), 0)
                background = RippleDrawable(ColorStateList.valueOf(0x1A000000), null, null)
                isClickable = true
                setOnClickListener {
                    popup.dismiss()
                    onPick(index)
                }
            }
            card.addView(
                item,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(activity, 46)
                )
            )
        }

        card.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val width = card.measuredWidth.coerceAtLeast(dp(activity, 140))
        val height = card.measuredHeight
        val margin = dp(activity, 8)
        val screenWidth = activity.resources.displayMetrics.widthPixels
        val screenHeight = activity.resources.displayMetrics.heightPixels
        var left = x.toInt() + dp(activity, 4)
        var top = y.toInt() + dp(activity, 4)
        if (left + width + margin > screenWidth) {
            left = x.toInt() - width - dp(activity, 4)
        }
        if (top + height + margin > screenHeight) {
            top = y.toInt() - height - dp(activity, 4)
        }
        left = left.coerceIn(margin, (screenWidth - width - margin).coerceAtLeast(margin))
        top = top.coerceIn(margin, (screenHeight - height - margin).coerceAtLeast(margin))

        current?.dismiss()
        current = popup
        popup.setOnDismissListener { if (current === popup) current = null }
        popup.width = width
        popup.showAtLocation(root, Gravity.TOP or Gravity.START, left, top)
    }

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}
