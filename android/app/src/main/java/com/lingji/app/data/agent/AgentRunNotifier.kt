package com.lingji.app.data.agent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lingji.app.MainActivity
import com.lingji.app.R
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 运行状态的通知栏入口（承载「停止」）。
 *
 * 与悬浮岛分开：岛只在后台且有窗口时才出现，通知要覆盖前后台，且过去由
 * [com.lingji.app.data.phone.AgentOverlayController] 顺带发出、文案写死成
 * 「灵记正在操作手机」，普通问答也会被误报成在操控手机。这里按
 * [AgentNotificationPolicy] 的真实状态出文案。
 *
 * 生命周期跟着无障碍服务（服务在跑才有通知），与改造前一致：
 * 未开启无障碍时没有设备操控能力，也就不需要这条通知。
 */
@Singleton
class AgentRunNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: AgentRunStatusStore
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var shown = false
    private var agentWasRunning = false

    /** 「模式 + 正文」签名：流式回答每个 token 都会刷新状态，逐次 notify 会让通知栏抖动。 */
    private var lastSignature: String? = null

    fun start() {
        ensureChannel()
        if (job?.isActive == true) return
        job = scope.launch {
            combine(store.status, DeviceOperationTracker.operating) { agent, operating ->
                agent to operating
            }.collect { (agent, operating) ->
                val mode = AgentNotificationPolicy.decide(agent.isRunning, operating)
                if (mode == AgentNotificationMode.None) {
                    // 只在一次运行真正收尾时清设备计数。没有通知也可能是工作流在后台跑工具
                    // （此时 agent 状态并不 running），那种情况下不能把在飞的计数抹掉。
                    if (agentWasRunning) DeviceOperationTracker.reset()
                    agentWasRunning = false
                    cancel()
                } else {
                    agentWasRunning = true
                    post(mode, agent.title.ifBlank { context.getString(R.string.agent_overlay_running) })
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        agentWasRunning = false
        DeviceOperationTracker.reset()
        cancel()
    }

    private fun post(mode: AgentNotificationMode, body: String) {
        val signature = "${mode.name}|$body"
        if (shown && lastSignature == signature) return
        if (!canPostNotifications()) return
        val manager = NotificationManagerCompat.from(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_todo)
            .setContentTitle(context.getString(titleRes(mode)))
            .setContentText(body)
            .setContentIntent(openIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, context.getString(R.string.agent_overlay_stop), stopIntent())
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
            shown = true
            lastSignature = signature
        } catch (_: SecurityException) {
            // 权限可能在检查后被撤销；保持未展示，下次状态更新再重试
            shown = false
            lastSignature = null
        }
    }

    private fun cancel() {
        if (!shown) return
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        shown = false
        lastSignature = null
    }

    private fun titleRes(mode: AgentNotificationMode): Int = when (mode) {
        AgentNotificationMode.Operating -> R.string.agent_overlay_notification_title
        // 普通问答/整理/生成：助理确实在跑，但没有碰手机界面，不能再写「正在操作手机」
        else -> R.string.agent_running_notification_title
    }

    private fun stopIntent(): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_STOP,
        Intent(context, AgentStopReceiver::class.java).setAction(AgentStopReceiver.ACTION_STOP_AGENT),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun openIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_OPEN,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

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

    private companion object {
        /** 沿用改造前悬浮岛使用的渠道与通知 id，用户已有的通知设置不受影响。 */
        const val CHANNEL_ID = "agent_run_status"
        const val NOTIFICATION_ID = 0x0CB
        const val REQUEST_STOP = 0x0C1
        const val REQUEST_OPEN = 0x0C2
    }
}
