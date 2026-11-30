package com.lingji.app.domain.dream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class HabitLifecycleTest {

    @Test
    fun lifecycle_frequencyTrajectoriesMatchDesign() {
        val everyOtherDay = simulate(intervalDays = 2, days = 40)
        val weekly = simulate(intervalDays = 7, days = 40)
        val monthly = simulate(intervalDays = 30, days = 29)

        assertEquals("active", everyOtherDay.status)
        assertEquals("active", weekly.status)
        assertTrue(everyOtherDay.score > weekly.score)
        assertTrue(weekly.score > HabitPolicy.ARCHIVE_THRESHOLD)
        assertEquals("archived", monthly.status)
    }

    @Test
    fun lifecycle_freezesBelowThresholdThenArchivesAfterThreeDays() {
        val start = LocalDate.of(2026, 11, 1)
        var state = state(score = 0.5, lastSeen = start)
        state = HabitLifecycle.postDreamLifecycle(state, start)
        assertEquals("active", state.status)
        assertEquals(start.toString(), state.belowSince)
        val frozenScore = state.score

        state = HabitLifecycle.postDreamLifecycle(state, start.plusDays(1))
        state = HabitLifecycle.postDreamLifecycle(state, start.plusDays(2))
        assertEquals("active", state.status)
        assertEquals(frozenScore, state.score, 0.000001)

        state = HabitLifecycle.postDreamLifecycle(state, start.plusDays(3))
        assertEquals("archived", state.status)
        assertEquals(frozenScore, state.score, 0.000001)
    }

    @Test
    fun lifecycle_delayedDreamAppliesMissingDecayAndSameDayIsIdempotent() {
        val start = LocalDate.of(2026, 11, 1)
        var state = state(score = 5.0, lastSeen = start)
        state = HabitLifecycle.postDreamLifecycle(state, start.plusDays(14))
        assertEquals(5.0 * kotlin.math.exp(-0.0025 * 14 * 14), state.score, 0.000001)
        assertEquals(14, state.decayAppliedDays)

        val sameDay = HabitLifecycle.postDreamLifecycle(state, start.plusDays(14))
        assertEquals(state, sameDay)

        state = HabitLifecycle.postDreamLifecycle(state, start.plusDays(28))
        assertEquals(5.0 * kotlin.math.exp(-0.0025 * 28 * 28), state.score, 0.000001)
        assertEquals(28, state.decayAppliedDays)
    }

    @Test
    fun lifecycle_revivalProtectionPreventsDecayForFiveDays() {
        val start = LocalDate.of(2026, 11, 1)
        val revivedAt = start.plusDays(10)
        var state = state(score = 1.0, lastSeen = start).copy(
            status = "active",
            revivedAt = revivedAt.toString(),
            belowSince = null
        )
        val protected = HabitLifecycle.postDreamLifecycle(state, revivedAt.plusDays(4))
        assertEquals(state, protected)

        state = HabitLifecycle.postDreamLifecycle(state, revivedAt.plusDays(5))
        assertTrue(state.score < protected.score)
        assertEquals(revivedAt.plusDays(5).toString(), state.belowSince)
    }

    @Test
    fun lifecycle_archivedIsFrozen() {
        val start = LocalDate.of(2026, 11, 1)
        val archived = state(score = 0.2, lastSeen = start).copy(status = "archived")
        assertEquals(archived, HabitLifecycle.postDreamLifecycle(archived, start.plusDays(30)))
    }

    @Test
    fun identityGate_blocksSynonymsAndIncludesArchivedCandidates() {
        val candidates = listOf(
            HabitIdentityCandidate("drink.cafe", "用户工作日下午常去咖啡店喝咖啡", "archived"),
            HabitIdentityCandidate("read.book", "用户晚上常在沙发看书", "active")
        )
        val matches = HabitIdentityGate.findMatches(
            statement = "用户工作日下午常去咖啡馆喝咖啡",
            proposedKey = "drink.coffee",
            candidates = candidates
        )
        assertTrue(HabitIdentityGate.hasBlockingMatch(matches))
        assertEquals("drink.cafe", matches.first().candidate.key)
        assertEquals("archived", matches.first().candidate.status)
    }

    @Test
    fun identityGate_returnsAtMostFiveCandidates() {
        val candidates = (1..10).map {
            HabitIdentityCandidate("work.report.$it", "用户工作日下午常写报告 $it", "active")
        }
        val matches = HabitIdentityGate.findMatches("用户工作日下午常写报告", "work.report", candidates)
        assertTrue(matches.size <= 5)
    }

    @Test
    fun policies_rejectPersonalityJudgmentsAndUnanchoredImpressions() {
        assertFalse(HabitStatementPolicy.isObservableBehavior("用户是一个很自律的人"))
        assertTrue(HabitStatementPolicy.isObservableBehavior("用户工作日下午常在书桌前写报告"))
        assertFalse(ImpressionPolicy.isValid("用户很懒", listOf("2026-11-30")))
        assertFalse(ImpressionPolicy.isValid("我注意到用户最近很累", emptyList()))
        assertTrue(ImpressionPolicy.isValid("我注意到你最近下午常在推进报告，像是进入了自己的节奏", listOf("2026-11-30")))
        assertNull(HabitLifecycle.postDreamLifecycle(
            state(score = 1.0, lastSeen = LocalDate.of(2026, 11, 1)),
            LocalDate.of(2026, 11, 1)
        ).belowSince)
    }

    private fun simulate(intervalDays: Int, days: Int): HabitLifecycleState {
        val start = LocalDate.of(2026, 11, 1)
        var state = state(score = HabitPolicy.BIRTH_SCORE, lastSeen = start)
        var supportDays = 3
        repeat(days) { dayIndex ->
            val today = start.plusDays(dayIndex.toLong())
            if (dayIndex > 0 && dayIndex % intervalDays == 0) {
                supportDays++
                state = state.copy(
                    score = HabitPolicy.enhancedScore(state.score, supportDays),
                    lastSeen = today.toString(),
                    status = "active",
                    belowSince = null,
                    revivedAt = if (state.status == "archived") today.toString() else null,
                    decayAppliedDays = 0
                )
            }
            state = HabitLifecycle.postDreamLifecycle(state, today)
        }
        return state
    }

    private fun state(score: Double, lastSeen: LocalDate) = HabitLifecycleState(
        key = "work.report",
        score = score,
        status = "active",
        lastSeen = lastSeen.toString(),
        belowSince = null,
        revivedAt = null,
        decayAppliedDays = 0
    )
}
