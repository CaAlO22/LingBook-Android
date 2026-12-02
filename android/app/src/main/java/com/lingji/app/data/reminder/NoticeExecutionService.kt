package com.lingji.app.data.reminder

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lingji.app.R
import com.lingji.app.data.db.dao.AgentNoticeDao
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.entities.AgentNoticeEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import com.lingji.app.data.dream.DeepSleepCoordinator
import com.lingji.app.data.dream.DeepSleepRunResult
import com.lingji.app.data.dream.DreamCoordinator
import com.lingji.app.data.dream.DreamRunResult
import com.lingji.app.data.dream.DreamScheduler
import com.lingji.app.data.remote.HomeAgentService
import com.lingji.app.data.repository.SettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/**
 * self 通知的即时执行轨：精确闹钟触发后由系统临时拉起，跑一轮 agent loop，
 * 结果写入当天的主动会话并通知用户。执行失败/超时回写状态；
 * 被系统取消则回退 pending，交给下次打开应用时的保底轨。
 */
@AndroidEntryPoint
class NoticeExecutionService : Service() {

    @Inject lateinit var noticeDao: AgentNoticeDao
    @Inject lateinit var homeChatDao: HomeChatDao
    @Inject lateinit var homeAgentService: HomeAgentService
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var scheduler: NoticeScheduler
    @Inject lateinit var dreamCoordinator: DreamCoordinator
    @Inject lateinit var deepSleepCoordinator: DeepSleepCoordinator
    @Inject lateinit var dreamScheduler: DreamScheduler

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = AtomicInteger(0)

