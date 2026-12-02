package com.lingji.app.data.dream

import androidx.room.withTransaction
import com.google.gson.Gson
import com.lingji.app.data.db.LingjiDatabase
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.HabitAuditDao
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.db.entities.DiaryEntity
import com.lingji.app.data.db.entities.HabitAuditEntity
import com.lingji.app.data.db.entities.HabitEntity
import com.lingji.app.domain.dream.DreamHabitAction
import com.lingji.app.domain.dream.HabitApplyResult
import com.lingji.app.domain.dream.HabitIdentityCandidate
import com.lingji.app.domain.dream.HabitIdentityGate
import com.lingji.app.domain.dream.HabitLifecycle
import com.lingji.app.domain.dream.HabitLifecycleState
import com.lingji.app.domain.dream.HabitPolicy
import com.lingji.app.domain.dream.HabitProposalError
import com.lingji.app.domain.dream.HabitStatementPolicy
import com.lingji.app.domain.dream.HabitStatementRevision
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 习惯的确定性写入面：证据校验、身份闸门、算分、生命周期与审计。 */
@Singleton
class HabitMaintenance @Inject constructor(
    private val database: LingjiDatabase,
    private val habitDao: HabitDao,
    private val diaryDao: DiaryDao,
    private val habitAuditDao: HabitAuditDao
) {
    private val gson = Gson()

    /** nightly / deep_sleep 共用的习惯提案入口；只允许 create/touch/revise/retire/merge。 */
    suspend fun applyActions(
        actions: List<DreamHabitAction>,
        now: Long = System.currentTimeMillis(),
        actor: String = "dream"
    ): HabitApplyResult {
        if (actions.isEmpty()) return HabitApplyResult(0)
        return database.withTransaction {
            applyActionsInternal(actions, now, actor, userCorrection = false)
        }
    }

    /** 聊天 agent 只能在用户亲口纠正时 revise/retire，不能 create/touch。 */
    suspend fun applyUserCorrection(
        action: DreamHabitAction,
        correctionQuote: String,
        now: Long = System.currentTimeMillis()
    ): HabitApplyResult {
        if (correctionQuote.isBlank()) {
            return HabitApplyResult(0, listOf(HabitProposalError(
                code = "CORRECTION_QUOTE_REQUIRED",
                message = "需要用户亲口纠正的原文",
                suggestion = "先确认用户是在纠正这条习惯，再调用 revise_habit 或 retire_habit"
            )))
        }
        return database.withTransaction {
            applyActionsInternal(
                actions = listOf(action.copy(correctionQuote = correctionQuote)),
                now = now,
                actor = "user",
                userCorrection = true
            )
        }
    }

    /** 每次 dream / deep_sleep 成功后运行；按日期差幂等，归档与复活保护均由纯函数决定。 */
    suspend fun runPostDreamLifecycle(now: Long = System.currentTimeMillis()): Int = database.withTransaction {
        val today = LocalDate.now(ZoneId.systemDefault()).toString()
        var changed = 0
        habitDao.getAllOnce().filter { it.status != "archived" }.forEach { habit ->
            val before = habit
            val state = HabitLifecycle.postDreamLifecycle(before.toLifecycleState(), LocalDate.parse(today))
            val after = before.copy(
                score = state.score,
                status = state.status,
                belowSince = state.belowSince,
                revivedAt = state.revivedAt,
                decayAppliedDays = state.decayAppliedDays,
                lastDecayDate = today,
                updatedAt = now
            )
            val lifecycleChanged = after.score != before.score || after.status != before.status ||
                after.belowSince != before.belowSince || after.revivedAt != before.revivedAt ||
                after.decayAppliedDays != before.decayAppliedDays
            if (!lifecycleChanged) return@forEach
            habitDao.upsert(after)
            audit(
                habitKey = after.key,
                action = if (after.status == "archived") "archive" else "decay",
                actor = "lifecycle",
                before = before,
                after = after,
                evidenceDate = null,
                detail = if (after.status == "archived") "连续低于阈值，留察期满归档" else "按距 last_seen 的天数差补衰减",
                now = now
            )
            changed++
        }
        changed
    }

    /** active 习惯完成一次定向复核后清除标记；archived 保留，直到复活或用户直接修改。 */
    suspend fun clearActiveNeedsRecheck(now: Long = System.currentTimeMillis()): Int = database.withTransaction {
        var changed = 0
        habitDao.getActiveOnce().filter { it.needsRecheck }.forEach { habit ->
            habitDao.upsert(habit.copy(needsRecheck = false, updatedAt = now))
            changed++
        }
        changed
    }

    private suspend fun applyActionsInternal(
        actions: List<DreamHabitAction>,
        now: Long,
        actor: String,
        userCorrection: Boolean
    ): HabitApplyResult {
        val today = LocalDate.now(ZoneId.systemDefault()).toString()
        val habits = habitDao.getAllOnce().associateBy { it.key }.toMutableMap()
        val errors = mutableListOf<HabitProposalError>()
        var applied = 0
        val requestedDates = actions.flatMap { it.evidence }.distinct()
        val existingDiaryDates = if (requestedDates.isEmpty()) emptySet() else {
            diaryDao.getByDates(requestedDates).map { it.date }.toSet()
        }
        val weekStart = LocalDate.now(ZoneId.systemDefault())
            .with(DayOfWeek.MONDAY)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()

        actions.forEach { action ->
            val before = habits[action.key]
            if (userCorrection && action.action !in setOf("revise", "retire")) {
                errors += HabitProposalError(
                    code = "USER_CORRECTION_ACTION_INVALID",
                    message = "聊天 agent 只能修改或退役已有习惯",
                    suggestion = "使用 revise_habit 修改措辞，或 retire_habit 退役；不要新建或加分"
                )
                return@forEach
            }
            if (action.action in setOf("create", "touch") && actor == "user") {
                errors += HabitProposalError(
                    code = "ACTION_NOT_ALLOWED",
                    message = "create/touch 只允许 dream 调用",
                    suggestion = "不要在聊天中创建或强化习惯"
                )
                return@forEach
            }
            if (action.action in setOf("revise", "retire") && userCorrection && action.correctionQuote.isNullOrBlank()) {
                errors += HabitProposalError(
                    code = "CORRECTION_QUOTE_REQUIRED",
                    message = "缺少用户亲口纠正的原文",
                    suggestion = "把用户表达纠正的原句放入 correction_quote"
                )
                return@forEach
            }

            when (action.action) {
                "create" -> {
                    if (before != null) {
                        errors += identityError(action, listOf(before) + similarHabits(action, habits.values))
                        return@forEach
                    }
                    val statement = action.statement?.trim().orEmpty()
                    if (!HabitStatementPolicy.isObservableBehavior(statement)) {
                        errors += HabitProposalError(
                            code = "STATEMENT_NOT_BEHAVIORAL",
                            message = "习惯 statement 必须是可观察的第三人称行为，不能是性格或心理判词",
                            suggestion = "只描述对象、时段和条件，不解释用户是什么样的人"
                        )
                        return@forEach
                    }
                    val evidence = validEvidence(action.evidence, existingDiaryDates)
                    if (!HabitPolicy.canCreate(evidence)) {
                        errors += HabitProposalError(
                            code = "BIRTH_EVIDENCE_REQUIRED",
                            message = "新建习惯至少需要 3 个不同日记日期作为证据",
                            suggestion = "证据不足时保持沉默，不要创建习惯"
                        )
                        return@forEach
                    }
                    val matches = similarHabits(action, habits.values)
                    if (matches.isNotEmpty()) {
                        errors += identityError(action, matches)
                        return@forEach
                    }
                    if (!HabitPolicy.canCreateThisWeek(habitDao.countCreatedSince(weekStart))) {
                        errors += HabitProposalError(
                            code = "WEEKLY_CREATE_LIMIT",
                            message = "本周新建习惯已达到 ${HabitPolicy.MAX_WEEKLY_CREATES} 条上限",
                            suggestion = "优先 touch、revise 或 retire 已有条目；没有可靠新规律就保持沉默"
                        )
                        return@forEach
                    }
                    val dates = evidence.sorted()
                    val created = HabitEntity(
                        key = action.key,
                        statement = statement,
                        triggerJson = gson.toJson(action.trigger),
                        score = HabitPolicy.BIRTH_SCORE,
                        firstSeen = dates.first(),
                        lastSeen = dates.last(),
                        status = "active",
                        evidenceJson = gson.toJson(dates.takeLast(HabitPolicy.MAX_EVIDENCE)),
                        supportDays = dates.size,
                        belowSince = null,
                        revivedAt = null,
                        decayAppliedDays = 0,
                        needsRecheck = false,
                        statementHistoryJson = "[]",
                        createdAt = now,
                        lastDecayDate = today,
                        updatedAt = now
                    )
                    habitDao.upsert(created)
                    habits[created.key] = created
                    audit(created.key, "create", actor, null, created, dates.last(), "通过诞生门槛与身份闸门", now)
                    applied++
                }

                "touch" -> {
                    if (before == null) {
                        errors += HabitProposalError(
                            code = "HABIT_NOT_FOUND",
                            message = "要 touch 的习惯不存在",
                            suggestion = "先查清稳定 key；确实不存在时走 create 提案，不要凭空 touch"
                        )
                        return@forEach
                    }
                    val evidence = validEvidence(action.evidence, existingDiaryDates)
                    val newDates = newEvidenceDates(before, evidence)
                    if (newDates.isEmpty()) {
                        errors += HabitProposalError(
                            code = "NO_NEW_EVIDENCE",
                            message = "touch 必须包含晚于 last_seen 的新日记日期",
                            suggestion = "没有新证据就不要 touch，避免自我强化"
                        )
                        return@forEach
                    }
                    val after = enhance(before, newDates, today, now)
                    habitDao.upsert(after)
                    habits[after.key] = after
                    audit(after.key, "touch", actor, before, after, newDates.last(), "新证据日增强", now)
                    applied++
                }

                "revise" -> {
                    if (before == null) {
                        errors += HabitProposalError(
                            code = "HABIT_NOT_FOUND",
                            message = "要 revise 的习惯不存在",
                            suggestion = "先确认 key；不要用 revise 创建新习惯"
                        )
                        return@forEach
                    }
                    val statement = action.statement?.trim().orEmpty()
                    if (!HabitStatementPolicy.isObservableBehavior(statement)) {
                        errors += HabitProposalError(
                            code = "STATEMENT_NOT_BEHAVIORAL",
                            message = "修订后的 statement 仍必须是可观察的第三人称行为",
                            suggestion = "去掉性格判词，只写行为、对象、时段和条件"
                        )
                        return@forEach
                    }
                    val triggerJson = if (action.trigger.isEmpty()) before.triggerJson else gson.toJson(action.trigger)
                    if (statement == before.statement && triggerJson == before.triggerJson) return@forEach
                    val history = parseStatementHistory(before.statementHistoryJson) + HabitStatementRevision(
                        id = UUID.randomUUID().toString(),
                        statement = before.statement,
                        triggerJson = before.triggerJson,
                        revisedAt = now,
                        actor = actor
                    )
                    val after = before.copy(
                        statement = statement,
                        triggerJson = triggerJson,
                        statementHistoryJson = gson.toJson(history.takeLast(20)),
                        needsRecheck = if (userCorrection) false else before.needsRecheck,
                        updatedAt = now
                    )
                    habitDao.upsert(after)
                    habits[after.key] = after
                    audit(after.key, "revise", actor, before, after, null, action.correctionQuote ?: "修订措辞或触发条件", now)
                    applied++
                }

                "retire" -> {
                    if (before == null) {
                        errors += HabitProposalError(
                            code = "HABIT_NOT_FOUND",
                            message = "要 retire 的习惯不存在",
                            suggestion = "先确认 key；已归档条目无需重复退役"
                        )
                        return@forEach
                    }
                    if (before.status == "archived") return@forEach
                    val after = before.copy(
                        status = "archived",
                        belowSince = before.belowSince ?: today,
                        revivedAt = null,
                        needsRecheck = if (userCorrection) false else before.needsRecheck,
                        updatedAt = now
                    )
                    habitDao.upsert(after)
                    habits[after.key] = after
                    audit(after.key, "retire", actor, before, after, null, action.correctionQuote ?: "用户纠正或深读提案退役", now)
                    applied++
                }

                "merge" -> {
                    val targetKey = action.targetKey.orEmpty()
                    val source = before
                    val target = habits[targetKey]
                    if (source == null || target == null || source.key == target.key) {
                        errors += HabitProposalError(
                            code = "MERGE_TARGET_INVALID",
                            message = "merge 需要两个不同且存在的习惯 key",
                            suggestion = "key 放源条目，target_key 放要保留的条目"
                        )
                        return@forEach
                    }
                    val evidence = validEvidence(action.evidence, existingDiaryDates) + parseEvidence(source.evidenceJson)
                    val newDates = newEvidenceDates(target, evidence)
                    if (newDates.isNotEmpty()) {
                        val touchedTarget = enhance(target, newDates, today, now)
                        habitDao.upsert(touchedTarget)
                        habits[touchedTarget.key] = touchedTarget
                        audit(touchedTarget.key, "merge_touch", actor, target, touchedTarget, newDates.last(), "合并语义同义条目", now)
                    }
                    if (source.status != "archived") {
                        val retiredSource = source.copy(
                            status = "archived",
                            belowSince = source.belowSince ?: today,
                            revivedAt = null,
                            updatedAt = now
                        )
                        habitDao.upsert(retiredSource)
                        habits[retiredSource.key] = retiredSource
                        audit(retiredSource.key, "merge_retire", actor, source, retiredSource, null, "合并到 ${target.key}", now)
                    }
                    applied++
                }
            }
        }
        return HabitApplyResult(applied, errors.distinctBy { it.code to it.message })
    }

    private fun similarHabits(
        action: DreamHabitAction,
        habits: Collection<HabitEntity>
    ): List<HabitEntity> = HabitIdentityGate.findMatches(
        statement = action.statement.orEmpty(),
        proposedKey = action.key,
        candidates = habits.map { HabitIdentityCandidate(it.key, it.statement, it.status) }
    ).filter { it.similarity >= HabitIdentityGate.MATCH_THRESHOLD }
        .map { habits.first { habit -> habit.key == it.candidate.key } }

    private fun identityError(action: DreamHabitAction, candidates: List<HabitEntity>): HabitProposalError {
        val unique = candidates.distinctBy { it.key }.take(5)
        return HabitProposalError(
            code = "IDENTITY_MATCH",
            message = "新建提案与已有习惯身份相似，不能重复创建",
            suggestion = "从 candidates 中选择稳定 key，改用 touch 或 revise；不要新建",
            candidates = unique.map { HabitIdentityCandidate(it.key, it.statement, it.status) }
        )
    }

    private fun validEvidence(evidence: List<String>, existingDiaryDates: Set<String>): List<String> =
        evidence.map(String::trim).filter { it in existingDiaryDates }.distinct().sorted()

    private fun newEvidenceDates(habit: HabitEntity, evidence: List<String>): List<String> =
        HabitPolicy.newEvidenceDates(habit.lastSeen, parseEvidence(habit.evidenceJson), evidence)

    private fun enhance(habit: HabitEntity, newDates: List<String>, today: String, now: Long): HabitEntity {
        var score = habit.score
        var supportDays = maxOf(habit.supportDays, parseEvidence(habit.evidenceJson).distinct().size)
        newDates.forEach { _ ->
            supportDays++
            score = HabitPolicy.enhancedScore(score, supportDays)
        }
        val combined = (parseEvidence(habit.evidenceJson) + newDates).distinct().sorted()
        val revived = habit.status == "archived"
        return habit.copy(
            score = score,
            firstSeen = minOf(habit.firstSeen, newDates.first()),
            lastSeen = maxOf(habit.lastSeen, newDates.last()),
            status = "active",
            evidenceJson = gson.toJson(combined.takeLast(HabitPolicy.MAX_EVIDENCE)),
            supportDays = supportDays,
            belowSince = null,
            revivedAt = if (revived) today else habit.revivedAt,
            decayAppliedDays = 0,
            lastDecayDate = today,
            updatedAt = now
        )
    }

    private fun HabitEntity.toLifecycleState() = HabitLifecycleState(
        key = key,
        score = score,
        status = status,
        lastSeen = lastSeen,
        belowSince = belowSince,
        revivedAt = revivedAt,
        decayAppliedDays = decayAppliedDays
    )

    private fun parseEvidence(json: String?): List<String> = runCatching {
        json?.let { gson.fromJson(it, Array<String>::class.java)?.toList().orEmpty() } ?: emptyList()
    }.getOrDefault(emptyList())

    private fun parseStatementHistory(json: String?): List<HabitStatementRevision> = runCatching {
        json?.let {
            gson.fromJson(it, Array<HabitStatementRevision>::class.java)?.toList().orEmpty()
        } ?: emptyList()
    }.getOrDefault(emptyList())

    private suspend fun audit(
        habitKey: String,
        action: String,
        actor: String,
        before: HabitEntity?,
        after: HabitEntity?,
        evidenceDate: String?,
        detail: String,
        now: Long
    ) {
        habitAuditDao.insert(
            HabitAuditEntity(
                id = UUID.randomUUID().toString(),
                habitKey = habitKey,
                action = action,
                actor = actor,
                beforeScore = before?.score,
                afterScore = after?.score,
                beforeStatus = before?.status,
                afterStatus = after?.status,
                evidenceDate = evidenceDate,
                detail = detail,
                createdAt = now
            )
        )
    }
}
