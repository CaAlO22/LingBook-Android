package com.lingji.app.data.dream

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.room.withTransaction
import com.lingji.app.data.db.LingjiDatabase
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.AgentNoticeDao
import com.lingji.app.data.db.dao.DreamStateDao
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.dao.SayCandidateDao
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.data.db.entities.AgentNoticeEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import com.lingji.app.data.db.entities.SayCandidateEntity
import com.lingji.app.data.reminder.NoticeScheduler
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.dream.ChatFreshnessPolicy
import com.lingji.app.domain.dream.DndPolicy
import com.lingji.app.domain.memory.MemoryPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 闲聊/紧急候选的投递状态机。所有额度判断、免打扰检查都发生在模型调用之前。 */
@Singleton
class SayDeliveryCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: LingjiDatabase,
    private val candidateDao: SayCandidateDao,
    private val stateDao: DreamStateDao,
    private val noticeDao: AgentNoticeDao,
    private val homeChatDao: HomeChatDao,
    private val memoryDao: AgentMemoryDao,
    private val settingsRepository: SettingsRepository,
    private val executionGate: DreamExecutionGate,
    private val scheduler: NoticeScheduler
) {
    private val mutex = Mutex()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    fun scheduleNotice(notice: AgentNoticeEntity) = scheduler.schedule(notice)

    // 外部副作用只能在租约提交成功后发生。队列与日期格式器都受 mutex 保护。
    private val effects = mutableListOf<suspend () -> Unit>()

    private suspend fun coordinated(block: suspend () -> Unit) = mutex.withLock {
        effects.clear()
        try {
            executionGate.execute({ Unit }) { ticket ->
                ticket.commit { block() }
                effects.forEach { it() }
            }
        } finally {
            effects.clear()
        }
    }

    private fun scheduleAfterCommit(notice: AgentNoticeEntity) {
        effects.add { scheduler.schedule(notice) }
    }

    /** 失去执行权的旧闹钟也在这里消费，绝不降级为普通 user 通知。 */
    suspend fun handleAlarm(id: String): Boolean {
        if (id != CHAT_NOTICE_ID && !id.startsWith(RETRY_PREFIX) &&
            !id.startsWith(MIDNIGHT_PREFIX) && !id.startsWith(URGENT_PREFIX)) return false
        coordinated {
            val notice = noticeDao.getByIdOnce(id) ?: return@coordinated
            if (notice.status != "pending" || notice.triggerAt > System.currentTimeMillis()) return@coordinated
            when {
                id == CHAT_NOTICE_ID -> handleChat(notice)
                id.startsWith(RETRY_PREFIX) -> handleRetry(id.removePrefix(RETRY_PREFIX), notice)
                id.startsWith(MIDNIGHT_PREFIX) -> handleMidnight(id.removePrefix(MIDNIGHT_PREFIX), notice)
                else -> handleUrgent(notice)
            }
        }
        return true
    }

    suspend fun scheduleNextChat(now: Long = System.currentTimeMillis()) = coordinated {
        scheduleNextChatLocked(now)
    }

    suspend fun onDndMayHaveChanged(now: Long = System.currentTimeMillis()) = coordinated {
        candidateDao.expire(now, now)
        resumeBlocked(now)
        scheduleNextChatLocked(now)
    }

    suspend fun reconcileSettings(now: Long = System.currentTimeMillis()) = coordinated {
        candidateDao.expire(now, now)
        val settings = settingsRepository.getSettingsOnce()
        if (!settings.dreamEnabled || !settings.chatSayEnabled) disableChatCandidates(now)
        if (!settings.dreamEnabled || !settings.urgentSayEnabled) {
            candidateDao.getAllOnce()
                .filter { it.level == "urgent" && it.status == "SCHEDULED" }
                .forEach { voidAndCancel(it, now) }
        }
        resumeBlocked(now)
        scheduleNextChatLocked(now)
        // 接管后在新设备上恢复仍有效的投递闹钟。
        noticeDao.getPendingOnce().filter {
            it.id.startsWith("say:") || it.id.startsWith("urgent:")
        }.forEach { scheduleAfterCommit(it) }
    }

    suspend fun markNotUrgent(eventKey: String, content: String) {
        val text = "用户认为这条主动消息不够紧急，今后类似内容应降低级别或不说：${content.take(300)}"
        if (memoryDao.getAllOnce().none { it.content == text }) {
            val now = System.currentTimeMillis()
            memoryDao.insertWithPolicy(
                AgentMemoryEntity(UUID.randomUUID().toString(), text, "preference", now, now),
                MemoryPolicy.LIMITS
            )
        }
        candidateDao.getByEventKey(eventKey)?.let { candidateDao.voidCandidate(it.id, System.currentTimeMillis()) }
    }

    private suspend fun handleChat(notice: AgentNoticeEntity) {
        val now = System.currentTimeMillis()
        val settings = settingsRepository.getSettingsOnce()
        if (!settings.dreamEnabled || !settings.chatSayEnabled) {
            noticeDao.updateStatus(notice.id, "done", "闲聊已关闭", now)
            disableChatCandidates(now)
            return
        }
        val pool = candidateDao.getAllOnce()
            .filter { it.level == "chat" && it.status == "POOL" && it.deliverAt <= now && it.expiresAt > now }
        // 投递前时效闸门：闹钟被 Doze / ROM 后台清理压到几小时后，池里躺着的还是按旧时刻写的口吻
        // （凌晨 1 点的「还在熬」被早上 9 点半推出去）。迟到的直接作废，绝不照发旧文案。
        val (stale, fresh) = pool.partition { ChatFreshnessPolicy.isStale(it.deliverAt, now) }
        stale.forEach { voidAndCancel(it, now) }
        val candidate = fresh
            .maxWithOrNull(compareBy<SayCandidateEntity> { it.score }.thenBy { it.createdAt })
        if (candidate == null) {
            noticeDao.updateStatus(
                notice.id, "done",
                if (stale.isEmpty()) "没有到期候选"
                else "候选迟到作废（比计划发言时刻晚 ${
                    ChatFreshnessPolicy.lateness(stale.minOf { it.deliverAt }, now) / 60_000
                } 分钟）",
                now
            )
            scheduleNextChatLocked(now)
            return
        }
        if (isDndActive(settings, now)) {
            val today = dateFormat.format(Date(now))
            // 在 BLOCKED 时预留额度，确保 0 点前关闭免打扰后，随机延迟跨午夜仍可按额投递。
            if (stateDao.consumeChatQuota(today) != 1) {
                voidAndCancel(candidate, now)
                noticeDao.updateStatus(notice.id, "done", "今日闲聊额度已用完", now)
                scheduleNextChatLocked(now)
                return
            }
            blockCandidate(candidate, now)
            noticeDao.updateStatus(notice.id, "done", "免打扰中，等待关闭", now)
            return
        }
        val conversationId = deliverChat(candidate, now)
        if (conversationId != null) effects.add { scheduler.notifyProactive(urgent = false, text = candidate.content, conversationId = conversationId) }
        noticeDao.updateStatus(notice.id, "done", if (conversationId != null) null else "消息已存在", now)
        scheduleNextChatLocked(now)
    }

    private suspend fun blockCandidate(candidate: SayCandidateEntity, now: Long) {
        val retryAt = now + DndPolicy.randomDelayMillis()
        val retryId = "$RETRY_PREFIX${candidate.id}"
        val midnightId = "$MIDNIGHT_PREFIX${candidate.id}"
        candidateDao.updateState(
            id = candidate.id,
            status = "BLOCKED",
            noticeId = retryId,
            // 保留模型请求的发言时刻作为时效锚点；重试时刻只写在 notice.triggerAt 里。
            // 早先把 retryAt 覆盖进 deliverAt，会让迟到多少永远算不出来。
            deliverAt = candidate.deliverAt,
            blockedDay = dateFormat.format(Date(now)),
            updatedAt = now
        )
        noticeDao.insert(
            AgentNoticeEntity(
                id = retryId,
                target = "user",
                content = candidate.content,
                triggerAt = retryAt,
                status = "pending",
                result = null,
                createdAt = now,
                updatedAt = now
            )
        )
        noticeDao.insert(
            AgentNoticeEntity(
                id = midnightId,
                target = "user",
                content = candidate.content,
                triggerAt = DndPolicy.nextMidnight(now),
                status = "pending",
                result = null,
                createdAt = now,
                updatedAt = now
            )
        )
        scheduleAfterCommit(noticeDao.getByIdOnce(retryId)!!)
        scheduleAfterCommit(noticeDao.getByIdOnce(midnightId)!!)
    }

    private suspend fun handleRetry(candidateId: String, notice: AgentNoticeEntity) {
        val now = System.currentTimeMillis()
        val candidate = candidateDao.getById(candidateId)
        if (candidate == null || candidate.status != "RETRY_WAIT") {
            noticeDao.updateStatus(notice.id, "done", "候选已失效", now)
            return
        }
        val settings = settingsRepository.getSettingsOnce()
        // 重试闹钟同样会被 Doze 压后：闹钟落在免打扰结束之后、但已比计划发言时刻晚很多时，
        // 这条按旧时刻写的口吻就作废（voidAndCancel 里会把 BLOCKED 时预占的额度还回去）。
        val stale = ChatFreshnessPolicy.isStale(candidate.deliverAt, now)
        if (!settings.dreamEnabled || !settings.chatSayEnabled || isDndActive(settings, now) ||
            candidate.expiresAt <= now || stale
        ) {
            voidAndCancel(candidate, now)
        } else {
            // 额度已在 BLOCKED 时预留；这里只负责最终投递。
            val conversationId = appendProactive(candidate, "CHAT", "CHAT", now)
            candidateDao.updateState(
                candidate.id, "SENT", notice.id, now, candidate.blockedDay, now
            )
            if (conversationId != null) effects.add { scheduler.notifyProactive(urgent = false, text = candidate.content, conversationId = conversationId) }
        }
        noticeDao.updateStatus(
            notice.id, "done",
            if (stale) "重试迟到作废（比计划发言时刻晚 ${ChatFreshnessPolicy.lateness(candidate.deliverAt, now) / 60_000} 分钟）"
            else null,
            now
        )
        scheduleNextChatLocked(now)
    }

    private suspend fun handleMidnight(candidateId: String, notice: AgentNoticeEntity) {
        val now = System.currentTimeMillis()
        val candidate = candidateDao.getById(candidateId)
        if (candidate != null && candidate.status == "BLOCKED") {
            val settings = settingsRepository.getSettingsOnce()
            if (isDndActive(settings, now)) {
                voidAndCancel(candidate, now)
            } else {
                resumeBlocked(now)
            }
        }
        noticeDao.updateStatus(notice.id, "done", null, now)
    }

    private suspend fun handleUrgent(notice: AgentNoticeEntity) {
        val now = System.currentTimeMillis()
        val settings = settingsRepository.getSettingsOnce()
        val candidate = candidateDao.getById(notice.id)
        val lateMinutes = candidate?.takeIf {
            ChatFreshnessPolicy.isStale(it.deliverAt, now, ChatFreshnessPolicy.URGENT_GRACE_MS)
        }?.let { ChatFreshnessPolicy.lateness(it.deliverAt, now) / 60_000 }
        if (!settings.dreamEnabled || !settings.urgentSayEnabled || candidate == null ||
            candidate.status != "SCHEDULED" || candidate.expiresAt <= now || lateMinutes != null
        ) {
            if (candidate != null && candidate.status in ACTIVE_STATUSES) voidAndCancel(candidate, now)
            noticeDao.updateStatus(
                notice.id, "done",
                if (lateMinutes != null) "紧急消息迟到作废（比计划时刻晚 $lateMinutes 分钟）"
                else "紧急消息已关闭或过期",
                now
            )
            return
        }
        val conversationId = appendProactive(candidate, "URGENT", "URGENT", now)
        candidateDao.updateState(candidate.id, "SENT", notice.id, now, null, now)
        noticeDao.updateStatus(notice.id, "done", null, now)
        // 紧急不受免打扰与闲聊额度限制，但仍受系统通知权限约束。
        if (conversationId != null) effects.add { scheduler.notifyProactive(urgent = true, text = candidate.content, conversationId = conversationId) }
    }

    private suspend fun deliverChat(candidate: SayCandidateEntity, now: Long): String? = database.withTransaction {
        val existing = homeChatDao.getMessageByEventKey(candidate.eventKey)
        if (existing != null) {
            candidateDao.updateState(candidate.id, "SENT", CHAT_NOTICE_ID, now, null, now)
            return@withTransaction null
        }
        if (stateDao.consumeChatQuota(dateFormat.format(Date(now))) != 1) {
            candidateDao.voidCandidate(candidate.id, now)
            return@withTransaction null
        }
        val conversationId = appendProactive(candidate, "CHAT", "CHAT", now)
        candidateDao.updateState(candidate.id, "SENT", CHAT_NOTICE_ID, now, null, now)
        conversationId
    }

    private suspend fun appendProactive(candidate: SayCandidateEntity, type: String, level: String, now: Long): String? {
        val conversationId = HomeChatDao.proactiveConversationId(now)
        val inserted = homeChatDao.appendProactiveMessage(
            message = HomeMessageEntity(
                id = "proactive:${candidate.eventKey}",
                conversation_id = conversationId,
                role = "assistant",
                content = candidate.content,
                tool_calls_json = null,
                timestamp = now,
                updatedAt = now,
                proactive_type = type,
                proactive_level = level,
                event_key = candidate.eventKey,
                read_at = 0
            ),
            title = HomeChatDao.proactiveConversationTitle(now)
        )
        return if (inserted) conversationId else null
    }

    private suspend fun resumeBlocked(now: Long) {
        val settings = settingsRepository.getSettingsOnce()
        val dndActive = !settings.dreamEnabled || isDndActive(settings, now)
        candidateDao.getAllOnce().filter { it.status == "BLOCKED" }.forEach { candidate ->
            when {
                candidate.expiresAt <= now -> voidAndCancel(candidate, now)
                // 免打扰结束（或应用回到前台）时早已错过发言时刻：不补发旧口吻，直接作废并归还额度
                ChatFreshnessPolicy.isStale(candidate.deliverAt, now) -> voidAndCancel(candidate, now)
                !settings.dreamEnabled -> voidAndCancel(candidate, now)
                dndActive -> Unit
                else -> {
                    val retryAt = now + DndPolicy.randomDelayMillis()
                    val retryId = "$RETRY_PREFIX${candidate.id}"
                    // deliverAt 保持模型请求的发言时刻，重试时刻只进 notice.triggerAt
                    candidateDao.updateState(
                        candidate.id, "RETRY_WAIT", retryId, candidate.deliverAt, candidate.blockedDay, now
                    )
                    val retry = AgentNoticeEntity(
                        id = retryId,
                        target = "user",
                        content = candidate.content,
                        triggerAt = retryAt,
                        status = "pending",
                        result = null,
                        createdAt = now,
                        updatedAt = now
                    )
                    noticeDao.insert(retry)
                    scheduleAfterCommit(retry)
                }
            }
        }
    }

    private suspend fun scheduleNextChatLocked(now: Long) {
        // scheduleNextChat 会再次加锁；这里直接复用其纯调度部分，避免可重入 Mutex 死锁。
        candidateDao.expire(now, now)
        val settings = settingsRepository.getSettingsOnce()
        if (!settings.dreamEnabled || !settings.chatSayEnabled) {
            disableChatCandidates(now)
            return
        }
        val state = stateDao.getOnce()
        val today = dateFormat.format(Date(now))
        if (state == null || state.quotaDate != today || state.chatUsed >= state.chatQuota) {
            // 额度是当日上限，不用候选池把额度留到明天。
            // BLOCKED / RETRY_WAIT 已在被拦时预留额度，必须保留到最终投递或午夜作废。
            candidateDao.getAllOnce()
                .filter { it.level == "chat" && it.status in UNRESERVED_STATUSES }
                .forEach { voidAndCancel(it, now) }
            return
        }
        val next = candidateDao.getAllOnce()
            .filter { it.level == "chat" && it.status == "POOL" && it.expiresAt > now }
            .minWithOrNull(compareBy<SayCandidateEntity> { it.deliverAt }.thenByDescending { it.score })
            ?: return
        val existing = noticeDao.getByIdOnce(CHAT_NOTICE_ID)
        if (existing?.status == "pending" && existing.triggerAt <= next.deliverAt) return
        val notice = AgentNoticeEntity(
            id = CHAT_NOTICE_ID,
            target = "user",
            content = "从闲聊候选池选择当前最合适的一条",
            triggerAt = next.deliverAt.coerceAtLeast(now),
            status = "pending",
            result = null,
            createdAt = now,
            updatedAt = now
        )
        noticeDao.insert(notice)
        effects.add { scheduler.cancel(CHAT_NOTICE_ID) }
        scheduleAfterCommit(notice)
    }

    private suspend fun disableChatCandidates(now: Long) {
        candidateDao.getAllOnce()
            .filter { it.level == "chat" && it.status in ACTIVE_STATUSES }
            .forEach { voidAndCancel(it, now) }
        noticeDao.getByIdOnce(CHAT_NOTICE_ID)?.let {
            effects.add { scheduler.cancel(it.id) }
            if (it.status == "pending") noticeDao.updateStatus(it.id, "cancelled", "闲聊已关闭", now)
        }
    }

    private suspend fun voidAndCancel(candidate: SayCandidateEntity, now: Long) {
        candidate.noticeId?.let { noticeId ->
            if (noticeId != CHAT_NOTICE_ID) {
                effects.add { scheduler.cancel(noticeId) }
                noticeDao.updateStatus(noticeId, "cancelled", "候选已作废", now)
            }
        }
        candidate.id.let { id ->
            effects.add { scheduler.cancel("$MIDNIGHT_PREFIX$id") }
            noticeDao.updateStatus("$MIDNIGHT_PREFIX$id", "cancelled", "候选已作废", now)
        }
        // blockedDay 只在 BLOCKED（免打扰拦截）时写入，等价于「这条候选已预占了当日闲聊额度」。
        // 作废成功才归还，避免迟到丢弃把用户当天唯一的闲聊机会白白吃掉；voidCandidate 带状态守卫，
        // 重复作废影响 0 行，因此不会二次退还。
        val voided = candidateDao.voidCandidate(candidate.id, now)
        if (voided == 1) candidate.blockedDay?.let { stateDao.releaseChatQuota(it) }
    }

    private fun isDndActive(settings: com.lingji.app.domain.model.AISettings, now: Long): Boolean {
        val calendar = Calendar.getInstance().apply { timeInMillis = now }
        val minutes = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        val appDnd = DndPolicy.isAppDndActive(
            minutes, settings.dndStartMinutes, settings.dndEndMinutes, settings.dndEnabled, settings.dndMode
        )
        if (appDnd) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val filter = manager?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL
            if (DndPolicy.isSystemDnd(filter)) return true
        }
        return false
    }

    companion object {
        const val CHAT_NOTICE_ID = "say:chat"
        const val URGENT_PREFIX = "urgent:"
        private const val RETRY_PREFIX = "say:retry:"
        private const val MIDNIGHT_PREFIX = "say:midnight:"
        private val ACTIVE_STATUSES = setOf("POOL", "SCHEDULED", "BLOCKED", "RETRY_WAIT")
        private val UNRESERVED_STATUSES = setOf("POOL", "SCHEDULED")
    }
}
