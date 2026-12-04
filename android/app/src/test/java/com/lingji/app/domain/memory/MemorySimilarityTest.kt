package com.lingji.app.domain.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemorySimilarityTest {

    @Test
    fun grams_stripPersonAndQuestionScaffoldingSoProfileAndQuestionAlign() {
        val fromProfile = MemorySimilarity.grams("用户养了一只叫团子的猫")
        val fromQuestion = MemorySimilarity.grams("要不要记住你养了一只叫团子的猫？")
        assertEquals(fromProfile, fromQuestion)
        assertTrue(fromProfile.isNotEmpty())
    }

    @Test
    fun grams_blankAndPunctuationOnlyTextIsEmpty() {
        assertTrue(MemorySimilarity.grams("   ").isEmpty())
        assertTrue(MemorySimilarity.grams("？！。，").isEmpty())
    }

    @Test
    fun similarity_readsVerbatimRepeatAsSameMatter() {
        val score = MemorySimilarity.similarity(
            "用户养了一只叫团子的猫",
            "要不要记住你养了一只叫团子的猫？"
        )
        assertTrue(score >= MemorySimilarity.COVER_THRESHOLD)
        assertTrue(MemorySimilarity.sameMatter(
            MemorySimilarity.grams("用户养了一只叫团子的猫"),
            MemorySimilarity.grams("要不要记住你养了一只叫团子的猫？")
        ))
    }

    @Test
    fun similarity_keepsDifferentDetailOnTheSameTopicApart() {
        // 档案记的是下午写报告，再问上午写报告属于新信息，不能被当成重复。
        val score = MemorySimilarity.similarity(
            "用户习惯下午写报告",
            "要不要记住你习惯上午写报告？"
        )
        assertTrue(score < MemorySimilarity.COVER_THRESHOLD)
    }

    @Test
    fun similarity_requiresTwoSharedGrams() {
        // 只共享「喜欢」一个二字组时按 0 处理，常见双词偶然相同不足以判定重复。
        assertEquals(
            0.0,
            MemorySimilarity.similarity("用户喜欢猫", "他喜欢狗？"),
            1e-9
        )
    }

    @Test
    fun similarity_isZeroWhenEitherSideHasNoGrams() {
        assertEquals(0.0, MemorySimilarity.similarity("用户？", "你喜欢猫吗"), 1e-9)
        assertEquals(0.0, MemorySimilarity.similarity("用户喜欢猫", "？？？"), 1e-9)
    }

    @Test
    fun coveredBy_findsTheSingleReferenceThatMatches() {
        val target = MemorySimilarity.grams("要不要记住你养了一只叫团子的猫？")
        val references = listOf(
            MemorySimilarity.grams("用户在准备日语等级考试"),
            MemorySimilarity.grams("用户养了一只叫团子的猫")
        )
        assertTrue(MemorySimilarity.coveredBy(target, references))
        assertFalse(MemorySimilarity.coveredBy(MemorySimilarity.grams("用户不吃香菜"), references))
    }
}
