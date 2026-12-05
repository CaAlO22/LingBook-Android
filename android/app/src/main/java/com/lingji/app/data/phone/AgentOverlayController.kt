package com.lingji.app.data.phone

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.TextView
import androidx.annotation.MainThread
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lingji.app.MainActivity
import com.lingji.app.R
import com.lingji.app.data.agent.AgentRunStatusStore
import com.lingji.app.data.agent.AgentStopReceiver
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 全局 AI 运行悬浮岛。
 *
 * 应用切到后台执行手机操作时，应用内的 Compose 运行岛不可见，用户无法判断
 * 助理是在思考还是卡住。这里用无障碍服务的 [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY]
 * 叠加一个轻量状态条：无需悬浮窗权限，不抢焦点（FLAG_NOT_FOCUSABLE，因此不会成为
 * rootInActiveWindow），并带一个「停止」按钮可直接终止当前工作流。
 *
 * 窗口只有岛那一小块矩形，且保留 [WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL]：
 * 岛体本身接收点击（按钮可点），岛外的触摸仍然透传给下层应用，不会整屏拦截。
 *
 * 但「可点击」也带来两个副作用，都由 [withSuppressed] 这个统一入口处理：
 * 截图时会把悬浮窗一并录进画面；手势注入会被岛挡住或抢走事件。
 * 所以取帧前、以及**整段手势期间**都要临时收起，完成后再恢复。
 */
