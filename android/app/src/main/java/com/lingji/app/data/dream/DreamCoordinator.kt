package com.lingji.app.data.dream

import com.google.gson.Gson
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.AgentNoticeDao
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.DreamContentDao
import com.lingji.app.data.db.dao.DreamStateDao
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.dao.MemoryInsertResult
import com.lingji.app.data.db.dao.SayCandidateDao
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.data.db.entities.AgentNoticeEntity
import com.lingji.app.data.db.entities.DiaryEntity
import com.lingji.app.data.db.entities.DreamStateEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import com.lingji.app.data.db.entities.SayCandidateEntity
import com.lingji.app.data.remote.LLMService
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.dream.DailyQuotaSampler
import com.lingji.app.domain.dream.DreamConfirmationGate
import com.lingji.app.domain.dream.DreamDiary
import com.lingji.app.domain.dream.DreamInputBuilder
import com.lingji.app.domain.dream.DreamInputItem
import com.lingji.app.domain.dream.DreamMemoryContext
import com.lingji.app.domain.dream.DreamOutput
import com.lingji.app.domain.dream.DreamOutputParser
import com.lingji.app.domain.dream.DreamPrompt
import com.lingji.app.domain.dream.DreamSayIdea
import com.lingji.app.domain.dream.HabitApplyResult
import com.lingji.app.domain.dream.HabitPolicy
import com.lingji.app.domain.dream.HabitProposalError
import com.lingji.app.domain.dream.HabitProposalException
import com.lingji.app.domain.memory.MemoryPolicy
import com.lingji.app.domain.model.toAISettings
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** dream 的唯一执行入口：先校验模型输出，再在 Room 事务内落库并推进水位线。 */
@Singleton
class DreamCoordinator @Inject constructor(
    private val contentDao: DreamContentDao,
    private val stateDao: DreamStateDao,
    private val candidateDao: SayCandidateDao,
    private val diaryDao: DiaryDao,
    private val habitDao: HabitDao,
    private val habitMaintenance: HabitMaintenance,
    private val memoryDao: AgentMemoryDao,
    private val noticeDao: AgentNoticeDao,
    private val homeChatDao: HomeChatDao,
    private val settingsRepository: SettingsRepository,
    private val llmService: LLMService,
    private val delivery: SayDeliveryCoordinator,
    private val executionGate: DreamExecutionGate
) {
    private val gson = Gson()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    // dream 侧不再准备 HH:mm 格式器：提示词只喂日期，运行钟点进上下文就会被写成日记素材（见 DreamPrompt.user）。

    suspend fun run(reason: String): DreamRunResult = executionGate.execute({ DreamRunResult.Skipped(it) }) {
        runLocked(reason, it)
    }

    private suspend fun runLocked(reason: String, ticket: DreamExecutionGate.Ticket): DreamRunResult {
        val settings = settingsRepository.getSettingsOnce()
        if (!settings.dreamEnabled) return DreamRunResult.Skipped("dream 已关闭")
        // 信息岛：后台整理优先用辅助模型，降低主模型成本；辅助模型不可用时回退主模型
        val dreamSettings = settings.assistantModel?.toAISettings(settings.agentTemperature)
            ?.takeIf { it.apiKey.isNotBlank() && it.baseUrl.isNotBlank() && it.modelName.isNotBlank() }
            ?: settings
        if (dreamSettings.apiKey.isBlank() || dreamSettings.baseUrl.isBlank() || dreamSettings.modelName.isBlank()) {
            return DreamRunResult.Skipped("AI 未配置")
        }

        val now = System.currentTimeMillis()
        val state = stateDao.getOnce() ?: DreamStateEntity(
            id = 1,
            watermark = now,
            lastDreamAt = 0,
            quotaDate = "",
            chatQuota = 0,
            chatUsed = 0,
            lastImportanceAt = 0,
            lastDailyAt = now
        ).also { stateDao.upsert(it) }
        val snapshotAt = now
        val today = dateFormat.format(Date(snapshotAt))
        val alreadyDone = ticket.shared && ticket.progress.dailyDone(today)
        if (reason == REASON_DAILY && alreadyDone) return DreamRunResult.Skipped("今天已完成每日整理")
        val dailyRun = !alreadyDone && (reason == REASON_DAILY ||
            (reason == REASON_CATCHUP && (ticket.progress.dailyPending || !isSameDay(state.lastDailyAt, snapshotAt))))
        val since = if (dailyRun) {
            state.lastDailyAt.takeIf { it > 0 } ?: state.watermark
        } else {
            state.watermark
        }
        val window = ticket.progress.window(dailyRun, since, snapshotAt)
        val latest = contentDao.latestContentAt() ?: 0L
        val hasNewContent = latest > since && latest <= snapshotAt
        val quota = if (state.quotaDate == today) state.chatQuota else DailyQuotaSampler.sample()

        if (!ticket.shared && !hasNewContent && !dailyRun) return DreamRunResult.Skipped("没有新内容")

        val inputItems = loadItems(window.lowerBound, snapshotAt).filter { it.text.isNotBlank() && window.accepts(it) }
        if (inputItems.isEmpty() && !dailyRun) {
            window.advance(null, today)
            ticket.commit {
                stateDao.initializeQuota(today, quota)
                stateDao.complete(snapshotAt, snapshotAt)
            }
            return DreamRunResult.Completed(0, 0, 0, 0)
        }
        val batch = DreamInputBuilder.buildBatch(inputItems)
        if (batch.itemCount == 0 && batch.nextPendingAt != null) {
            return DreamRunResult.Skipped("单条内容超出 dream 输入预算，保留水位线等待后续处理")
        }
        val pendingAt = batch.nextPendingAt
        val nextWatermark = window.advance(pendingAt, today)
        val hasBacklog = pendingAt != null
        val input = batch.input
        // 轻量整理也注入记忆上下文（档案 + 现有可维护记忆），否则模型看不见已记住的信息，
        // 会把同一件事再做成一条「要不要记住」。日记与习惯那几段仍只在每日整理注入。
        val context = if (dailyRun) buildDailyContext(today) else buildMemoryContext()
        val prompt = DreamPrompt.user(
            input = input,
            diaryDate = today,
            quota = quota,
            daily = dailyRun,
            context = context
        )
        ticket.beforeModel()
        val raw = llmService.generate(prompt, dreamSettings, systemPrompt = DreamPrompt.system)
        val output = parseWithOneRepair(ticket, raw, prompt, dreamSettings, dailyRun, today)
        val deliverySettings = settingsRepository.getSettingsOnce()
        if (!deliverySettings.dreamEnabled) return DreamRunResult.Skipped("dream 已关闭")

        val writeResult = try {
            persist(ticket, output, dailyRun, today, quota, nextWatermark, snapshotAt, deliverySettings)
        } catch (identity: HabitProposalException) {
            // 身份闸门拒绝是结构化、可修复的错误；给模型一次改成 touch/revise 的机会。
            val repair = "上一次输出被应用的身份/证据闸门拒绝。请只重新输出完整 JSON 对象，不要解释。\n" +
                "结构化错误：${gson.toJson(identity.errors)}\n" +
                "如果错误包含 candidates，必须复用候选 key 改为 touch 或 revise；不要再次 create。\n\n$prompt"
            ticket.beforeModel()
            val repairedRaw = llmService.generate(repair, dreamSettings, systemPrompt = DreamPrompt.system)
            val repaired = parseWithOneRepair(ticket, repairedRaw, repair, dreamSettings, dailyRun, today)
            persist(ticket, repaired, dailyRun, today, quota, nextWatermark, snapshotAt, deliverySettings)
        }
        writeResult.notices.forEach { delivery.scheduleNotice(it) }
        return DreamRunResult.Completed(
            memories = writeResult.memoryCount,
            memoryMaintained = writeResult.memoryMaintained,
            confirmations = writeResult.confirmCount,
            chatCandidates = writeResult.candidateCount,
            urgent = writeResult.urgentCount,
            habits = writeResult.habitCount,
            hasBacklog = hasBacklog
        )
    }

    private suspend fun persist(
        ticket: DreamExecutionGate.Ticket,
        output: DreamOutput,
        dailyRun: Boolean,
        today: String,
        quota: Int,
        nextWatermark: Long,
        snapshotAt: Long,
        deliverySettings: com.lingji.app.domain.model.AISettings
    ): DreamWriteResult {
        val notices = mutableListOf<AgentNoticeEntity>()
        var memoryCount = 0
        var memoryMaintained = 0
        var confirmCount = 0
        var candidateCount = 0
        var urgentCount = 0
        var habitCount = 0

        ticket.commit {
            // 日记先落库，习惯证据校验才能引用本次生成的今天。
            output.diary?.let { diary -> appendDiary(diary, snapshotAt) }
            if (dailyRun && output.habits.isNotEmpty()) {
                val result = habitMaintenance.applyActions(output.habits, snapshotAt)
                if (result.errors.isNotEmpty()) throw HabitProposalException(result.errors)
                habitCount = result.applied
            }
            // 夜间维护先整理存量，再写入本次新记忆；profile 始终不参与自动删改。
            if (dailyRun) {
                val updatedIds = mutableSetOf<String>()
                output.memoryMaintenance.updates.forEach { update ->
                    val target = memoryDao.getByIdOnce(update.id) ?: return@forEach
                    if (target.category == MemoryPolicy.PROFILE) return@forEach
                    memoryDao.update(update.id, update.content, update.category, snapshotAt)
                    updatedIds += update.id
                    memoryMaintained++
                }
                output.memoryMaintenance.deletes.forEach { delete ->
                    if (delete.id in updatedIds) return@forEach
                    val target = memoryDao.getByIdOnce(delete.id) ?: return@forEach
                    if (target.category == MemoryPolicy.PROFILE) return@forEach
                    memoryDao.deleteById(delete.id)
                    memoryMaintained++
                }
            }
            output.memories.forEach { memory ->
                val entity = AgentMemoryEntity(
                    id = UUID.randomUUID().toString(),
                    content = memory.content,
                    category = memory.category,
                    createdAt = snapshotAt,
                    updatedAt = snapshotAt
                )
                if (memoryDao.insertWithPolicy(entity, MemoryPolicy.LIMITS) is MemoryInsertResult.Inserted) {
                    memoryCount++
                }
            }
            // 维护可能把 event 改成 fact，跨类别移动后再按各自上限收口。
            if (dailyRun) {
                MemoryPolicy.MAINTAINABLE.forEach { category ->
                    MemoryPolicy.LIMITS[category]?.let { memoryDao.trimToLimit(category, it) }
                }
            }
            // 提示词已要求「档案里有的不要再问」，但模型仍会照问，所以落库前再拦一道：
            // 与 agent_memories 全文（含本轮刚写入的）做二字组重合比较，命中即丢弃；
            // 冷却窗口内问过的同一件事也不再问第二遍；单次最多 5 条。
            val confirmations = DreamConfirmationGate.gate(
                questions = output.confirmations,
                knownMemories = memoryDao.getAllOnce().map { it.content },
                recentQuestions = contentDao.confirmContentsSince(
                    since = snapshotAt - DreamConfirmationGate.COOLDOWN_MS,
                    limit = DreamConfirmationGate.HISTORY_LIMIT
                )
            )
            confirmations.forEach { question ->
                // 待确认问句是灵记主动发问，不是用户设的提醒：单独用 CONFIRM 落库，
                // 与 NoticeExecutionService 的定时提醒（NOTICE）在界面上区分开。
                val key = "confirm:$today:${hash(question)}"
                if (appendMessage("system", question, "CONFIRM", "SYSTEM", key, snapshotAt)) confirmCount++
            }
            if (deliverySettings.chatSayEnabled && quota > 0) {
                output.chatCandidates.forEach { idea ->
                    if (candidateDao.getByEventKey(idea.eventKey) == null &&
                        candidateDao.insertIgnore(idea.toCandidate(snapshotAt, "POOL", null)) > 0
                    ) candidateCount++
                }
            }
            if (deliverySettings.urgentSayEnabled) {
                output.urgent.forEach { idea ->
                    if (candidateDao.getByEventKey(idea.eventKey) != null) return@forEach
                    val noticeId = idea.eventKey
                    val notice = AgentNoticeEntity(
                        id = noticeId,
                        target = "user",
                        content = idea.content,
                        triggerAt = snapshotAt,
                        status = "pending",
                        result = null,
                        createdAt = snapshotAt,
                        updatedAt = snapshotAt
                    )
                    candidateDao.insertIgnore(
                        idea.toCandidate(snapshotAt, "SCHEDULED", noticeId).copy(id = noticeId)
                    )
                    noticeDao.insert(notice)
                    notices += notice
                    urgentCount++
                }
            }
            habitMaintenance.runPostDreamLifecycle(snapshotAt)
            if (dailyRun) {
                habitMaintenance.clearActiveNeedsRecheck(snapshotAt)
            }
            stateDao.initializeQuota(today, quota)
            // 只推进到本批次完整覆盖的位置；预算留下的内容下一轮继续。
            if (dailyRun) stateDao.completeDaily(nextWatermark, snapshotAt, nextWatermark)
            else stateDao.complete(nextWatermark, snapshotAt)
        }
        return DreamWriteResult(memoryCount, memoryMaintained, confirmCount, candidateCount, urgentCount, habitCount, notices)
    }

    private suspend fun parseWithOneRepair(
        ticket: DreamExecutionGate.Ticket,
        raw: String,
        prompt: String,
        settings: com.lingji.app.domain.model.AISettings,
        daily: Boolean,
        diaryDate: String
    ): DreamOutput {
        fun validate(output: DreamOutput): DreamOutput {
            if (daily && output.diary == null) throw IllegalArgumentException("每日整理必须返回 diary")
            if (daily && output.diary?.date != diaryDate) {
                throw IllegalArgumentException("diary.date 必须等于本次日记归属日期")
            }
            return output
        }
        return try {
            validate(DreamOutputParser.parse(raw))
        } catch (first: Exception) {
            val repair = "上一次输出无法解析或未满足约束：${first.message}\n" +
                "请只重新输出完整 JSON 对象，不要解释。每日模式必须有 diary，date 必须为 $diaryDate。\n\n$prompt"
            ticket.beforeModel()
            val repaired = llmService.generate(repair, settings, systemPrompt = DreamPrompt.system)
            validate(DreamOutputParser.parse(repaired))
        }
    }

    private suspend fun buildDailyContext(today: String): String = buildString {
        val sinceDate = LocalDate.parse(today).minusDays(HabitPolicy.DIARY_WINDOW_DAYS - 1).toString()
        append("【过去 12 天日记全文】\n")
        val diaries = diaryDao.getSinceDate(sinceDate)
        append(diaries.joinToString("\n") { diary ->
            "- [${diary.date}] ${diary.body}${if (diary.summary.isNotBlank()) " 摘要：${diary.summary}" else ""}"
        }.ifBlank { "（暂无）" }).append('\n')

        val recheckHabits = habitDao.getActiveNeedingRecheck()
        if (recheckHabits.isNotEmpty()) {
            val dates = recheckHabits.flatMap { habit ->
                runCatching {
                    gson.fromJson(habit.evidenceJson, Array<String>::class.java)?.toList().orEmpty()
                }.getOrDefault(emptyList())
            }.distinct()
            val editedDiaries = if (dates.isEmpty()) emptyList() else diaryDao.getByDates(dates)
            append("\n【编辑事件驱动的定点复核日记】\n")
            append(editedDiaries.joinToString("\n") { "- [${it.date}] ${it.body}" }.ifBlank { "（暂无）" })
            append("\n涉及习惯：")
            append(recheckHabits.joinToString("、") { "[${it.key}] ${it.statement}" })
            append('\n')
        }

        append("\n【现有 active habits top-30】\n")
        val habits = habitDao.getActiveTop(HabitPolicy.ACTIVE_TOP_K)
        append(habits.joinToString("\n") { habit ->
            "- [${habit.key}] score=${"%.2f".format(habit.score)}；support_days=${habit.supportDays}；last_seen=${habit.lastSeen}；${habit.statement}；触发=${habit.triggerJson}"
        }.ifBlank { "（暂无）" })

        append("\n\n").append(buildMemoryContext())
    }

    /**
     * 记忆上下文 = 只读档案 + 现有可维护记忆。
     * 每日整理与轻量整理共用：这是 dream 唯一能看见「自己已经记住了什么」的途径，
     * 缺了它，模型会照着新素材把早已确认过的信息再问一遍。
     */
    private suspend fun buildMemoryContext(): String {
        val profiles = memoryDao.getByCategoryOnce(MemoryPolicy.PROFILE).map { it.toContextLine() }
        val maintainable = memoryDao.getAllOnce()
            .filter { it.category in MemoryPolicy.MAINTAINABLE }
            .map { it.toContextLine() }
        return DreamMemoryContext.render(profiles, maintainable)
    }

    private fun AgentMemoryEntity.toContextLine() = DreamMemoryContext.Line(
        id = id,
        category = category,
        createdOn = dateFormat.format(Date(createdAt)),
        content = content
    )

    private suspend fun appendDiary(diary: DreamDiary, now: Long) {
        val existing = diaryDao.getByDate(diary.date)
        if (existing == null) {
            diaryDao.upsert(
                DiaryEntity(
                    // 日期是跨设备唯一键；确定性 id 避免两台设备为同一天生成不同主键。
                    id = "diary:${diary.date}",
                    date = diary.date,
                    body = diary.body,
                    summary = diary.summary,
                    createdAt = now,
                    updatedAt = now
                )
            )
        } else if (existing.summaryStale) {
            // 用户正文永远不被 agent 覆盖；只重生成失效摘要。
            diaryDao.regenerateSummary(existing.id, diary.summary, now)
        }
    }

    private fun isSameDay(first: Long, second: Long) =
        dateFormat.format(Date(first)) == dateFormat.format(Date(second))

    private suspend fun loadItems(since: Long, snapshotAt: Long): List<DreamInputItem> = buildList {
        contentDao.subjectsSince(since, snapshotAt).forEach {
            add(DreamInputItem("笔记", it.id, it.updatedAt, it.text, "subjects"))
        }
        contentDao.pagesSince(since, snapshotAt).forEach {
            add(DreamInputItem("笔记", it.id, it.updatedAt, it.text, "notebook_pages"))
        }
        contentDao.fragmentsSince(since, snapshotAt).forEach {
            add(DreamInputItem("碎片", it.id, it.updatedAt, it.text, "fragments"))
        }
        contentDao.homeFragmentsSince(since, snapshotAt).forEach {
            add(DreamInputItem("碎片", it.id, it.updatedAt, it.text))
        }
        contentDao.todosSince(since, snapshotAt).forEach {
            // 完成时刻写进正文，dream 才知道这件事是「什么时候被勾掉的」
            add(
                DreamInputItem(
                    "待办",
                    it.id,
                    it.updatedAt,
                    DreamInputBuilder.todoText(it.text, it.isDone, it.completedAt),
                    "todo_items"
                )
            )
        }
        contentDao.messagesSince(since, snapshotAt).forEach {
            add(DreamInputItem("对话", it.id, it.updatedAt, it.text, "home_messages"))
        }
        contentDao.workflowsSince(since, snapshotAt).forEach {
            add(DreamInputItem("工作流", it.id, it.updatedAt, it.text, "agent_workflows"))
        }
        contentDao.workflowRunsSince(since, snapshotAt).forEach {
            add(DreamInputItem("工作流运行", it.id, it.updatedAt, it.text))
        }
        contentDao.workflowMessagesSince(since, snapshotAt).forEach {
            add(DreamInputItem("工作流运行", it.id, it.updatedAt, it.text))
        }
    }

    private suspend fun appendMessage(
        role: String,
        content: String,
        type: String,
        level: String,
        eventKey: String,
        now: Long
    ): Boolean = homeChatDao.appendProactiveMessage(
        message = HomeMessageEntity(
            id = UUID.randomUUID().toString(),
            conversation_id = HomeChatDao.proactiveConversationId(now),
            role = role,
            content = content,
            tool_calls_json = null,
            timestamp = now,
            updatedAt = now,
            proactive_type = type,
            proactive_level = level,
            event_key = eventKey,
            read_at = 0
        ),
        title = HomeChatDao.proactiveConversationTitle(now)
    )

    private fun DreamSayIdea.toCandidate(now: Long, status: String, noticeId: String?) = SayCandidateEntity(
        id = eventKey,
        content = content,
        level = eventKey.substringBefore(':'),
        eventKey = eventKey,
        score = score,
        createdAt = now,
        expiresAt = now + CANDIDATE_TTL_MS,
        deliverAt = deliverAt,
        status = status,
        noticeId = noticeId,
        blockedDay = null,
        updatedAt = now
    )

    private fun hash(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray())
        .take(10)
        .joinToString("") { "%02x".format(it) }

    private data class DreamWriteResult(
        val memoryCount: Int,
        val memoryMaintained: Int,
        val confirmCount: Int,
        val candidateCount: Int,
        val urgentCount: Int,
        val habitCount: Int,
        val notices: List<AgentNoticeEntity>
    )

    companion object {
        const val REASON_DAILY = "daily"
        const val REASON_DEBOUNCE = "debounce"
        const val REASON_IMPORTANCE = "importance"
        const val REASON_CATCHUP = "catchup"
        const val REASON_DEEP_SLEEP = "deep_sleep"
        private const val CANDIDATE_TTL_MS = 24L * 60 * 60 * 1000
    }
}

sealed interface DreamRunResult {
    data class Skipped(val reason: String) : DreamRunResult
    data class Completed(
        val memories: Int,
        val confirmations: Int,
        val chatCandidates: Int,
        val urgent: Int,
        @Deprecated("episode 层已废除，保留字段兼容旧调用方")
        val episodes: Int = 0,
        val habits: Int = 0,
        val hasBacklog: Boolean = false,
        val memoryMaintained: Int = 0
    ) : DreamRunResult
}
