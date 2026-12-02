package com.lingji.app.domain.dream

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** 生命周期纯函数所需的最小习惯快照；不依赖 Room 或 Android。 */
data class HabitLifecycleState(
    val key: String,
    val score: Double,
    val status: String,
    val lastSeen: String,
    val belowSince: String? = null,
    val revivedAt: String? = null,
    val decayAppliedDays: Int = 0
)

/**
 * 每次 nightly/deep_sleep 成功后调用。按日期差幂等，同日重复 dream 不会再次衰减或累计留察。
 *
 * 优先级严格遵循定稿：归档冻结 → 5 天复活保护 → 正常衰减/跌破阈值 → 低于阈值冻结并留察。
 */
object HabitLifecycle {
    fun postDreamLifecycle(habit: HabitLifecycleState, today: LocalDate): HabitLifecycleState {
        if (habit.status == "archived") return habit

        habit.revivedAt?.let { revivedText ->
            val revived = runCatching { LocalDate.parse(revivedText) }.getOrNull()
            if (revived != null && ChronoUnit.DAYS.between(revived, today) < HabitPolicy.REVIVAL_PROTECTION_DAYS) {
                return habit
            }
        }

        if (habit.score >= HabitPolicy.ARCHIVE_THRESHOLD) {
            val lastSeen = runCatching { LocalDate.parse(habit.lastSeen) }.getOrNull() ?: today
            val idleDays = ChronoUnit.DAYS.between(lastSeen, today).coerceAtLeast(0L).toInt()
            val appliedDays = habit.decayAppliedDays.coerceAtLeast(0)
            val score = if (idleDays > appliedDays) {
                HabitPolicy.decayStep(habit.score, idleDays.toLong(), appliedDays.toLong())
            } else {
                habit.score
            }
            val belowSince = if (score < HabitPolicy.ARCHIVE_THRESHOLD) {
                habit.belowSince ?: today.toString()
            } else {
                null
            }
            return habit.copy(
                score = score,
                belowSince = belowSince,
                decayAppliedDays = maxOf(appliedDays, idleDays)
            )
        }

        val belowSince = habit.belowSince ?: today.toString()
        val belowDate = runCatching { LocalDate.parse(belowSince) }.getOrNull() ?: today
        val graceDays = ChronoUnit.DAYS.between(belowDate, today)
        val archived = graceDays >= HabitPolicy.BELOW_THRESHOLD_GRACE_DAYS
        return habit.copy(
            status = if (archived) "archived" else habit.status,
            belowSince = belowSince
        )
    }
}