@Singleton
class AgentOverlayController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: AgentRunStatusStore
) {

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var rootView: View? = null

    /** 岛窗口的参数：收起期间要在上面加减 FLAG_NOT_TOUCHABLE，需要同一个对象才能 updateViewLayout。 */
    private var islandParams: WindowManager.LayoutParams? = null
    private var statusJob: Job? = null
    private var tickerJob: Job? = null
    private var dotAnimator: ObjectAnimator? = null
    private var visible = false

    /** 截图/手势的临时收起状态（引用计数 + 看门狗预算），外观由它统一决定。 */
    private val suppress = OverlaySuppressStateMachine()

    /** 看门狗：完成回调丢失时兜底恢复，避免手势失败后悬浮岛一直不回来。 */
    private var suppressionWatchdog: Job? = null
    private var stopRequested = false
    private var stopResetJob: Job? = null
    private var notificationShown = false
    private var lastNotificationText: String? = null
    private var currentStatus = AgentRunStatusStore.Status()
    /** 手势标注层：点按时画圆圈、滑动时画路径，动画结束后自动移除。 */
    private var markerView: GestureMarkerView? = null
    private var markerAnimator: ValueAnimator? = null

    fun attach(service: AccessibilityService) {
        if (windowManager != null) {
            // 服务重连时窗口已失效，先清理再重建
            hide()
        }
        suppressionWatchdog?.cancel()
        suppressionWatchdog = null
        suppress.releaseAll()
        windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ensureChannel()
        statusJob?.cancel()
        statusJob = mainScope.launch {
            combine(
                store.status,
                store.workflowStatus,
                store.appForeground
            ) { agent, workflow, foreground -> Triple(agent, workflow, foreground) }
                .collect { (agent, workflow, foreground) ->
                    // agent 在思考/回答时优先展示 agent 状态，其余时间展示手机操控工作流进度
                    val effective = if (agent.isRunning) {
                        agent
                    } else {
                        store.workflowAsStatus(workflow) ?: agent
                    }
                    currentStatus = effective
                    if (effective.isRunning && !foreground) {
                        showOrUpdate(effective)
                    } else {
                        // 运行结束（含被岛上的「停止」终止的情况）：解除停止按钮的按下锁定
                        stopRequested = false
                        stopResetJob?.cancel()
                        stopResetJob = null
                        hide()
                    }
                    // 通知栏只服务于 agent 运行；工作流的停止入口在悬浮岛上
                    updateNotification(if (agent.isRunning) agent else AgentRunStatusStore.Status())
                }
        }
    }

    fun detach() {
        statusJob?.cancel()
        statusJob = null
        suppressionWatchdog?.cancel()
        suppressionWatchdog = null
        // 服务解绑时把手势/截图留下的抑制登记一并清掉，别把状态带到下一次连接
        suppress.releaseAll()
        hide()
        clearMarker()
        windowManager = null
        cancelNotification()
    }

    /**
     * 统一的「临时收起悬浮岛 → 执行 → 恢复」入口，截图与无障碍手势共用。
     * 生命周期契约见 [OverlaySuppressStateMachine.held]：恢复时机就是 [block] 返回的那一刻，
     * 引用计数合并并发抑制，异常与取消也一定释放。
     */
    suspend fun <T> withSuppressed(
        reason: SuppressReason,
        holdMs: Long = OverlaySuppressPolicy.defaultHoldMs(reason),
        block: suspend () -> T
    ): T = suppress.held(reason, holdMs, syncAppearance = ::syncAppearance, block = block)

    /**
     * 手势专用入口：收起时长按笔画时间轴计算，覆盖到最后一段事件抬起；
     * 真实恢复时机仍是 [block] 返回（即 dispatchGesture 的 onCompleted/onCancelled），
     * 所以长滑、分段拖拽整个过程岛都不会挡在路上。
     */
    suspend fun <T> withGestureHidden(
        strokes: List<GestureStroke>,
        block: suspend () -> T
    ): T = withSuppressed(
        SuppressReason.Gesture,
        holdMs = OverlaySuppressPolicy.gestureHoldMs(strokes),
        block = block
    )

    /** 截图抑制是否正在进行：此时新增的标注层会直接被录进画面，跳过不画。 */
    private fun markersBlocked(): Boolean = suppress.hidesMarkers

    /**
     * 把状态机的当前外观同步到窗口，并按剩余预算重挂看门狗。
     *
     * 每次都读**最新**外观而不是变化瞬间的快照，因此多个抑制并发时，
     * 即使主线程上的同步调用先后乱序，也不会把岛留在过期的显示/拦截状态。
     */
    private suspend fun syncAppearance() = withContext(Dispatchers.Main) {
        applyAppearance(suppress.appearance)
        restartSuppressionWatchdog()
    }

    /** 看门狗：完成回调丢失（服务被解绑、系统吞事件）时兜底恢复，避免手势失败后岛不回来。 */
    @MainThread
    private fun restartSuppressionWatchdog() {
        suppressionWatchdog?.cancel()
        suppressionWatchdog = null
        val delayMs = suppress.watchdogDelayMs() ?: return
        suppressionWatchdog = mainScope.launch {
            delay(delayMs)
            // 只有预算真的用完仍未释放才强制恢复：正常路径下释放已取消本协程
            if (suppress.expireIfOverdue()) {
                applyAppearance(suppress.appearance)
                restartSuppressionWatchdog()
            }
        }
    }

    /** 把状态机算出的外观落到窗口上（写操作自身幂等，可反复同步）。 */
    @MainThread
    private fun applyAppearance(appearance: IslandAppearance) {
        // 岛还没挂上来时无需处理，showOrUpdate 会再应用一次当前外观
        if (rootView != null) {
            rootView?.visibility = if (appearance.islandVisible) View.VISIBLE else View.INVISIBLE
            setInteractive(appearance.islandTouchable)
        }
        markerView?.visibility = if (appearance.markersVisible) View.VISIBLE else View.INVISIBLE
    }

    /**
     * 岛体本身要不要接收点击。关掉时补上 FLAG_NOT_TOUCHABLE，让注入的手势直接落到下层应用；
     * 无论开关都不会拦截岛外区域——窗口只有岛那一小块，且一直是 FLAG_NOT_TOUCH_MODAL。
     */
    @MainThread
    private fun setInteractive(touchable: Boolean) {
        val view = rootView ?: return
        val params = islandParams ?: return
        val wanted = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (wanted == params.flags) return
        params.flags = wanted
        runCatching { windowManager?.updateViewLayout(view, params) }
    }

    /**
     * 信息岛：点击位置标注。
     *
     * agent 在后台点按别的应用时用户看不到发生了什么，这里在无障碍悬浮层上画一个扩散圆圈，
     * 让人知道刚刚点的是哪里、有没有点偏。窗口不接收触摸也不抢焦点，不影响原手势。
     */
    fun markTap(x: Float, y: Float) {
        // 工具在 IO 线程执行，窗口的增删必须在主线程
        mainScope.launch { playMarker(GestureMarkerView.Mode.TAP, x, y, x, y, durationMs = 0L) }
    }

    /** 滑动手势路径标注：从起点到终点画一条带箭头的线，耗时与原手势同步。 */
    fun markSwipe(x1: Float, y1: Float, x2: Float, y2: Float, gestureMs: Long) {
        mainScope.launch {
            playMarker(GestureMarkerView.Mode.SWIPE, x1, y1, x2, y2, durationMs = gestureMs)
        }
    }

    private fun playMarker(
        mode: GestureMarkerView.Mode,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long
    ) {
        val wm = windowManager ?: return
        // 截图抑制期间连标注层也不能出现，否则会被录进画面
        if (markersBlocked()) return
        // 每次手势都会重建标记层，避免上一段动画的残留叠加
        clearMarker()
        val view = GestureMarkerView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable = false
            isClickable = false
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 标记层必须与 dispatchGesture 同一坐标系：从屏幕 (0,0) 开始，含系统栏。
                setFitInsetsTypes(0)
                setFitInsetsIgnoringVisibility(true)
            }
        }
        if (runCatching { wm.addView(view, params) }.isFailure) return
        markerView = view
        markerAnimator = view.play(mode, x1, y1, x2, y2, durationMs) { clearMarker() }
    }

    private fun clearMarker() {
        markerAnimator?.cancel()
        markerAnimator = null
        val view = markerView ?: return
        markerView = null
        runCatching { windowManager?.removeViewImmediate(view) }
    }

    private fun showOrUpdate(status: AgentRunStatusStore.Status) {
        val wm = windowManager ?: return
        if (rootView == null) {
            val view = LayoutInflater.from(context).inflate(R.layout.overlay_agent_island, null)
            val metrics = context.resources.displayMetrics
            val width = min(dp(360), metrics.widthPixels - dp(48))
            // 注意没有 FLAG_NOT_TOUCHABLE：岛要接收「停止」的点击。
            // FLAG_NOT_TOUCH_MODAL + 只有岛那一小块矩形窗口 = 岛外触摸照样落到下层应用。
            val params = WindowManager.LayoutParams(
                width,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = statusBarHeight() + dp(8)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            view.isFocusable = false
            bindStopButton(view)
            runCatching { wm.addView(view, params) }.onFailure {
                windowManager = null
                return
            }
            rootView = view
            islandParams = params
            visible = true
            startPulse()
            startTicker()
        }
        bind(status)
        // 截图/手势抑制期间挂上来的岛要保持收起，不能让状态刷新把它顶回屏幕
        applyAppearance(suppress.appearance)
    }

    /**
     * 岛上的「停止」：一次点击即终止当前工作流与 home agent 运行。
     *
     * 停止是异步的（取消协程 + 落库 aborted），点完先把按钮锁住并显示「正在停止…」，
     * 运行真正结束时会随窗口一起消失；若 [STOP_RESET_MS] 后仍在运行（例如取消被吞掉），
     * 自动解锁让用户能再点一次，而不是留下一个按不动的按钮。
     */
    private fun bindStopButton(view: View) {
        view.findViewById<View>(R.id.agent_island_stop)?.setOnClickListener {
            if (stopRequested) return@setOnClickListener
            stopRequested = true
            store.requestStop()
            applyStopState()
            stopResetJob?.cancel()
            stopResetJob = mainScope.launch {
                delay(STOP_RESET_MS)
                stopRequested = false
                applyStopState()
            }
        }
    }

    private fun applyStopState() {
        val root = rootView ?: return
        val stop = root.findViewById<TextView>(R.id.agent_island_stop) ?: return
        stop.isEnabled = !stopRequested
        stop.alpha = if (stopRequested) 0.45f else 1f
        val title = root.findViewById<TextView>(R.id.agent_island_title) ?: return
        if (stopRequested) {
            title.text = context.getString(R.string.agent_overlay_stopping)
        } else if (currentStatus.isRunning) {
            // 解锁后要把标题换回真实进度：心跳刷新只走 renderHeartbeat，不重新 bind 标题
            title.text = currentStatus.title.ifBlank { context.getString(R.string.agent_overlay_running) }
        }
    }

    private fun bind(status: AgentRunStatusStore.Status) {
        val view = rootView ?: return
        view.findViewById<TextView>(R.id.agent_island_title).text =
            status.title.ifBlank { context.getString(R.string.agent_overlay_running) }
        applyStopState()
        val lineView = view.findViewById<TextView>(R.id.agent_island_line)
        if (status.latestLine.isBlank()) {
            lineView.visibility = View.GONE
        } else {
            lineView.visibility = View.VISIBLE
            lineView.text = status.latestLine
            lineView.setTextColor(
                if (status.latestLineIsReasoning) REASONING_LINE_COLOR else NORMAL_LINE_COLOR
            )
            lineView.setTypeface(
                null,
                if (status.latestLineIsReasoning) Typeface.ITALIC else Typeface.NORMAL
            )
        }
        renderHeartbeat(status)
    }

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = mainScope.launch {
            while (isActive && visible) {
                renderHeartbeat(currentStatus)
                delay(1000)
            }
        }
    }

    private fun renderHeartbeat(status: AgentRunStatusStore.Status) {
        val view = rootView ?: return
        val now = System.currentTimeMillis()
        val elapsedSeconds = ((now - status.startedAt) / 1000).coerceAtLeast(0)
        view.findViewById<TextView>(R.id.agent_island_elapsed).text = String.format(
            Locale.US, "%02d:%02d", elapsedSeconds / 60, elapsedSeconds % 60
        )
        val idle = (now - status.lastUpdateAt).coerceAtLeast(0)
        val hintView = view.findViewById<TextView>(R.id.agent_island_hint)
        when {
            idle > STUCK_HINT_MS -> {
                hintView.visibility = View.VISIBLE
                hintView.setTextColor(STUCK_HINT_COLOR)
                hintView.text = context.getString(R.string.agent_overlay_stuck)
            }

            idle > WAITING_HINT_MS -> {
                hintView.visibility = View.VISIBLE
                hintView.setTextColor(WAITING_HINT_COLOR)
                hintView.text = context.getString(R.string.agent_overlay_waiting)
            }

            else -> hintView.visibility = View.GONE
        }
    }

    private fun startPulse() {
        val dot = rootView?.findViewById<View>(R.id.agent_island_dot) ?: return
        dotAnimator?.cancel()
        dotAnimator = ObjectAnimator.ofFloat(dot, View.ALPHA, 0.35f, 1f).apply {
            duration = 1200
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun hide() {
        visible = false
        tickerJob?.cancel()
        tickerJob = null
        dotAnimator?.cancel()
        dotAnimator = null
        stopResetJob?.cancel()
        stopResetJob = null
        stopRequested = false
        // 手势标注是独立动画，不随状态岛显隐；动画结束后自行移除
        val view = rootView ?: return
        rootView = null
        islandParams = null
        runCatching { windowManager?.removeViewImmediate(view) }
    }

    private fun updateNotification(status: AgentRunStatusStore.Status) {
        if (!status.isRunning) {
            cancelNotification()
            return
        }
        if (!canPostNotifications()) return
        val text = status.title.ifBlank { context.getString(R.string.agent_overlay_running) }
        // 流式输出每次 token 都会触发状态更新，通知只在标题变化时刷新，避免通知栏抖动
        if (notificationShown && lastNotificationText == text) return
        val manager = NotificationManagerCompat.from(context)
        val stopIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_STOP,
            Intent(context, AgentStopReceiver::class.java).setAction(AgentStopReceiver.ACTION_STOP_AGENT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            context,
            REQUEST_OPEN,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_todo)
            .setContentTitle(context.getString(R.string.agent_overlay_notification_title))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, context.getString(R.string.agent_overlay_stop), stopIntent)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
            notificationShown = true
            lastNotificationText = text
        } catch (_: SecurityException) {
            // 权限可能在检查后撤销；保持未展示状态，下次状态更新再重试。
            notificationShown = false
            lastNotificationText = null
        }
    }

    private fun cancelNotification() {
        if (!notificationShown) return
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        notificationShown = false
        lastNotificationText = null
    }

    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.agent_overlay_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.agent_overlay_channel_desc)
                }
            )
        }
    }

    private fun statusBarHeight(): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else dp(24)
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val CHANNEL_ID = "agent_run_status"
        const val NOTIFICATION_ID = 0x0CB
        const val REQUEST_STOP = 0x0C1
        const val REQUEST_OPEN = 0x0C2

        /** 岛上「停止」点下去后多久没停成就重新允许点击。 */
        const val STOP_RESET_MS = 6_000L
        const val WAITING_HINT_MS = 20_000L
        const val STUCK_HINT_MS = 60_000L
        const val NORMAL_LINE_COLOR = 0xFF57534E.toInt()
        const val REASONING_LINE_COLOR = 0x8A57534E.toInt()
        const val WAITING_HINT_COLOR = 0xFFB45309.toInt()
        const val STUCK_HINT_COLOR = 0xFFDC2626.toInt()
    }
}

