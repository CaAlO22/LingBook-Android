package com.lingji.app.data.phone

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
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
import com.lingji.app.R
import com.lingji.app.data.agent.AgentRunStatusStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
 * 叠加一个轻量状态条：无需悬浮窗权限，且不抢焦点、不接收触摸，因此不影响
 * get_screen 的 rootInActiveWindow 与 tap/swipe 的手势分发。
 *
 * 屏幕捕获会把悬浮窗一并录进画面，所以 [withHidden] 在 screenshot 取帧前
 * 临时隐藏窗口、结束后恢复；不能用 FLAG_SECURE，否则截图里会留下黑块。
 *
 * 通知栏不在此处：那里需要同时看到「有没有在动手机」，已交给
 * [com.lingji.app.data.agent.AgentRunNotifier]，避免把普通问答写成「正在操作手机」。
 */
@Singleton
class AgentOverlayController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: AgentRunStatusStore
) {

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var rootView: View? = null
    private var statusJob: Job? = null
    private var tickerJob: Job? = null
    private var dotAnimator: ObjectAnimator? = null
    private var visible = false
    private var hiddenForCapture = false
    private var currentStatus = AgentRunStatusStore.Status()
    /** 手势标注层：点按时画圆圈、滑动时画路径，动画结束后自动移除。 */
    private var markerView: GestureMarkerView? = null
    private var markerAnimator: ValueAnimator? = null

    fun attach(service: AccessibilityService) {
        if (windowManager != null) {
            // 服务重连时窗口已失效，先清理再重建
            hide()
        }
        windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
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
                        hide()
                    }
                    // 通知栏已移交 AgentRunNotifier：那里能同时看到设备操作状态，
                    // 普通问答不会再被写成「正在操作手机」
                }
        }
    }

    fun detach() {
        statusJob?.cancel()
        statusJob = null
        hide()
        clearMarker()
        windowManager = null
    }

    /**
     * 屏幕捕获期间隐藏悬浮岛，避免被 MediaProjection 录入截图；
     * 隐藏本身会让屏幕画面发生变化，等待几帧后取到的即干净画面。
     */
    suspend fun <T> withHidden(block: suspend () -> T): T {
        if (rootView == null && markerView == null) return block()
        hiddenForCapture = true
        withContext(Dispatchers.Main) {
            rootView?.visibility = View.INVISIBLE
            markerView?.visibility = View.INVISIBLE
        }
        return try {
            delay(CAPTURE_HIDE_DELAY_MS)
            block()
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                hiddenForCapture = false
                if (visible) showOrUpdate(currentStatus)
            }
        }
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
        if (rootView == null && hiddenForCapture) return
        if (rootView == null) {
            val view = LayoutInflater.from(context).inflate(R.layout.overlay_agent_island, null)
            val metrics = context.resources.displayMetrics
            val width = min(dp(360), metrics.widthPixels - dp(48))
            val params = WindowManager.LayoutParams(
                width,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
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
            runCatching { wm.addView(view, params) }.onFailure {
                windowManager = null
                return
            }
            rootView = view
            visible = true
            startPulse()
            startTicker()
        }
        bind(status)
        if (!hiddenForCapture) rootView?.visibility = View.VISIBLE
    }

    private fun bind(status: AgentRunStatusStore.Status) {
        val view = rootView ?: return
        view.findViewById<TextView>(R.id.agent_island_title).text =
            status.title.ifBlank { context.getString(R.string.agent_overlay_running) }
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
        // 手势标注是独立动画，不随状态岛显隐；动画结束后自行移除
        val view = rootView ?: return
        rootView = null
        runCatching { windowManager?.removeViewImmediate(view) }
    }

    private fun statusBarHeight(): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else dp(24)
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val CAPTURE_HIDE_DELAY_MS = 150L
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
