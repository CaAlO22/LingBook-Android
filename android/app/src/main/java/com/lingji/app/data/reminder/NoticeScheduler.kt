package com.lingji.app.data.reminder

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lingji.app.MainActivity
import com.lingji.app.R
import com.lingji.app.data.db.dao.AgentNoticeDao
import com.lingji.app.data.db.entities.AgentNoticeEntity
import com.lingji.app.data.dream.SayDeliveryCoordinator
import com.lingji.app.data.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * 助理定时通知调度，复用待办提醒的 AlarmManager 链路。
 *
 * target=user：到点发系统通知，进程无需常驻。
 * target=self：到点尝试拉起 [NoticeExecutionService] 执行 agent loop；
 * 系统拒绝后台启动时保持 pending，由 [deliverDueSelfNotices] 在下次打开应用时补执行。
 */
@Singleton
class NoticeScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val noticeDao: AgentNoticeDao,
    private val settingsRepository: SettingsRepository,
    private val sayDelivery: Provider<SayDeliveryCoordinator>
) {

    companion object {
        const val EXTRA_ID = "notice_id"
        const val EXTRA_OPEN_CONVERSATION = "open_notice_conversation"
        private const val CHANNEL_ID = "agent_notices"
        private const val TAG = "AgentNotice"
        // 执行服务单次超时 150s，超过该阈值仍为 running 视为被系统强停遗留
        private const val STALE_RUNNING_MS = 10 * 60 * 1000L
    }

    fun schedule(notice: AgentNoticeEntity) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pendingIntent = pendingIntent(notice.id, PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, notice.triggerAt, pendingIntent)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, notice.triggerAt, pendingIntent)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "exact alarm denied, fallback to inexact", e)
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, notice.triggerAt, pendingIntent)
        }
    }

    fun cancel(id: String) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pendingIntent = pendingIntent(id, PendingIntent.FLAG_UPDATE_CURRENT)
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }

    /** 开机、应用更新或时区变化后重排；已过期的 user 通知立即补发。 */
    suspend fun restoreAll() {
        val now = System.currentTimeMillis()
        recoverStaleRunning(now)
        noticeDao.getPendingOnce().forEach { notice ->
            when {
                notice.triggerAt > now -> schedule(notice)
                isSayNotice(notice.id) -> sayDelivery.get().handleAlarm(notice.id)
                notice.target == "user" -> {
                    if (noticeDao.claimDone(notice.id, now) == 1) notifyUser(notice)
                }
                // 过期的 self 通知留给应用打开时的 deliverDueSelfNotices
            }
        }
    }

    /** 闹钟触发入口。 */
    suspend fun handleAlarm(id: String) {
        val notice = noticeDao.getByIdOnce(id) ?: return
        if (notice.status != "pending") return
        if (isSayNotice(id)) {
            sayDelivery.get().handleAlarm(id)
            return
        }
        val now = System.currentTimeMillis()
        if (notice.target == "user") {
            if (noticeDao.claimDone(id, now) == 1) notifyUser(notice)
        } else {
            startExecution(id)
        }
    }

    private fun isSayNotice(id: String): Boolean =
        id.startsWith("say:") || id.startsWith("urgent:")

    /** 应用回到前台时补执行到期未跑的 self 通知（保底轨）。 */
    suspend fun deliverDueSelfNotices() {
        val now = System.currentTimeMillis()
        // 普通打开应用也先回收系统强停遗留的 running 记录，否则只能等下次开机/更新恢复。
        recoverStaleRunning(now)
        noticeDao.getDueSelfOnce(now).forEach { startExecution(it.id) }
    }

    private suspend fun recoverStaleRunning(now: Long) {
        noticeDao.getStaleRunningOnce(now - STALE_RUNNING_MS).forEach {
            noticeDao.updateStatus(it.id, "pending", null, now)
        }
    }

    private suspend fun startExecution(id: String) {
        val now = System.currentTimeMillis()
        // 原子认领：闹钟轨与保底轨并发时只有一方能启动执行
        if (noticeDao.claimRunning(id, now) != 1) return
        try {
            NoticeExecutionService.start(context, id)
        } catch (t: Throwable) {
            // 后台启动被系统拒绝（Doze / ROM 限制）：回退 pending，等下次打开应用补执行
            Log.w(TAG, "background execution blocked, defer to next app open", t)
            noticeDao.updateStatus(id, "pending", null, System.currentTimeMillis())
        }
    }

    suspend fun notifyUser(notice: AgentNoticeEntity) {
        notify(
            notificationId = ("notice:${notice.id}").hashCode(),
            title = context.getString(R.string.notice_user_title),
            text = notice.content,
            chipText = context.getString(R.string.notice_live_chip)
        )
    }

    suspend fun notifyResult(title: String, text: String, conversationId: String? = null) {
        notify(notificationId = ("notice-result:${System.currentTimeMillis()}").hashCode(), title = title, text = text, conversationId = conversationId)
    }

    /** 灵记想说：闲聊与紧急共用通知渠道，标题区分级别；紧急提醒走灵动岛。 */
    suspend fun notifyProactive(urgent: Boolean, text: String, conversationId: String) {
        notify(
            notificationId = ("say:${System.currentTimeMillis()}:${text.hashCode()}").hashCode(),
            title = context.getString(if (urgent) R.string.say_urgent_title else R.string.say_chat_title),
            text = text,
            conversationId = conversationId,
            chipText = if (urgent) context.getString(R.string.say_urgent_chip) else null
        )
    }

    private suspend fun notify(
        notificationId: Int,
        title: String,
        text: String,
        conversationId: String? = null,
        chipText: String? = null
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "notification permission not granted, skip notify")
            return
        }
        ensureChannel()
        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            // 信息岛：点通知直接打开对应的主动会话，而不是停在首页卡片列表
            if (conversationId != null) putExtra(EXTRA_OPEN_CONVERSATION, conversationId)
            // 信息岛：灵动岛通知常驻状态栏，点开即撤销，避免胶囊残留
            putExtra(ImportantNotification.EXTRA_DISMISS_NOTIFICATION_ID, notificationId)
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            notificationId,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 信息岛：重要通知优先用 Android 16 灵动岛展示，设备不支持或用户关闭开关时回落普通通知
        if (chipText != null && settingsRepository.getSettingsOnce().liveUpdateEnabled) {
            ImportantNotification.create(
                context = context,
                channelId = CHANNEL_ID,
                notificationId = notificationId,
                title = title,
                text = text,
                chipText = chipText,
                contentIntent = contentIntent
            )?.let {
                NotificationManagerCompat.from(context).notify(notificationId, it)
                return
            }
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_todo)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        NotificationManagerCompat.from(context).notify(notificationId, notification)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notice_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.notice_channel_desc)
        }
        manager.createNotificationChannel(channel)
    }

    private fun pendingIntent(id: String, flags: Int): PendingIntent {
        val intent = Intent(context, NoticeReceiver::class.java).putExtra(EXTRA_ID, id)
        return PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            intent,
            flags or PendingIntent.FLAG_IMMUTABLE
        )
    }
}