/**
 * 手势标注层：点按时画一个从触点扩散的圆圈，滑动时按手势时长逐段画出路径与箭头。
 *
 * 线条用「白色粗描边 + 蓝色主描边」双画法，深色与浅色界面上都能看清；
 * 动画结束由 [AgentOverlayController] 移除窗口，不会在屏幕上留下残影。
 */
private class GestureMarkerView(context: Context) : View(context) {

    enum class Mode { TAP, SWIPE }

    private val density = context.resources.displayMetrics.density
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var mode = Mode.TAP
    private var startX = 0f
    private var startY = 0f
    private var endX = 0f
    private var endY = 0f
    private var progress = 0f
    private var linePortion = 1f

    fun play(
        mode: Mode,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        gestureMs: Long,
        onEnd: () -> Unit
    ): ValueAnimator {
        this.mode = mode
        startX = x1
        startY = y1
        endX = x2
        endY = y2
        val total = if (mode == Mode.TAP) {
            TAP_TOTAL_MS
        } else {
            gestureMs.coerceAtLeast(MIN_GESTURE_MS) + FADE_MS
        }
        linePortion = if (mode == Mode.TAP) 1f else {
            gestureMs.coerceAtLeast(MIN_GESTURE_MS).toFloat() / total
        }
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = total
            interpolator = LinearInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    onEnd()
                }
            })
        }
        animator.start()
        return animator
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        when (mode) {
            Mode.TAP -> drawTap(canvas)
            Mode.SWIPE -> drawSwipe(canvas)
        }
    }

    private fun drawTap(canvas: Canvas) {
        val alpha = ((1f - progress) * 255f).toInt().coerceIn(0, 255)
        val grow = (progress / TAP_RING_PORTION).coerceIn(0f, 1f)
        val radius = dp(9f) + dp(26f) * grow
        // 白色粗描边打底，再叠蓝色主描边
        strokePaint.color = 0xFFFFFFFF.toInt()
        strokePaint.alpha = (alpha * 0.7f).toInt()
        strokePaint.strokeWidth = dp(6f)
        canvas.drawCircle(startX, startY, radius, strokePaint)
        strokePaint.color = MARKER_COLOR
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.5f)
        canvas.drawCircle(startX, startY, radius, strokePaint)
        fillPaint.color = MARKER_COLOR
        fillPaint.alpha = alpha
        canvas.drawCircle(startX, startY, dp(5f), fillPaint)
    }

    private fun drawSwipe(canvas: Canvas) {
        val lineT = (progress / linePortion).coerceIn(0f, 1f)
        val fade = if (progress <= linePortion) {
            1f
        } else {
            (1f - (progress - linePortion) / (1f - linePortion).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
        }
        val alpha = (fade * 255f).toInt().coerceIn(0, 255)
        val headX = startX + (endX - startX) * lineT
        val headY = startY + (endY - startY) * lineT

        strokePaint.color = 0xFFFFFFFF.toInt()
        strokePaint.alpha = (alpha * 0.7f).toInt()
        strokePaint.strokeWidth = dp(8f)
        canvas.drawLine(startX, startY, headX, headY, strokePaint)
        strokePaint.color = MARKER_COLOR
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(3f)
        canvas.drawLine(startX, startY, headX, headY, strokePaint)

        fillPaint.color = MARKER_COLOR
        fillPaint.alpha = alpha
        canvas.drawCircle(startX, startY, dp(5f), fillPaint)

        // 沿滑动方向画箭头，提示手势终点
        val dx = headX - startX
        val dy = headY - startY
        if (kotlin.math.hypot(dx, dy) > dp(24f)) {
            val angle = kotlin.math.atan2(dy, dx)
            val arrow = dp(14f)
            val wing = Math.PI / 7
            canvas.drawLine(
                headX, headY,
                headX - (arrow * kotlin.math.cos(angle - wing)).toFloat(),
                headY - (arrow * kotlin.math.sin(angle - wing)).toFloat(),
                strokePaint
            )
            canvas.drawLine(
                headX, headY,
                headX - (arrow * kotlin.math.cos(angle + wing)).toFloat(),
                headY - (arrow * kotlin.math.sin(angle + wing)).toFloat(),
                strokePaint
            )
        }
    }

    private fun dp(value: Float): Float = value * density

    private companion object {
        const val TAP_TOTAL_MS = 700L
        const val FADE_MS = 350L
        const val MIN_GESTURE_MS = 120L
        const val TAP_RING_PORTION = 0.65f
        /** 蓝色标注色，与常见界面配色区分度高。 */
        val MARKER_COLOR = 0xFF3B82F6.toInt()
    }
}
