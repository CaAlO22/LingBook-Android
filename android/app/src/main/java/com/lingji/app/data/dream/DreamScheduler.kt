package com.lingji.app.data.dream

import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.AgentNoticeDao
import com.lingji.app.data.db.dao.DreamContentDao
import com.lingji.app.data.db.dao.DreamStateDao
import com.lingji.app.data.db.entities.AgentNoticeEntity
import com.lingji.app.data.reminder.NoticeScheduler
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.dream.ImportanceMatcher
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** 四层触发：停笔防抖、重要性插队、每日 04:30、打开补算。 */
@Singleton
class DreamScheduler @Inject constructor(
    private val noticeDao: AgentNoticeDao,
    private val stateDao: DreamStateDao,
    private val contentDao: DreamContentDao,
    private val settingsRepository: SettingsRepository,
    private val scheduler: NoticeScheduler,
    private val delivery: SayDeliveryCoordinator
) {
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    private var restoredEpoch = -1L

    /** 没有新本地写入也能接手离线期间积压的任务。续期不能不断推迟停笔闹钟。 */
    suspend fun onLeaseSync(lease: JsonObject) {
        val epoch = lease["epoch"].asLong
        val now = System.currentTimeMillis()
        val takeover = restoredEpoch != epoch
        if (takeover) {
            delivery.reconcileSettings(now)
            restoredEpoch = epoch
        }
        val calendar = Calendar.getInstance().apply { timeInMillis = now }
        val afterAnchor = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE) >= 270
        val dates = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        val today = dates.format(Date(now))
        val daily = lease["dailyDate"]?.asString.orEmpty().ifEmpty {
            // 升级当天沿用已有的本机进度，避免只因开启同步就重跑今日任务。
            stateDao.getOnce()?.lastDailyAt?.takeIf { it > 0 }?.let { dates.format(Date(it)) }.orEmpty()
        }
        if (lease["dailyPending"]?.asBoolean == true || (afterAnchor && daily.isNotEmpty() && daily < today)) {
            putNotice(DAILY_ID, "补算同步设备尚未完成的每日整理", now)
        } else if (lease["pending"]?.asBoolean == true &&
            noticeDao.getByIdOnce(DEBOUNCE_ID)?.status !in setOf("pending", "running")) {
            val delay = settingsRepository.getSettingsOnce().dreamDebounceMinutes.coerceIn(5, 180) * 60_000L
            putNotice(DEBOUNCE_ID, "整理同步收到的内容", now + delay)
        }
        val lastDeep = lease["lastDeepSleepAt"]?.asLong ?: 0
        if (lastDeep > 0 && now - lastDeep >= DEEP_SLEEP_INTERVAL_MS) {
            putNotice(DEEP_SLEEP_ID, "补跑同步设备错过的每周深读", now)
        }
    }

    suspend fun onAppOpened(now: Long = System.currentTimeMillis()) {
        val settings = settingsRepository.getSettingsOnce()
        if (!settings.dreamEnabled) return
        ensureDaily(now)
        ensureWeekly(now)
        val state = stateDao.getOnce() ?: return
        val today = dateFormat.format(Date(now))
        val needsDailyCatchup = state.lastDailyAt <= 0 ||
            dateFormat.format(Date(state.lastDailyAt)) != today
        val needsDeepSleepCatchup = state.lastDeepSleepAt > 0 &&
            now - state.lastDeepSleepAt >= DEEP_SLEEP_INTERVAL_MS
        val debounceMs = settings.dreamDebounceMinutes.coerceIn(5, 180) * 60_000L
        val latest = contentDao.latestContentAt() ?: 0L
        if (needsDailyCatchup) {
            putNotice(CATCHUP_ID, "补算打开应用前积累的内容与每日整理", now)
        } else if (latest > state.watermark && now - state.lastDreamAt >= debounceMs) {
            putNotice(CATCHUP_ID, "补算打开应用前积累的内容", now)
        }
        if (needsDeepSleepCatchup) {
            putNotice(DEEP_SLEEP_ID, "补跑错过的每周 deep_sleep 深读", now)
        }
        delivery.onDndMayHaveChanged(now)
    }

    suspend fun onContentChanged(now: Long = System.currentTimeMillis()) {
        val settings = settingsRepository.getSettingsOnce()
        if (!settings.dreamEnabled) return
        val state = stateDao.getOnce() ?: return
        val latest = contentDao.latestContentAt() ?: 0L
        if (latest <= state.watermark) return
        putNotice(
            id = DEBOUNCE_ID,
            content = "整理最近停止记录后积累的内容",
            triggerAt = now + settings.dreamDebounceMinutes.coerceIn(5, 180) * 60_000L
        )
        if (now - state.lastImportanceAt < IMPORTANCE_INTERVAL_MS) return
        val texts = recentTexts(state.watermark)
        if (texts.any(ImportanceMatcher::isImportant)) {
            stateDao.updateImportanceAt(now)
            putNotice(IMPORTANCE_ID, "重要性模板命中，提前整理新内容", now)
        }
    }

    suspend fun onDreamFinished(
        reason: String,
        hasBacklog: Boolean = false,
        completed: Boolean = false,
        now: Long = System.currentTimeMillis()
    ) {
        if (completed) {
            val state = stateDao.getOnce()
            val latest = contentDao.latestContentAt() ?: 0L
            val hasNewDuringRun = state != null && latest > state.watermark
            if (hasBacklog) {
                val id = if (reason == DreamCoordinator.REASON_DAILY || reason == DreamCoordinator.REASON_CATCHUP) {
                    CATCHUP_ID
                } else {
                    DEBOUNCE_ID
                }
                putNotice(id, "继续处理上批未完成的 dream 内容", now)
            } else if (hasNewDuringRun) {
                if (reason == DreamCoordinator.REASON_DAILY || reason == DreamCoordinator.REASON_CATCHUP) {
                    putNotice(CATCHUP_ID, "整理调用期间产生的新内容", now)
                } else {
                    val settings = settingsRepository.getSettingsOnce()
                    val delay = settings.dreamDebounceMinutes.coerceIn(5, 180) * 60_000L
                    putNotice(DEBOUNCE_ID, "整理调用期间产生的新内容", now + delay)
                }
            }
        }
        if (reason == DreamCoordinator.REASON_DAILY) ensureDaily(now)
        ensureWeekly(now)
        if (completed) delivery.scheduleNextChat(now)
    }

    suspend fun restore(now: Long = System.currentTimeMillis()) {
        val settings = settingsRepository.getSettingsOnce()
        if (!settings.dreamEnabled) {
            disable(now)
            return
        }
        scheduler.restoreAll()
        ensureDaily(now)
        ensureWeekly(now)
        delivery.reconcileSettings(now)
    }

    suspend fun reconcileSettings(now: Long = System.currentTimeMillis()) {
        val settings = settingsRepository.getSettingsOnce()
        if (!settings.dreamEnabled) disable(now) else {
            ensureDaily(now)
            ensureWeekly(now)
        }
        delivery.reconcileSettings(now)
    }

    private suspend fun ensureDaily(now: Long) {
        val next = nextDailyAnchor(now)
        val existing = noticeDao.getByIdOnce(DAILY_ID)
        if (existing?.status == "running") return
        if (existing?.status == "pending" && existing.triggerAt == next) {
            // 每次进程启动都重排一次，修复 ROM 清理进程后 AlarmManager 丢失的问题。
            scheduler.schedule(existing)
            return
        }
        putNotice(DAILY_ID, "每日 04:30 深度整理：记忆、习惯与必写日记", next)
    }

    private suspend fun ensureWeekly(now: Long) {
        val next = nextWeeklyAnchor(now)
        val existing = noticeDao.getByIdOnce(DEEP_SLEEP_ID)
        if (existing?.status == "running") return
        if (existing?.status == "pending" && existing.triggerAt == next) {
            scheduler.schedule(existing)
            return
        }
        putNotice(DEEP_SLEEP_ID, "每周 deep_sleep：12 天日记深读与三类提案", next)
    }

    private suspend fun disable(now: Long) {
        listOf(DAILY_ID, DEEP_SLEEP_ID, DEBOUNCE_ID, IMPORTANCE_ID, CATCHUP_ID).forEach { id ->
            scheduler.cancel(id)
            val notice = noticeDao.getByIdOnce(id)
            if (notice?.status == "pending") noticeDao.updateStatus(id, "cancelled", "dream 已关闭", now)
        }
    }

    private suspend fun putNotice(id: String, content: String, triggerAt: Long) {
        val now = System.currentTimeMillis()
        val existing = noticeDao.getByIdOnce(id)
        // 不覆盖正在执行的 dream；旧任务完成后由 onDreamFinished 决定是否补排剩余内容。
        if (existing?.status == "running") return
        val notice = AgentNoticeEntity(
            id = id,
            target = "self",
            content = content,
            triggerAt = triggerAt,
            status = "pending",
            result = null,
            createdAt = now,
            updatedAt = now
        )
        noticeDao.insert(notice)
        scheduler.cancel(id)
        scheduler.schedule(notice)
    }

    private suspend fun recentTexts(since: Long): List<String> = buildList {
        addAll(contentDao.recentSubjectText(since).map { it.text })
        addAll(contentDao.recentPageText(since).map { it.text })
        addAll(contentDao.recentFragmentText(since).map { it.text })
        addAll(contentDao.recentTodoText(since).map { it.text })
        addAll(contentDao.recentMessageText(since).map { it.text })
    }

    private fun nextDailyAnchor(now: Long): Long = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 4)
        set(Calendar.MINUTE, 30)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= now) add(Calendar.DAY_OF_YEAR, 1)
    }.timeInMillis

    private fun nextWeeklyAnchor(now: Long): Long = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.DAY_OF_WEEK, Calendar.SUNDAY)
        set(Calendar.HOUR_OF_DAY, 4)
        set(Calendar.MINUTE, 30)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= now) add(Calendar.WEEK_OF_YEAR, 1)
    }.timeInMillis

    companion object {
        const val DAILY_ID = "dream:daily"
        const val DEEP_SLEEP_ID = "dream:deep_sleep"
        const val DEBOUNCE_ID = "dream:debounce"
        const val IMPORTANCE_ID = "dream:importance"
        const val CATCHUP_ID = "dream:catchup"
        private const val IMPORTANCE_INTERVAL_MS = 60L * 60 * 1000
        private const val DEEP_SLEEP_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
    }
}
