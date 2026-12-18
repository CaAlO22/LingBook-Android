package com.lingji.app.data.dream

import com.google.gson.Gson
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.DreamStateDao
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.db.dao.ImpressionDao
import com.lingji.app.data.db.dao.ProfileClueDao
import com.lingji.app.data.db.entities.DreamStateEntity
import com.lingji.app.data.db.entities.HabitEntity
import com.lingji.app.data.db.entities.ImpressionEntity
import com.lingji.app.data.db.entities.ProfileClueEntity
import com.lingji.app.data.remote.LLMService
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.dream.DreamOutput
import com.lingji.app.domain.dream.DreamOutputParser
import com.lingji.app.domain.dream.DreamPrompt
import com.lingji.app.domain.dream.HabitIdentityCandidate
import com.lingji.app.domain.dream.HabitIdentityGate
import com.lingji.app.domain.dream.HabitPolicy
import com.lingji.app.domain.dream.HabitProposalError
import com.lingji.app.domain.dream.HabitProposalException
import com.lingji.app.domain.dream.ImpressionPolicy
import com.lingji.app.domain.model.toAISettings
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** weekly deep_sleep：12 天日记深读，产出习惯、档案线索与隔离印象三类提案。 */
@Singleton
class DeepSleepCoordinator @Inject constructor(
    private val stateDao: DreamStateDao,
    private val diaryDao: DiaryDao,
    private val habitDao: HabitDao,
    private val habitMaintenance: HabitMaintenance,
    private val impressionDao: ImpressionDao,
    private val profileClueDao: ProfileClueDao,
    private val settingsRepository: SettingsRepository,
    private val llmService: LLMService,
    private val executionGate: DreamExecutionGate
) {
    private val gson = Gson()

    suspend fun run(now: Long = System.currentTimeMillis()): DeepSleepRunResult =
        executionGate.execute({ DeepSleepRunResult.Skipped(it) }) { runLocked(now, it) }

    private suspend fun runLocked(now: Long, ticket: DreamExecutionGate.Ticket): DeepSleepRunResult {
        val settings = settingsRepository.getSettingsOnce()
        if (!settings.dreamEnabled) return DeepSleepRunResult.Skipped("dream 已关闭")
        // 信息岛：后台整理优先用辅助模型，降低主模型成本；辅助模型不可用时回退主模型
        val dreamSettings = settings.assistantModel?.toAISettings(settings.agentTemperature)
            ?.takeIf { it.apiKey.isNotBlank() && it.baseUrl.isNotBlank() && it.modelName.isNotBlank() }
            ?: settings
        if (dreamSettings.apiKey.isBlank() || dreamSettings.baseUrl.isBlank() || dreamSettings.modelName.isBlank()) {
            return DeepSleepRunResult.Skipped("AI 未配置")
        }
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
        if (state.lastDeepSleepAt > 0 && now - state.lastDeepSleepAt < DEEP_SLEEP_INTERVAL_MS) {
            return DeepSleepRunResult.Skipped("本周已运行 deep_sleep")
        }

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val diaries = diaryDao.getSinceDate(today.minusDays(HabitPolicy.DIARY_WINDOW_DAYS - 1).toString())
        val activeHabits = habitDao.getActiveTop(HabitPolicy.ACTIVE_TOP_K)
        val mergeCandidates = buildMergeCandidates(activeHabits)
        val prompt = DreamPrompt.deepSleepUser(
            runDate = today.toString(),
            diaries = diaries.joinToString("\n") { "- [${it.date}] ${it.body}" },
            activeHabits = activeHabits.joinToString("\n") {
                "- [${it.key}] score=${"%.2f".format(it.score)}；last_seen=${it.lastSeen}；${it.statement}；触发=${it.triggerJson}"
            },
            mergeCandidates = mergeCandidates
        )
        ticket.beforeModel()
        val raw = llmService.generate(prompt, dreamSettings, systemPrompt = DreamPrompt.deepSleepSystem)
        val output = parseWithOneRepair(ticket, raw, prompt, dreamSettings)
        val validDiaryDates = diaries.map { it.date }.toSet()
        val weekKey = today.with(DayOfWeek.MONDAY).toString()

        val result = try {
            persist(ticket, output, validDiaryDates, weekKey, now)
        } catch (identity: HabitProposalException) {
            val repair = "上一次 deep_sleep 输出被应用闸门拒绝。请只重新输出完整 JSON 对象，不要解释。\n" +
                "结构化错误：${gson.toJson(identity.errors)}\n" +
                "有 candidates 时必须复用候选 key 改为 touch/revise；证据不足就删除该提案。\n\n$prompt"
            ticket.beforeModel()
            val repairedRaw = llmService.generate(repair, dreamSettings, systemPrompt = DreamPrompt.deepSleepSystem)
            val repaired = parseWithOneRepair(ticket, repairedRaw, repair, dreamSettings)
            persist(ticket, repaired, validDiaryDates, weekKey, now)
        }
        return DeepSleepRunResult.Completed(result.habits, result.profileClues, result.impressions)
    }

    private suspend fun persist(
        ticket: DreamExecutionGate.Ticket,
        output: DreamOutput,
        validDiaryDates: Set<String>,
        weekKey: String,
        now: Long
    ): DeepSleepWriteResult = ticket.commit {
        val habitResult = if (output.habits.isNotEmpty()) {
            habitMaintenance.applyActions(output.habits, now).also {
                if (it.errors.isNotEmpty()) throw HabitProposalException(it.errors)
            }
        } else null
        var clueCount = 0
        output.profileClues.forEach { clue ->
            val evidence = clue.evidence.filter { it in validDiaryDates }.distinct()
            if (evidence.isEmpty() || profileClueDao.countPendingByContent(clue.content) > 0) return@forEach
            profileClueDao.upsert(
                ProfileClueEntity(
                    id = UUID.randomUUID().toString(),
                    content = clue.content,
                    evidenceJson = gson.toJson(evidence),
                    status = "PENDING",
                    createdAt = now,
                    updatedAt = now
                )
            )
            clueCount++
        }
        var impressionCount = 0
        if (impressionDao.countForWeek(weekKey) == 0 && impressionDao.countSince(now - DEEP_SLEEP_INTERVAL_MS) == 0) {
            output.impressions.firstOrNull()?.let { impression ->
                val evidence = impression.evidence.filter { it in validDiaryDates }.distinct()
                if (ImpressionPolicy.isValid(impression.text, evidence)) {
                    impressionDao.upsert(
                        ImpressionEntity(
                            id = UUID.randomUUID().toString(),
                            text = impression.text,
                            evidenceJson = gson.toJson(evidence),
                            weekKey = weekKey,
                            createdAt = now,
                            updatedAt = now
                        )
                    )
                    impressionCount++
                }
            }
        }
        habitMaintenance.runPostDreamLifecycle(now)
        stateDao.updateDeepSleepAt(now)
        DeepSleepWriteResult(
            habits = habitResult?.applied ?: 0,
            profileClues = clueCount,
            impressions = impressionCount
        )
    }

    private fun buildMergeCandidates(habits: List<HabitEntity>): String {
        val pairs = mutableListOf<Pair<HabitEntity, HabitEntity>>()
        habits.forEachIndexed { index, first ->
            habits.drop(index + 1).forEach { second ->
                val matches = HabitIdentityGate.findMatches(
                    statement = first.statement,
                    proposedKey = first.key,
                    candidates = listOf(HabitIdentityCandidate(second.key, second.statement, second.status))
                )
                if (matches.any { it.similarity >= HabitIdentityGate.MATCH_THRESHOLD }) pairs += first to second
            }
        }
        return pairs.take(5).joinToString("\n") { (first, second) ->
            "- [${first.key}] ${first.statement}  ↔  [${second.key}] ${second.statement}"
        }
    }

    private suspend fun parseWithOneRepair(
        ticket: DreamExecutionGate.Ticket,
        raw: String,
        prompt: String,
        settings: com.lingji.app.domain.model.AISettings
    ): DreamOutput = try {
        DreamOutputParser.parse(raw)
    } catch (first: Exception) {
        val repair = "上一次 deep_sleep 输出无法解析：${first.message}\n" +
            "请只重新输出完整 JSON 对象，不要解释。没有可靠发现时输出空数组。\n\n$prompt"
        ticket.beforeModel()
        DreamOutputParser.parse(llmService.generate(repair, settings, systemPrompt = DreamPrompt.deepSleepSystem))
    }

    private data class DeepSleepWriteResult(val habits: Int, val profileClues: Int, val impressions: Int)

    companion object {
        private const val DEEP_SLEEP_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
    }
}

sealed interface DeepSleepRunResult {
    data class Skipped(val reason: String) : DeepSleepRunResult
    data class Completed(val habits: Int, val profileClues: Int, val impressions: Int) : DeepSleepRunResult
}
