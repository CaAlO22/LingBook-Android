package com.lingji.app.domain.dream

import java.time.LocalDate
import kotlin.math.ln
import kotlin.math.exp

/**
 * 习惯分数与证据门槛的确定性规则。
 *
 * 分数只由应用推进：衰减是“越闲置越加速”的二次指数，增强是“证据越多、单次增益越小”的对数曲线。
 */
object HabitPolicy {
    const val DECAY_LAMBDA = 0.0025
    const val ARCHIVE_THRESHOLD = 0.6
    const val MAX_SCORE = 5.0
    const val BIRTH_SCORE = 1.2
    const val TOUCH_GAIN = 0.9
    const val MAX_EVIDENCE = 12
    const val MIN_EVIDENCE_DAYS = 3
    const val BELOW_THRESHOLD_GRACE_DAYS = 3L
    const val REVIVAL_PROTECTION_DAYS = 5L
    const val MAX_WEEKLY_CREATES = 2
    const val ACTIVE_TOP_K = 30
    const val DIARY_WINDOW_DAYS = 12L
    const val RECENT_DIARY_SUMMARY_DAYS = 3

    /** score(t) = score₀ · exp(−λ·t²)。 */
    fun decay(score: Double, idleDays: Long): Double =
        if (idleDays <= 0L) score else score * exp(-DECAY_LAMBDA * idleDays * idleDays)

    /**
     * 在已应用到 appliedDays 的分数上补到 idleDays。
     * 乘数使用 exp(−λ·(idle²−applied²))，避免重复衰减历史天数。
     */
    fun decayStep(score: Double, idleDays: Long, appliedDays: Long): Double {
        if (idleDays <= appliedDays || idleDays <= 0L) return score
        val delta = idleDays * idleDays - appliedDays.coerceAtLeast(0L).let { it * it }
        return score * exp(-DECAY_LAMBDA * delta)
    }

    /** n 是包含本次新证据日的累计 support_days。 */
    fun enhancementDelta(supportDays: Int): Double =
        TOUCH_GAIN / (1.0 + ln(supportDays.coerceAtLeast(1).toDouble()))

    fun enhancedScore(score: Double, supportDays: Int): Double =
        (score + enhancementDelta(supportDays)).coerceAtMost(MAX_SCORE)

    fun shouldArchive(score: Double): Boolean = score < ARCHIVE_THRESHOLD

    fun canCreate(evidenceDates: Collection<String>): Boolean =
        evidenceDates.map(String::trim).filter(String::isNotEmpty).distinct().size >= MIN_EVIDENCE_DAYS

    fun canCreateThisWeek(createdThisWeek: Int): Boolean = createdThisWeek < MAX_WEEKLY_CREATES

    /** touch 只认晚于 last_seen 且不在最近证据窗口中的日记日期。 */
    fun newEvidenceDates(
        lastSeen: String,
        storedEvidence: Collection<String>,
        candidateDates: Collection<String>
    ): List<String> {
        val last = runCatching { LocalDate.parse(lastSeen) }.getOrNull()
        val stored = storedEvidence.map(String::trim).toSet()
        return candidateDates.map(String::trim)
            .filter { it.isNotEmpty() && it !in stored }
            .mapNotNull { text -> runCatching { LocalDate.parse(text) }.getOrNull()?.let { it to text } }
            .filter { (date, _) -> last == null || date > last }
            .map { it.second }
            .distinct()
            .sorted()
    }
}
