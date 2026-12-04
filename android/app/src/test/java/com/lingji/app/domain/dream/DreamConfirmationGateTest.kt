package com.lingji.app.domain.dream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DreamConfirmationGateTest {

    /** 模拟用户已确认的档案 + 一条可维护记忆。 */
    private val memories = listOf(
        "用户叫小林",
        "用户养了一只叫团子的猫",
        "用户习惯下午写报告",
        "用户偏好深色模式"
    )

    @Test
    fun gate_dropsConfirmationAlreadyCoveredByProfile() {
        val kept = DreamConfirmationGate.gate(
            questions = listOf("要不要记住你养了一只叫团子的猫？"),
            knownMemories = memories,
            recentQuestions = emptyList()
        )
        assertTrue(kept.isEmpty())
    }

    @Test
    fun gate_dropsConfirmationCoveredByMaintainableMemory() {
        val kept = DreamConfirmationGate.gate(
            questions = listOf("需要确认你偏好深色模式吗？"),
            knownMemories = memories,
            recentQuestions = emptyList()
        )
        assertTrue(kept.isEmpty())
    }

    @Test
    fun gate_keepsGenuinelyNewInformation() {
        val kept = DreamConfirmationGate.gate(
            questions = listOf("要不要记住你最近在准备日语等级考试？"),
            knownMemories = memories,
            recentQuestions = emptyList()
        )
        assertEquals(listOf("要不要记住你最近在准备日语等级考试？"), kept)
    }

    @Test
    fun gate_doesNotKillSameTopicWithDifferentDetail() {
        // 档案里是下午写报告，上午写报告是真的新信息，不能被误杀。
        val kept = DreamConfirmationGate.gate(
            questions = listOf("要不要记住你习惯上午写报告？"),
            knownMemories = memories,
            recentQuestions = emptyList()
        )
        assertEquals(1, kept.size)
    }

    @Test
    fun gate_capsRunToFiveQuestions() {
        val questions = listOf(
            "要不要记住你在学吉他？",
            "要不要记住你换了机械键盘？",
            "要不要记住你开始晨跑？",
            "要不要记住你爱吃杨枝甘露？",
            "要不要记住你计划去冰岛？",
            "要不要记住你把头发剪短了？",
            "要不要记住你在学游泳？"
        )
        val kept = DreamConfirmationGate.gate(questions, emptyList(), emptyList())
        assertEquals(DreamConfirmationGate.MAX_PER_RUN, kept.size)
        assertEquals(questions.take(DreamConfirmationGate.MAX_PER_RUN), kept)
    }

    @Test
    fun gate_filtersBeforeCappingSoDroppedQuestionsDoNotEatQuota() {
        val kept = DreamConfirmationGate.gate(
            questions = listOf(
                "要不要记住你养了一只叫团子的猫？", // 档案已有
                "要不要记住你在学吉他？",
                "要不要记住你开始晨跑？"
            ),
            knownMemories = memories,
            recentQuestions = emptyList(),
            maxPerRun = 2
        )
        assertEquals(listOf("要不要记住你在学吉他？", "要不要记住你开始晨跑？"), kept)
    }

    @Test
    fun gate_collapsesNearDuplicatesInsideOneRun() {
        val kept = DreamConfirmationGate.gate(
            questions = listOf(
                "要不要记住你更喜欢喝美式咖啡？",
                "需要确认你更喜欢喝美式咖啡吗？"
            ),
            knownMemories = emptyList(),
            recentQuestions = emptyList()
        )
        assertEquals(1, kept.size)
    }

    @Test
    fun gate_cooldownDropsQuestionAlreadyAskedInRecentDays() {
        val asked = "要不要记住你最近开始练普拉提？"
        val kept = DreamConfirmationGate.gate(
            questions = listOf("需要确认你最近开始练普拉提吗？"),
            knownMemories = emptyList(),
            recentQuestions = listOf(asked)
        )
        assertTrue(kept.isEmpty())
        assertTrue(DreamConfirmationGate.coolingDown(asked, listOf(asked)))
    }

    @Test
    fun cooldownWindowIsTwoWeeks() {
        assertEquals(14L * 24 * 60 * 60 * 1000, DreamConfirmationGate.COOLDOWN_MS)
    }

    @Test
    fun helpers_reportCoverageDirectly() {
        assertTrue(DreamConfirmationGate.coveredByMemory("要不要记住你养了一只叫团子的猫？", memories))
        assertFalse(DreamConfirmationGate.coveredByMemory("要不要记住你在学吉他？", memories))
    }

    @Test
    fun gate_ignoresBlankQuestions() {
        assertEquals(emptyList<String>(), DreamConfirmationGate.gate(listOf("  ", "？？"), emptyList(), emptyList()))
    }
}
