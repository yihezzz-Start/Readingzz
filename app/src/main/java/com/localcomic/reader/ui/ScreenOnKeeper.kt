package com.localcomic.reader.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

/**
 * 阅读期间的「10 分钟防息屏」。
 *
 * 规则：用户每有一次操作（触摸滑动、翻页、点按钮等，Activity 的 [Activity.onUserInteraction]
 * 都会回调），就给窗口加 [WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON]，保持不息屏，
 * 并把倒计时重置为 10 分钟；停手超过 10 分钟则移除该 flag，恢复系统默认息屏策略。
 *
 * Activity 切到后台/退出（按 Home、切其它应用、锁屏）时立即移除 flag 并取消计时，
 * 避免离开阅读页后仍继续常亮；回到前台时视为一次操作重新开始计时。
 */
class ScreenOnKeeper(private val activity: Activity) {

    companion object {
        /** 停手后继续常亮的时长。 */
        private const val IDLE_TIMEOUT_MS = 10 * 60 * 1000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var resumed = false

    private val clearRunnable = Runnable { clearFlag() }

    /** 进入前台：视为一次操作，避免刚打开就按系统超时息屏。 */
    fun onResume() {
        resumed = true
        onInteraction()
    }

    /** 每次用户操作都要调用：保持常亮并重新开始 10 分钟倒计时。 */
    fun onInteraction() {
        if (!resumed) return
        addFlag()
        handler.removeCallbacks(clearRunnable)
        handler.postDelayed(clearRunnable, IDLE_TIMEOUT_MS)
    }

    /** 切后台/退出：立即取消常亮，不在后台继续持有。 */
    fun onPause() {
        resumed = false
        handler.removeCallbacks(clearRunnable)
        clearFlag()
    }

    fun release() {
        resumed = false
        handler.removeCallbacksAndMessages(null)
        clearFlag()
    }

    private fun addFlag() {
        activity.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun clearFlag() {
        activity.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
