package com.lingji.app.data.phone

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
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
    private var notificationShown = false
    private var lastNotificationText: String? = null
    private var currentStatus = AgentRunStatusStore.Status()

    fun attach(service: AccessibilityService) {
        if (windowManager != null) {
            // 服务重连时窗口已失效，先清理再重建
            hide()
        }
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
                        hide()
                    }
                    // 通知栏只服务于 agent 运行；工作流由悬浮岛展示，避免出现无法取消的「停止」入口
                    updateNotification(if (agent.isRunning) agent else AgentRunStatusStore.Status())
                }
        }
    }

    fun detach() {
        statusJob?.cancel()
        statusJob = null
        hide()
        windowManager = null
        cancelNotification()
    }

    /**
     * 屏幕捕获期间隐藏悬浮岛，避免被 MediaProjection 录入截图；
     * 隐藏本身会让屏幕画面发生变化，等待几帧后取到的即干净画面。
     */
    suspend fun <T> withHidden(block: suspend () -> T): T {
        if (rootView == null) return block()
        hiddenForCapture = true
        withContext(Dispatchers.Main) { rootView?.visibility = View.INVISIBLE }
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
        val view = rootView ?: return
        rootView = null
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
        const val CAPTURE_HIDE_DELAY_MS = 150L
        const val WAITING_HINT_MS = 20_000L
        const val STUCK_HINT_MS = 60_000L
        const val NORMAL_LINE_COLOR = 0xFF57534E.toInt()
        const val REASONING_LINE_COLOR = 0x8A57534E.toInt()
        const val WAITING_HINT_COLOR = 0xFFB45309.toInt()
        const val STUCK_HINT_COLOR = 0xFFDC2626.toInt()
    }
}
