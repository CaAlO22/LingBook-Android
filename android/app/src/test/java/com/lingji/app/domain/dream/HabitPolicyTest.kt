package com.lingji.app.domain.dream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp
import kotlin.math.ln

class HabitPolicyTest {

    @Test
    fun decay_usesQuadraticExponentAndIsNeutralWithoutIdleDays() {
        assertEquals(2.0, HabitPolicy.decay(2.0, 0), 0.000001)
        assertEquals(2.0 * exp(-0.0025 * 10 * 10), HabitPolicy.decay(2.0, 10), 0.000001)
        assertTrue(HabitPolicy.decay(2.0, 10) < HabitPolicy.decay(2.0, 5))
        assertEquals(5.0 * exp(-0.0025 * 7 * 7), HabitPolicy.decay(5.0, 7), 0.000001)
    }

    @Test
    fun decayStep_appliesOnlyUnappliedDateDelta() {
        val first = HabitPolicy.decayStep(5.0, idleDays = 14, appliedDays = 0)
        val second = HabitPolicy.decayStep(first, idleDays = 28, appliedDays = 14)
        assertEquals(5.0 * exp(-0.0025 * 28 * 28), second, 0.000001)
        assertEquals(second, HabitPolicy.decayStep(second, 28, 28), 0.000001)
    }

    @Test
    fun touch_gainUsesLogarithmicSupportAndNeverExceedsCap() {
        assertEquals(0.9, HabitPolicy.enhancementDelta(1), 0.000001)
        assertEquals(0.9 / (1.0 + ln(5.0)), HabitPolicy.enhancementDelta(5), 0.000001)
        assertTrue(HabitPolicy.enhancementDelta(1) > HabitPolicy.enhancementDelta(10))
        assertEquals(5.0, HabitPolicy.enhancedScore(4.9, 30), 0.000001)
    }

    @Test
    fun birth_requiresThreeDistinctEvidenceDays() {
        assertFalse(HabitPolicy.canCreate(listOf("2026-11-01", "2026-11-01")))
        assertFalse(HabitPolicy.canCreate(listOf("2026-11-01", "2026-11-02")))
        assertTrue(HabitPolicy.canCreate(listOf("2026-11-01", "2026-11-02", "2026-11-03")))
    }

    @Test
    fun touch_requiresNewEvidenceDayAndWeeklyCreateLimitIsHard() {
        assertEquals(
            listOf("2026-11-30"),
            HabitPolicy.newEvidenceDates(
                lastSeen = "2026-11-29",
                storedEvidence = listOf("2026-11-29"),
                candidateDates = listOf("2026-11-28", "2026-11-29", "2026-11-30", "2026-11-30")
            )
        )
        assertTrue(HabitPolicy.newEvidenceDates("2026-11-29", listOf("2026-11-29"), listOf("2026-11-29")).isEmpty())
        assertTrue(HabitPolicy.canCreateThisWeek(1))
        assertFalse(HabitPolicy.canCreateThisWeek(2))
    }

    @Test
    fun archiveThreshold_isStrict() {
        assertFalse(HabitPolicy.shouldArchive(0.6))
        assertTrue(HabitPolicy.shouldArchive(0.599))
    }
}
