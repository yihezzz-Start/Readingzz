package com.localcomic.reader.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import com.localcomic.reader.data.PageTurnStore
import kotlin.math.abs
import kotlin.math.min

/**
 * 整屏 Bitmap 翻页：覆盖 / 滑动 / 仿真 / 无动画。
 *
 * 覆盖：旧页快照静止，新页从侧边滑入；
 * 滑动：两页同时位移；
 * 仿真：贝塞尔折线裁切当前页 + 镜像映射卷起背页 + 渐变阴影；
 * 全部按屏幕矩形整体驱动，不做半页剖分。
 */
class PageTurnView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun hasPage(direction: Int): Boolean
        /**
         * @param allowCapture 拖动过程中只允许命中已缓存的目标页（false，避免抓图遮罩打断跟手），
         * 松手或点击后才允许真正截图（true）。
         */
        fun requestTarget(direction: Int, allowCapture: Boolean)
        fun commitTurn(direction: Int)
        fun onCenterTap()
        /** 顶栏/底栏是否展开：展开时点击任意位置只收起工具栏，不翻页。 */
        fun isChromeExpanded(): Boolean
    }

    var listener: Listener? = null
    var mode: String = PageTurnStore.COVER

    private var current: Bitmap? = null
    private var target: Bitmap? = null
    private var targetDirection = 0
    private var distance = 0f
    private var startX = 0f
    private var startY = 0f
    private var lastX = 0f
    /** 首/末页拖拽时的橡皮筋标记：只有极小位移，松手必然回弹。 */
    private var blocked = false
    private var dragging = false
    /** 手指原始位移（不受目标页未就绪时的阻尼影响），用于松手判定。 */
    private var dragRaw = 0f
    private var settling = false
    private var pendingAuto = false
    /** 本次点击翻页的发起时刻，用于量化“手势→目标页就绪→落页”的耗时。 */
    private var turnRequestAt = 0L
    private var backgroundColor = Color.WHITE
    /** 首屏占位图（书籍封面）：在首张页面位图就绪前按最终尺寸等比显示，避免"放大瞬间"。 */
    private var placeholder: Bitmap? = null
    /** 抓图遮罩期间翻页层不可见：吞掉手势，但把有效点击记下来，遮罩撤掉后补发。 */
    var inputBlocked = false
    private var pendingTapX: Float? = null
    private var pageLabel: String? = null
    private var pageLabelColor = Color.GRAY
    private var pageLabelBg = 0
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val velocityTracker = VelocityTracker.obtain()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val dst = RectF()
    private var animator: ValueAnimator? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var sizeLogCount = 0

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (sizeLogCount++ < 4) {
            android.util.Log.d("PageTurnView", "尺寸 ${w}x$h prev=${oldw}x$oldh")
        }
    }

    fun setContent(bitmap: Bitmap?, background: Int) {
        // 先清空动画状态再取消动画，避免 cancel 触发的 onAnimationEnd 重复提交上一页。
        current = bitmap?.takeUnless { it.isRecycled }
        placeholder = null
        target = null
        targetDirection = 0
        distance = 0f
        dragRaw = 0f
        blocked = false
        dragging = false
        settling = false
        pendingAuto = false
        backgroundColor = background
        animator?.cancel()
        invalidate()
        // 首屏/换页位图就绪：把之前因为"没有当前页"而排队的滑动补发掉。
        // 延后一帧执行，避免和外层 setTarget 里的 resetImmediately 互相覆盖。
        post {
            if (current != null &&
                (deferredGesture || queuedTurns.isNotEmpty() || queuedTapX != null)
            ) {
                pumpQueuedGestures()
            }
        }
    }

    fun setTarget(bitmap: Bitmap?, direction: Int) {
        if (targetDirection != direction) return
        target = bitmap?.takeUnless { it.isRecycled }
        blocked = bitmap == null && !dragging
        if (pendingAuto) {
            pendingAuto = false
            if (bitmap != null) {
                android.util.Log.d(
                    "PageTurnView",
                    "目标页就绪 等待=${android.os.SystemClock.uptimeMillis() - turnRequestAt}ms " +
                        "dir=$direction"
                )
            }
            if (bitmap != null && targetDirection != 0) {
                if (deferredGesture || queuedTurns.isNotEmpty() || queuedTapX != null) {
                    // 等目标页期间用户又滑了：先把这一页直接落地（不再演 240ms 落页动画），
                    // 再按排队顺序继续，连续快滑时不会出现"有一页明显没翻"。
                    val dir = targetDirection
                    android.util.Log.d(
                        "PageTurnView",
                        "目标页到达，先落地上一页 dir=$dir 再执行排队手势" +
                            "（队列=${queuedTurns.size}）"
                    )
                    listener?.commitTurn(dir)
                    resetImmediately()
                    applyDeferredGesture()
                } else if (mode == PageTurnStore.NONE) {
                    val direction = targetDirection
                    listener?.commitTurn(direction)
                    resetImmediately()
                } else {
                    settleTo(width.toFloat(), true)
                }
            } else {
                android.util.Log.w(
                    "PageTurnView",
                    "挂起提交取消：目标页未就绪 direction=$targetDirection"
                )
                val hadDeferred = deferredGesture || queuedTurns.isNotEmpty() ||
                    queuedTapX != null
                resetImmediately()
                // 上一次翻页失败了，但排队的新手势不能跟着丢。
                if (hadDeferred) applyDeferredGesture()
            }
        } else if (dragging) {
            updateDistance(lastX)
        }
        invalidate()
    }

    fun currentTarget(): Bitmap? = target

    /** 当前已显示的整页位图（快照/首屏判断用）。 */
    fun currentBitmap(): Bitmap? = current?.takeUnless { it.isRecycled }

    /** 当前占位图（首屏封面）：抓图时用它顶替，避免翻页层隐藏后露出 WebView。 */
    fun currentPlaceholder(): Bitmap? = placeholder?.takeUnless { it.isRecycled }

    /** 首屏占位：等比居中绘制，任何时刻都不会被拉伸放大，位图就绪后由 setContent 一次性替换。 */
    fun setPlaceholder(bitmap: Bitmap?) {
        placeholder = bitmap?.takeUnless { it.isRecycled }
        invalidate()
    }

    /** 是否正在做翻页动画：动画期间禁止任何抓图，避免隐藏翻页层露出 WebView。 */
    fun isSettling(): Boolean = settling

    /** 手势是否处于静止状态（可安全抓图）。 */
    fun isIdle(): Boolean = !settling && !dragging && distance <= 0.01f

    /**
     * 目标页位图尚未缓存时仍按手指 1:1 跟手（EPUB 分页开启）。
     * EPUB 的目标页要等松手后才能截图，以前这里只跟 20% 位移，滑起来像被"拽住"；开启后拖动完全跟手，
     * 松手后照旧等截图到达再从当前位移落到下一页。TXT 保持原行为不变。
     */
    var trackFingerWithoutTarget = false

    /** 抓图期间记下按下位置，只有"真点击"才在遮罩撤掉后补发（滑动不能被当成点击翻页）。 */
    private var blockedDownX = 0f
    private var blockedDownY = 0f
    private var blockedLastX = 0f
    private var blockedLastY = 0f
    private var blockedDownAt = 0L
    /** 抓图期间被吞掉的滑动方向：遮罩撤掉后补一次翻页，避免"滑了却没反应"。 */
    private var pendingSwipeDirection = 0
    /** 手指是否在屏幕上（含抓图遮罩期间）：预取抓图据此让路，别抢在用户手势前隐藏翻页层。 */
    private var touching = false

    /** 目标页未就绪、上一次翻页还挂着时，用户又按下：把新手势排队，等上一页落地后立刻执行。 */
    private var deferredGesture = false
    private var deferredDownX = 0f
    private var deferredDownY = 0f
    private var deferredLastX = 0f
    private var deferredLastY = 0f
    private var deferredAt = 0L
    private var deferredReleased = false
    private var deferredWasTap = false
    private var deferredSwipeDirection = 0

    /**
     * 一次目标页等待期间可能积累了多次"已经抬起"的手势（高频连续快滑）。
     * 只用一个槽位会互相覆盖，导致中间几次滑动整页丢失；这里按顺序排队补发。
     */
    private val queuedTurns = ArrayDeque<Int>()
    private var queuedTapX: Float? = null
    /** 一次手势内是否已经提示过"目标页未就绪"，避免刷屏。 */
    private var blankHoldLogged = false

    fun isTouching(): Boolean = touching

    /** 离开阅读页/切模式时清空排队手势，避免回到前台后突然自动翻页。 */
    fun cancelPendingGestures() {
        queuedTurns.clear()
        queuedTapX = null
        deferredGesture = false
        deferredReleased = false
        deferredWasTap = false
        deferredSwipeDirection = 0
        pendingTapX = null
        pendingSwipeDirection = 0
        blockedDownAt = 0L
    }

    /** 把已抬起、但还没执行的排队手势转存进队列。 */
    private fun flushDeferredGesture() {
        if (!deferredGesture || !deferredReleased) return
        if (deferredWasTap) {
            if (queuedTapX == null) queuedTapX = deferredLastX
        } else if (deferredSwipeDirection != 0) {
            if (queuedTurns.size < MAX_QUEUED_TURNS) {
                queuedTurns.addLast(deferredSwipeDirection)
            } else {
                android.util.Log.w(
                    "PageTurnView",
                    "手势队列已满，丢弃 direction=$deferredSwipeDirection"
                )
            }
        }
        deferredGesture = false
        deferredReleased = false
        deferredWasTap = false
        deferredSwipeDirection = 0
    }

    /**
     * 依次补发排队的点击/滑动。
     * 一次只允许一个翻页在飞：等它落地（setTarget/setContent）后会再次调用这里继续，
     * 否则多个请求会互相覆盖 targetDirection，表现为"滑了只翻一页"。
     */
    private fun pumpQueuedGestures() {
        if (settling || pendingAuto || target != null || targetDirection != 0 ||
            animator?.isRunning == true
        ) {
            return
        }
        if (deferredGesture) {
            if (!deferredReleased) {
                // 手指还按着：位移已经够一次翻页就直接按当前位移执行，不必等到抬起。
                val dx = deferredLastX - deferredDownX
                val dy = deferredLastY - deferredDownY
                if (abs(dx) > width.coerceAtLeast(1) * 0.12f &&
                    abs(dx) > abs(dy) * 1.1f
                ) {
                    val dir = if (dx < 0) 1 else -1
                    deferredGesture = false
                    deferredReleased = true
                    if (listener?.hasPage(dir) != true) return
                    android.util.Log.d(
                        "PageTurnView",
                        "按住中的手势按当前位移执行 direction=$dir"
                    )
                    turnByTap(dir)
                }
                return
            }
            flushDeferredGesture()
        }
        var guard = 0
        while (guard++ < MAX_QUEUED_TURNS + 2) {
            val tap = queuedTapX
            if (tap != null) {
                queuedTapX = null
                android.util.Log.d("PageTurnView", "执行排队手势：点击")
                handleTap(tap)
                return
            }
            val dir = queuedTurns.removeFirstOrNull() ?: return
            if (current == null) continue
            if (listener?.hasPage(dir) != true) {
                android.util.Log.d("PageTurnView", "排队滑动到边界 direction=$dir")
                continue
            }
            android.util.Log.d(
                "PageTurnView",
                "执行排队手势：滑动 direction=$dir 剩余=${queuedTurns.size}"
            )
            turnByTap(dir)
            return
        }
    }

    /** 上一页落地/目标页到达后，把排队的手势继续执行下去。 */
    private fun applyDeferredGesture() {
        pumpQueuedGestures()
    }

    /**
     * 抓图被用户手势打断、且手指还按在屏幕上：把遮罩期间记下的按下点接管为一次正常拖动，
     * 后续 MOVE/UP 按原样驱动跟手与落页，用户不会感到"滑了没反应"。
     */
    fun adoptBlockedGesture() {
        // 注意不要依赖 inputBlocked：恢复流程会先把它置 false 再调用这里。
        inputBlocked = false
        if (blockedDownAt == 0L) {
            // 按下发生在遮罩之前：翻页层本来就在跟手，保持原状态即可。
            return
        }
        android.util.Log.d(
            "PageTurnView",
            "接管遮罩期按下的手势 x=${blockedDownX.toInt()}->${blockedLastX.toInt()}"
        )
        velocityTracker.clear()
        startX = blockedDownX
        startY = blockedDownY
        lastX = blockedLastX
        dragging = true
        distance = 0f
        dragRaw = 0f
        target = null
        targetDirection = 0
        blocked = false
        pendingAuto = false
        pendingTapX = null
        pendingSwipeDirection = 0
        blockedDownAt = 0L
        // 遮罩期间已经滑出一段距离：直接按当前位移起手，后续 MOVE/UP 继续跟手。
        val dx = lastX - startX
        val dy = blockedLastY - blockedDownY
        if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.1f) {
            val direction = if (dx < 0) 1 else -1
            targetDirection = direction
            turnRequestAt = android.os.SystemClock.uptimeMillis()
            blocked = listener?.hasPage(direction) != true
            if (!blocked) listener?.requestTarget(direction, false)
            updateDistance(lastX)
        }
        invalidate()
    }

    /** 遮罩撤掉后补发被吞掉的点击/滑动，避免抓图期间用户操作丢失。 */
    fun replayPendingTap() {
        val tap = pendingTapX
        val direction = pendingSwipeDirection
        pendingTapX = null
        pendingSwipeDirection = 0
        blockedDownAt = 0L
        if (tap != null) {
            handleTap(tap)
            return
        }
        if (direction != 0) {
            if (listener?.hasPage(direction) == true) {
                android.util.Log.d(
                    "PageTurnView",
                    "补发被遮罩吞掉的滑动 direction=$direction"
                )
                turnByTap(direction)
            } else {
                android.util.Log.d(
                    "PageTurnView",
                    "补发滑动但已到边界 direction=$direction"
                )
            }
        }
    }

    /** 点击左右两侧的自动翻页：目标页就绪后按当前模式落页。 */
    fun turnByTap(direction: Int) {
        if (settling) {
            // 连续翻页时点击常落在上一次落页动画期间：立即完成当前动画，别把这次点击丢掉。
            android.util.Log.d("PageTurnView", "点击翻页时结束上一次动画 dir=$direction")
            animator?.cancel()
            settling = false
        }
        if (current == null) {
            android.util.Log.d("PageTurnView", "点击翻页忽略：当前页截图未就绪 dir=$direction")
            return
        }
        if (listener?.hasPage(direction) != true) {
            android.util.Log.d("PageTurnView", "点击翻页忽略：hasPage=false dir=$direction")
            return
        }
        targetDirection = direction
        blocked = false
        pendingAuto = true
        turnRequestAt = android.os.SystemClock.uptimeMillis()
        listener?.requestTarget(direction, true)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touching = true
            blankHoldLogged = false
            android.util.Log.d(
                "PageTurnView",
                "按下 x=${event.x.toInt()} blocked=$inputBlocked settling=$settling " +
                    "current=${current != null}"
            )
        } else if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            touching = false
        }
        // 抓图遮罩期间翻页层不可见：吞掉手势；把真点击和有效滑动都记下来，遮罩撤掉后补发。
        if (inputBlocked) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    blockedDownX = event.x
                    blockedDownY = event.y
                    blockedLastX = event.x
                    blockedLastY = event.y
                    blockedDownAt = event.eventTime
                    pendingTapX = null
                    pendingSwipeDirection = 0
                }

                MotionEvent.ACTION_MOVE -> {
                    // 记下最新位置：手指还按着时恢复翻页层要靠它接管拖动。
                    blockedLastX = event.x
                    blockedLastY = event.y
                }

                MotionEvent.ACTION_UP -> {
                    val dx = event.x - blockedDownX
                    val dy = event.y - blockedDownY
                    val isTap = abs(dx) < touchSlop &&
                        abs(dy) < touchSlop &&
                        event.eventTime - blockedDownAt < 400L
                    if (isTap) {
                        pendingTapX = event.x
                    } else if (abs(dx) > width.coerceAtLeast(1) * 0.12f &&
                        abs(dx) > abs(dy) * 1.1f
                    ) {
                        // 左右滑动被遮罩吞掉：记住方向，恢复后补一次翻页。
                        pendingSwipeDirection = if (dx < 0) 1 else -1
                        android.util.Log.d(
                            "PageTurnView",
                            "滑块被遮罩吞掉 dx=${dx.toInt()} 记为 direction=$pendingSwipeDirection"
                        )
                    }
                }
            }
            return true
        }
        if (current == null) {
            // 页面截图/排版尚未就绪时也要消费手势，避免事件落到下层 WebView 造成分栏横滚错位。
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                }

                MotionEvent.ACTION_UP -> {
                    // 首屏位图还没到：把有效滑动记下来，位图就绪后补发一次，别让这次操作白滑。
                    val dx = event.x - startX
                    val dy = event.y - startY
                    if (abs(dx) > width.coerceAtLeast(1) * 0.12f &&
                        abs(dx) > abs(dy) * 1.1f
                    ) {
                        val direction = if (dx < 0) 1 else -1
                        if (queuedTurns.size < MAX_QUEUED_TURNS) queuedTurns.addLast(direction)
                        android.util.Log.d(
                            "PageTurnView",
                            "首屏未就绪，滑动排队 direction=$direction"
                        )
                    } else {
                        handleTap(event.x)
                    }
                }
            }
            return true
        }
        if (mode == PageTurnStore.NONE) return handleNoneMode(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 只要上一页还在"等目标页/落页动画"中，就把这次手势排队：
                // 以前只在 pendingAuto 且 target 为空时排队，落在 settleTo 动画里的按下会被
                // 直接接管成新拖动，导致上一页的落页被取消、两次滑动只翻一页。
                if (settling || pendingAuto || animator?.isRunning == true) {
                    animator?.cancel()
                    distance = 0f
                    dragRaw = 0f
                    dragging = false
                    // 上一次排队手势已经抬起：先入队，别被这次按下覆盖掉。
                    if (deferredGesture && deferredReleased) flushDeferredGesture()
                    deferredGesture = true
                    deferredReleased = false
                    deferredWasTap = false
                    deferredSwipeDirection = 0
                    deferredAt = event.eventTime
                    deferredDownX = event.x
                    deferredDownY = event.y
                    deferredLastX = event.x
                    deferredLastY = event.y
                    android.util.Log.d(
                        "PageTurnView",
                        "上一页仍在落页/等目标，手势排队 x=${event.x.toInt()} " +
                            "settling=$settling pendingAuto=$pendingAuto"
                    )
                    // 取消的只是落页动画（它已在 onAnimationEnd 里提交），之后没有"目标页到达"
                    // 事件再来唤醒排队手势，所以这里要立刻把手势接管成拖动。
                    if (!settling && !pendingAuto && target == null && animator?.isRunning != true) {
                        applyDeferredGesture()
                    }
                    return true
                }
                // 连续翻页时新手势经常落在上一次落页/回弹动画中间。以前这里直接吞掉整个手势，
                // 表现为"连续操作时偶尔滑了却没翻页"；现在立即结束上一步动画（提交或回弹）再接管。
                if (animator?.isRunning == true) {
                    android.util.Log.d(
                        "PageTurnView",
                        "新按下，结束未完成动画 settling=$settling"
                    )
                    animator?.cancel()
                }
                settling = false
                velocityTracker.clear()
                velocityTracker.addMovement(event)
                startX = event.x
                startY = event.y
                lastX = event.x
                dragging = true
                distance = 0f
                dragRaw = 0f
                target = null
                targetDirection = 0
                blocked = false
                pendingAuto = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (deferredGesture) {
                    deferredLastX = event.x
                    deferredLastY = event.y
                    return true
                }
                if (!dragging) return true
                lastX = event.x
                velocityTracker.addMovement(event)
                val dx = event.x - startX
                val dy = event.y - startY
                if (targetDirection == 0 && abs(dx) > touchSlop &&
                    abs(dx) > abs(dy) * 1.1f
                ) {
                    // 向左拖动看下一页，向右拖动看上一页。
                    val direction = if (dx < 0) 1 else -1
                    targetDirection = direction
                    // 拖动翻页同样记发起时刻，否则“翻页落地 总耗时”会算成开机时长。
                    turnRequestAt = android.os.SystemClock.uptimeMillis()
                    blocked = listener?.hasPage(direction) != true
                    if (blocked) {
                        android.util.Log.d(
                            "PageTurnView",
                            "拖动被判定为边界：direction=$direction（hasPage=false）"
                        )
                    } else {
                        // 拖动中只取已缓存的目标页，不发起截图：抓图需要隐藏翻页层，
                        // 在跟手过程中隐藏会露出下层 WebView 并让拖动卡住。
                        listener?.requestTarget(direction, false)
                    }
                }
                updateDistance(event.x)
                invalidate()
            }

            MotionEvent.ACTION_UP -> {
                if (deferredGesture) {
                    deferredLastX = event.x
                    deferredLastY = event.y
                    deferredReleased = true
                    val dx = event.x - deferredDownX
                    val dy = event.y - deferredDownY
                    deferredWasTap = abs(dx) < touchSlop && abs(dy) < touchSlop &&
                        event.eventTime - deferredAt < 400L
                    deferredSwipeDirection =
                        if (abs(dx) > width.coerceAtLeast(1) * 0.12f &&
                            abs(dx) > abs(dy) * 1.1f
                        ) {
                            if (dx < 0) 1 else -1
                        } else {
                            0
                        }
                    // 上一页若已落地，这里立即接手这次手势；否则等它的目标页到达后再接手。
                    post { pumpQueuedGestures() }
                    return true
                }
                if (!dragging) return true
                dragging = false
                velocityTracker.addMovement(event)
                velocityTracker.computeCurrentVelocity(1000)
                val velocityX = velocityTracker.xVelocity
                if (targetDirection == 0) {
                    handleTap(event.x)
                } else {
                    val widthPx = width.coerceAtLeast(1).toFloat()
                    val flingForward = (targetDirection == 1 && velocityX < -FLING_VELOCITY) ||
                        (targetDirection == -1 && velocityX > FLING_VELOCITY)
                    val enoughTurn = dragRaw > widthPx * COMMIT_RATIO || flingForward
                    when {
                        !blocked && target != null && enoughTurn ->
                            settleTo(widthPx, true)

                        // 目标页截图/排版还在路上：保持当前手势状态，等它到达后自动落页，
                        // 不再因为"还没截好图"而回弹。
                        !blocked && target == null && enoughTurn -> {
                            pendingAuto = true
                            android.util.Log.d(
                                "PageTurnView",
                                "目标页未就绪，挂起提交 direction=$targetDirection raw=$dragRaw"
                            )
                            // 不要停在半页：目标页没到之前只保留很小的位移，
                            // 否则松手后会长时间盯着"翻了一半、另一半是空白"的画面。
                            if (trackFingerWithoutTarget) holdPendingTurn(widthPx)
                            // 松手后才允许截图；目标页到达后再从当前位置播放落页动画。
                            listener?.requestTarget(targetDirection, true)
                        }

                        else -> {
                            android.util.Log.d(
                                "PageTurnView",
                                "回弹：blocked=$blocked target=${target != null} " +
                                    "raw=$dragRaw threshold=${widthPx * COMMIT_RATIO} fling=$flingForward"
                            )
                            settleTo(0f, false)
                        }
                    }
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                if (deferredGesture) {
                    deferredGesture = false
                    deferredReleased = false
                    deferredWasTap = false
                    deferredSwipeDirection = 0
                }
                if (dragging) {
                    dragging = false
                    settleTo(0f, false)
                }
            }
        }
        return true
    }

    /** 无动画：滑动超过阈值（或点击）时直接切换页面。 */
    private fun handleNoneMode(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                lastX = event.x
                dragging = true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return true
                val dx = event.x - lastX
                if (abs(dx) > touchSlop * 1.5f) {
                    val direction = if (dx < 0) 1 else -1
                    dragging = false
                    // 走与点击相同的请求链路，目标页渲染/截图完成后再无动画落页。
                    turnByTap(direction)
                }
            }

            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    handleTap(event.x)
                }
            }

            MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return true
    }

    private fun updateDistance(x: Float) {
        if (targetDirection == 0) {
            distance = 0f
            return
        }
        val raw = (if (targetDirection == 1) startX - x else x - startX)
            .coerceIn(0f, width.coerceAtLeast(1).toFloat())
        dragRaw = raw
        val max = width.coerceAtLeast(1).toFloat()
        if (target == null && !blocked && raw > touchSlop && !blankHoldLogged) {
            blankHoldLogged = true
            android.util.Log.d(
                "PageTurnView",
                "目标页未就绪，保持当前页不动（避免露出空白页） raw=${raw.toInt()}"
            )
        }
        distance = when {
            raw <= 0f -> 0f
            blocked -> min(raw * 0.15f, max * 0.05f)
            // EPUB：目标页位图没就绪时只给一点点阻尼反馈，绝不把当前页拖走：
            // 以前这里 1:1 跟手，右侧会露出整片背景，看起来就是"下一页空白"。
            // TXT 不启用 trackFingerWithoutTarget，保持原来的 12% 阻尼不变。
            target == null && trackFingerWithoutTarget -> min(raw * 0.06f, max * 0.04f)
            target == null -> min(raw * 0.20f, max * 0.12f)
            else -> raw.coerceAtMost(max)
        }
    }

    private fun handleTap(x: Float) {
        // 工具栏展开时，点击任意位置（含左右翻页热区）都只收起工具栏。
        if (listener?.isChromeExpanded() == true) {
            android.util.Log.d("PageTurnView", "轻点 x=${x.toInt()} 工具栏展开 => 收起")
            listener?.onCenterTap()
            return
        }
        val w = width.coerceAtLeast(1).toFloat()
        val action = when {
            x < w * 0.3f -> "上一页"
            x > w * 0.7f -> "下一页"
            else -> "展开工具栏"
        }
        android.util.Log.d("PageTurnView", "轻点 x=${x.toInt()} 工具栏收起 => $action")
        when {
            x < w * 0.3f -> turnByTap(-1)
            x > w * 0.7f -> turnByTap(1)
            else -> listener?.onCenterTap()
        }
    }

    /**
     * 目标页位图还没到时把画面收回一个很小的位移（约 8% 宽）。
     * 松手后如果停在半页，露出的那半边只是页面底色，看起来就像"下一页没加载、翻一半是空白"。
     * 收回来只保留"按了一下"的反馈，目标页到达后再从这个小位移继续播放落页动画。
     */
    private fun holdPendingTurn(widthPx: Float) {
        val start = distance
        val end = min(widthPx * 0.08f, start)
        if (start - end < 0.5f) return
        animator?.removeAllListeners()
        animator?.cancel()
        animator = ValueAnimator.ofFloat(start, end).apply {
            duration = 140L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                distance = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun settleTo(end: Float, commit: Boolean) {
        animator?.cancel()
        settling = true
        val start = distance
        animator = ValueAnimator.ofFloat(start, end).apply {
            duration = if (commit) 240L else 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                distance = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    settling = false
                    if (commit && target != null && targetDirection != 0) {
                        val direction = targetDirection
                        android.util.Log.d(
                            "PageTurnView",
                            "翻页落地 总耗时=${android.os.SystemClock.uptimeMillis() - turnRequestAt}ms " +
                                "dir=$direction"
                        )
                        listener?.commitTurn(direction)
                        target = null
                        targetDirection = 0
                        distance = 0f
                        invalidate()
                    } else {
                        resetImmediately()
                    }
                }
            })
            start()
        }
    }

    private fun resetImmediately() {
        target = null
        targetDirection = 0
        distance = 0f
        dragRaw = 0f
        blocked = false
        pendingAuto = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val bitmap = current
        if (bitmap == null || bitmap.isRecycled) {
            // 页面位图就绪前也要铺满背景色：否则下层 WebView 正在排版的画面会透出来，
            // 首屏封面就会先以未适配的大小闪一下再放大。
            canvas.drawColor(backgroundColor)
            // 封面占位按屏幕等比绘制，第一帧就是最终尺寸；真页面位图到达后一次性替换。
            drawPlaceholder(canvas)
            return
        }
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        // 绘制期间任何异常（位图被回收、内存不足等）都回退到静止页，避免崩溃结束阅读页。
        try {
            canvas.drawColor(backgroundColor)
            dst.set(0f, 0f, w, h)
            val next = target?.takeUnless { it.isRecycled }
            if (distance <= 0f || targetDirection == 0 || next == null) {
                if (next == null && !blocked && trackFingerWithoutTarget) {
                    // EPUB 目标页位图没就绪：当前页原地不动，避免把"下一页区域"露成空白。
                    // 只保留边界（blocked）时的小幅橡皮筋反馈；TXT 保持原有小幅位移。
                    canvas.drawBitmap(bitmap, null, dst, paint)
                } else if (next == null && distance > 0f && targetDirection != 0) {
                    val offset = if (targetDirection == 1) -distance else distance
                    drawBitmapAt(canvas, bitmap, offset)
                } else {
                    canvas.drawBitmap(bitmap, null, dst, paint)
                }
                return
            }
            when (mode) {
                PageTurnStore.SLIDE -> drawSlide(canvas, bitmap, next, w, h)
                PageTurnStore.CURL -> drawCurl(canvas, bitmap, next, w, h)
                else -> drawCover(canvas, bitmap, next, w, h)
            }
        } catch (t: Throwable) {
            android.util.Log.w("PageTurnView", "翻页绘制失败，已回退到静止页", t)
            resetImmediately()
        } finally {
            drawPageLabel(canvas)
        }
    }

    /** 页码由翻页层自己绘制：独立 TextView 会在窗口截图时被一起烧进页面位图。 */
    fun pageLabelText(): String? = pageLabel

    fun setPageLabel(text: String?, color: Int, background: Int) {
        if (pageLabel == text && pageLabelColor == color && pageLabelBg == background) return
        pageLabel = text
        pageLabelColor = color
        pageLabelBg = background
        invalidate()
    }

    private fun drawPlaceholder(canvas: Canvas) {
        val bmp = placeholder?.takeUnless { it.isRecycled } ?: return
        if (bmp.width <= 0 || bmp.height <= 0) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val scale = min(w / bmp.width, h / bmp.height)
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        val left = (w - dw) / 2f
        // 与真实页面一样顶端对齐：封面占位替换成首张页面位图时不会上下跳一下。
        dst.set(left, 0f, left + dw, dh)
        canvas.drawBitmap(bmp, null, dst, paint)
    }

    private fun drawPageLabel(canvas: Canvas) {
        val text = pageLabel ?: return
        if (text.isEmpty()) return
        val density = resources.displayMetrics.density
        labelPaint.textSize = 11f * resources.displayMetrics.scaledDensity
        labelPaint.color = pageLabelColor
        val padH = 10f * density
        val padV = 3f * density
        val textWidth = labelPaint.measureText(text)
        val fm = labelPaint.fontMetrics
        val textHeight = fm.descent - fm.ascent
        val cx = width / 2f
        val top = height - 18f * density - textHeight - padV * 2
        // 居中绘制：drawText 的 x 用中心点，底框左右按文字宽度对称展开。
        val left = cx - textWidth / 2 - padH
        val right = cx + textWidth / 2 + padH
        val bottom = top + textHeight + padV * 2
        if (pageLabelBg != 0) {
            labelBgPaint.color = pageLabelBg
            canvas.drawRoundRect(left, top, right, bottom, 9f * density, 9f * density, labelBgPaint)
        }
        canvas.drawText(text, cx, top + padV - fm.ascent, labelPaint)
    }

    private fun drawBitmapAt(canvas: Canvas, bitmap: Bitmap, dx: Float) {
        val w = width.toFloat()
        val h = height.toFloat()
        dst.set(dx, 0f, dx + w, h)
        canvas.drawBitmap(bitmap, null, dst, paint)
    }

    /**
     * 覆盖：
     * - 向后翻（下一页）：下一页铺在底层不动，当前页整体被抽走，右缘带投影；
     * - 向前翻（上一页）：当前页不动，上一页从左侧盖到当前页上，右缘带投影。
     */
    private fun drawCover(canvas: Canvas, current: Bitmap, target: Bitmap, w: Float, h: Float) {
        val shadowWidth = dp(28)
        if (targetDirection == 1) {
            // 底层先画下一页，当前页向左移出后自然露出下一页。
            canvas.drawBitmap(target, null, RectF(0f, 0f, w, h), paint)
            val dx = -distance
            drawBitmapAt(canvas, current, dx)
            val edge = dx + w
            shadowPaint.shader = LinearGradient(
                edge, 0f, edge + shadowWidth, 0f,
                0x88000000, 0x00000000, Shader.TileMode.CLAMP
            )
            canvas.drawRect(edge, 0f, edge + shadowWidth, h, shadowPaint)
        } else {
            canvas.drawBitmap(current, null, RectF(0f, 0f, w, h), paint)
            val dx = distance - w
            drawBitmapAt(canvas, target, dx)
            val edge = dx + w
            shadowPaint.shader = LinearGradient(
                edge, 0f, edge + shadowWidth, 0f,
                0x88000000, 0x00000000, Shader.TileMode.CLAMP
            )
            canvas.drawRect(edge, 0f, edge + shadowWidth, h, shadowPaint)
        }
        shadowPaint.shader = null
    }

    /** 滑动：两页同时位移，中间接触边加深色细影。 */
    private fun drawSlide(canvas: Canvas, current: Bitmap, target: Bitmap, w: Float, h: Float) {
        val offset = if (targetDirection == 1) -distance else distance
        drawBitmapAt(canvas, current, offset)
        val targetDx = if (targetDirection == 1) w - distance else distance - w
        drawBitmapAt(canvas, target, targetDx)
        val edge = if (targetDirection == 1) targetDx else offset + w
        val shadowWidth = dp(16) * (distance / w).coerceIn(0f, 1f)
        if (shadowWidth > 0f) {
            shadowPaint.shader = LinearGradient(
                edge - shadowWidth, 0f, edge, 0f,
                0x00000000, 0x44000000, Shader.TileMode.CLAMP
            )
            canvas.drawRect(edge - shadowWidth, 0f, edge, h, shadowPaint)
            shadowPaint.shader = null
        }
    }

    /** 仿真：贝塞尔折线裁切 + 背页镜像 + 渐变阴影。 */
    private fun drawCurl(canvas: Canvas, current: Bitmap, target: Bitmap, w: Float, h: Float) {
        canvas.drawBitmap(target, null, RectF(0f, 0f, w, h), paint)
        val d = distance
        val dir = targetDirection
        val foldX = if (dir == 1) w - d else d
        // 卷曲程度与拖动距离相关；越接近整页，折线弯曲越明显。
        val bow = min(d * 0.25f, h * 0.09f).coerceAtLeast(h * 0.01f)

        // 未卷起的当前页，按贝塞尔折线裁切。
        path.reset()
        if (dir == 1) {
            path.moveTo(0f, 0f)
            path.lineTo(foldX, 0f)
            path.cubicTo(foldX - bow, h * 0.33f, foldX + bow, h * 0.66f, foldX, h)
            path.lineTo(0f, h)
        } else {
            path.moveTo(w, 0f)
            path.lineTo(foldX, 0f)
            path.cubicTo(foldX + bow, h * 0.33f, foldX - bow, h * 0.66f, foldX, h)
            path.lineTo(w, h)
        }
        path.close()
        canvas.save()
        canvas.clipPath(path)
        canvas.drawBitmap(current, null, RectF(0f, 0f, w, h), paint)
        canvas.restore()

        // 卷起的背页：沿折线做镜像映射，形成纸张翻折的曲率。
        val flapLeft = if (dir == 1) foldX - d else foldX
        val flapRight = if (dir == 1) foldX else foldX + d
        path.reset()
        path.moveTo(foldX, 0f)
        if (dir == 1) {
            path.cubicTo(foldX + bow, h * 0.33f, foldX - bow, h * 0.66f, foldX, h)
        } else {
            path.cubicTo(foldX - bow, h * 0.33f, foldX + bow, h * 0.66f, foldX, h)
        }
        path.lineTo(flapRight, h)
        path.lineTo(flapLeft, h)
        path.lineTo(flapLeft, 0f)
        path.close()

        canvas.save()
        canvas.clipPath(path)
        canvas.translate(foldX * 2f, 0f)
        canvas.scale(-1f, 1f)
        canvas.drawBitmap(current, null, RectF(0f, 0f, w, h), paint)
        canvas.restore()

        // 背页渐变：靠折线一侧更暗，模拟背面受光。
        canvas.save()
        canvas.clipPath(path)
        shadowPaint.shader = LinearGradient(
            flapLeft, 0f, flapRight, 0f,
            0x33000000, 0x00000000, Shader.TileMode.CLAMP
        )
        canvas.drawRect(flapLeft, 0f, flapRight, h, shadowPaint)
        shadowPaint.shader = null
        canvas.restore()

        // 折线附近的投影，向未卷起一侧渐隐。
        val shadowWidth = dp(26) * (0.4f + d / w)
        if (dir == 1) {
            shadowPaint.shader = LinearGradient(
                foldX, 0f, foldX + shadowWidth, 0f,
                0x66000000, 0x00000000, Shader.TileMode.CLAMP
            )
            canvas.drawRect(foldX, 0f, foldX + shadowWidth, h, shadowPaint)
        } else {
            shadowPaint.shader = LinearGradient(
                foldX, 0f, foldX - shadowWidth, 0f,
                0x66000000, 0x00000000, Shader.TileMode.CLAMP
            )
            canvas.drawRect(foldX - shadowWidth, 0f, foldX, h, shadowPaint)
        }
        shadowPaint.shader = null
    }

    private fun dp(value: Int): Float = value * resources.displayMetrics.density

    override fun onDetachedFromWindow() {
        velocityTracker.recycle()
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    private companion object {
        /** 松手判定：位移超过 28% 宽，或速度反向超过该值。 */
        const val COMMIT_RATIO = 0.28f
        const val FLING_VELOCITY = 900f
        /** 高频连滑时最多排队的手势数：按快滑 150~200 次的突发量留足余量，超出的丢弃避免无限追页。 */
        const val MAX_QUEUED_TURNS = 32
    }
}