    companion object {
        private const val TAG = "AgentNoticeExec"
        private const val EXEC_CHANNEL_ID = "agent_notice_execution"
        private const val EXEC_NOTIFICATION_ID = 0x0CE
        private const val EXEC_TIMEOUT_MS = 150_000L
        private const val DREAM_TIMEOUT_MS = 8 * 60_000L

        fun start(context: Context, noticeId: String) {
            val intent = Intent(context, NoticeExecutionService::class.java)
                .putExtra(NoticeScheduler.EXTRA_ID, noticeId)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(NoticeScheduler.EXTRA_ID)
        if (id == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        activeJobs.incrementAndGet()
        scope.launch {
            try {
                val timeout = if (id.startsWith("dream:")) DREAM_TIMEOUT_MS else EXEC_TIMEOUT_MS
                withTimeout(timeout) { execute(id) }
            } catch (e: TimeoutCancellationException) {
                withContext(NonCancellable) {
                    if (id.startsWith("dream:")) revertToPending(id) else fail(id, "执行超时")
                }
            } catch (e: CancellationException) {
                // 协程已取消，Room 挂起操作必须在 NonCancellable 中才能落库，
                // 否则通知会永久停在 running，保底轨也不会再捡起它
                withContext(NonCancellable) { revertToPending(id) }
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "execute failed", t)
                fail(id, t.message ?: "未知错误")
            } finally {
                if (activeJobs.decrementAndGet() == 0) {
                    ServiceCompat.stopForeground(this@NoticeExecutionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelfResult(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    // 系统强停时取消执行，运行中的任务回退 pending 等保底轨
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun execute(id: String) {
        val notice = noticeDao.getByIdOnce(id) ?: return
        if (notice.status != "running") return
        if (id.startsWith("dream:")) {
            executeDream(id)
            return
        }
        val settings = settingsRepository.getSettingsOnce()
        if (settings.apiKey.isBlank() || settings.baseUrl.isBlank() || settings.modelName.isBlank()) {
            fail(id, "AI 未配置，无法执行定时任务")
            return
        }
        val createdAt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(notice.createdAt))
        val question = "【定时自我提醒】你在 $createdAt 给自己设定了一条提醒，现在到期了。" +
            "提醒内容：${notice.content}\n" +
            "请现在处理这件事：需要工具就用工具完成，然后用一两句话向用户汇报结果。" +
            "如果提醒内容只是让用户知道某件事，直接生成要告诉用户的话。"
        var answer: String? = null
        var error: String? = null
        homeAgentService.runHomeAgentLoop(
            question = question,
            priorMessages = emptyList(),
            onToken = {},
            onComplete = { answer = it },
            onError = { error = it }
        )
        val err = error
        if (err != null) {
            fail(id, err)
            return
        }
        val result = answer.orEmpty().ifBlank { "（无输出）" }
        val conversationId = persistToInbox(notice, result)
        noticeDao.updateStatus(id, "done", result, System.currentTimeMillis())
        scheduler.notifyResult(getString(R.string.notice_self_done_title), result.take(120), conversationId)
    }

    private suspend fun executeDream(id: String) {
        if (id == DreamScheduler.DEEP_SLEEP_ID) {
            val result = deepSleepCoordinator.run()
            val summary = when (result) {
                is DeepSleepRunResult.Skipped -> result.reason
                is DeepSleepRunResult.Completed ->
                    "deep_sleep 完成：习惯提案 ${result.habits}，档案线索 ${result.profileClues}，印象 ${result.impressions}"
            }
            noticeDao.completeRunning(id, "done", summary, System.currentTimeMillis())
            dreamScheduler.onDreamFinished(
                reason = DreamCoordinator.REASON_DEEP_SLEEP,
                completed = result is DeepSleepRunResult.Completed
            )
            return
        }
        val reason = when (id) {
            DreamScheduler.DAILY_ID -> DreamCoordinator.REASON_DAILY
            DreamScheduler.IMPORTANCE_ID -> DreamCoordinator.REASON_IMPORTANCE
            DreamScheduler.CATCHUP_ID -> DreamCoordinator.REASON_CATCHUP
            else -> DreamCoordinator.REASON_DEBOUNCE
        }
        val result = dreamCoordinator.run(reason)
        val summary = when (result) {
            is DreamRunResult.Skipped -> result.reason
            is DreamRunResult.Completed ->
                "整理完成：记忆 ${result.memories}（维护 ${result.memoryMaintained}），习惯 ${result.habits}，" +
                    "确认问题 ${result.confirmations}，闲聊候选 ${result.chatCandidates}，紧急 ${result.urgent}" +
                    if (result.hasBacklog) "，仍有待处理内容" else ""
        }
        noticeDao.completeRunning(id, "done", summary, System.currentTimeMillis())
        dreamScheduler.onDreamFinished(
            reason = reason,
            hasBacklog = result is DreamRunResult.Completed && result.hasBacklog,
            completed = result is DreamRunResult.Completed
        )
    }

    private suspend fun fail(id: String, reason: String) {
        val notice = noticeDao.getByIdOnce(id)
        noticeDao.updateStatus(id, "failed", reason, System.currentTimeMillis())
        val conversationId = HomeChatDao.proactiveConversationId(System.currentTimeMillis())
        if (notice != null) {
            appendInboxMessage(
                conversationId = conversationId,
                role = "system",
                content = "⏰ 定时提醒「${notice.content}」执行失败：$reason",
                eventKey = "notice:$id:failed:${reason.hashCode()}"
            )
        }
        if (!id.startsWith("dream:")) {
            scheduler.notifyResult(getString(R.string.notice_self_failed_title), reason, conversationId)
        }
    }

    private suspend fun revertToPending(id: String) {
        val notice = noticeDao.getByIdOnce(id) ?: return
        if (notice.status == "running") {
            noticeDao.updateStatus(id, "pending", null, System.currentTimeMillis())
        }
    }

    private suspend fun persistToInbox(notice: AgentNoticeEntity, answer: String): String {
        val conversationId = HomeChatDao.proactiveConversationId(System.currentTimeMillis())
        appendInboxMessage(
            conversationId = conversationId,
            role = "system",
            content = "⏰ 定时提醒到期：${notice.content}",
            eventKey = "notice:${notice.id}:due"
        )
        appendInboxMessage(
            conversationId = conversationId,
            role = "assistant",
            content = answer,
            eventKey = "notice:${notice.id}:answer"
        )
        return conversationId
    }

    private suspend fun appendInboxMessage(conversationId: String, role: String, content: String, eventKey: String) {
        val now = System.currentTimeMillis()
        homeChatDao.appendProactiveMessage(
            message = HomeMessageEntity(
                id = UUID.randomUUID().toString(),
                conversation_id = conversationId,
                role = role,
                content = content,
                tool_calls_json = null,
                timestamp = now,
                updatedAt = now,
                proactive_type = "NOTICE",
                proactive_level = "SYSTEM",
                event_key = eventKey,
                read_at = 0
            ),
            title = HomeChatDao.proactiveConversationTitle(now)
        )
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager?.getNotificationChannel(EXEC_CHANNEL_ID) == null) {
                manager?.createNotificationChannel(
                    NotificationChannel(
                        EXEC_CHANNEL_ID,
                        getString(R.string.notice_exec_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply { description = getString(R.string.notice_exec_channel_desc) }
                )
            }
        }
        val notification = NotificationCompat.Builder(this, EXEC_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_todo)
            .setContentTitle(getString(R.string.notice_exec_running))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, EXEC_NOTIFICATION_ID, notification, type)
    }
}