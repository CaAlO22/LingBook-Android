package com.lingji.app.domain.dream

import com.lingji.app.domain.model.DndMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Random

class DreamPolicyTest {

    @Test
    fun importanceMatcher_detectsTimeAndEmotionButNotOrdinaryText() {
        assertTrue(ImportanceMatcher.isImportant("明天下午三点提交报告"))
        assertTrue(ImportanceMatcher.isImportant("今天有点焦虑"))
        assertFalse(ImportanceMatcher.isImportant("买了两斤苹果"))
    }

    @Test
    fun appDnd_handlesOvernightAndSameDayWindows() {
        assertTrue(DndPolicy.isAppDndActive(23 * 60, 22 * 60, 8 * 60, true))
        assertTrue(DndPolicy.isAppDndActive(7 * 60, 22 * 60, 8 * 60, true))
        assertFalse(DndPolicy.isAppDndActive(12 * 60, 22 * 60, 8 * 60, true))
        assertTrue(DndPolicy.isAppDndActive(10 * 60, 9 * 60, 12 * 60, true))
        assertFalse(DndPolicy.isAppDndActive(10 * 60, 9 * 60, 12 * 60, false))
    }

    @Test
    fun appDnd_indefiniteModeStaysActiveUntilTurnedOff() {
        // 不定时模式全天生效，与时段设置无关
        assertTrue(DndPolicy.isAppDndActive(12 * 60, 22 * 60, 8 * 60, true, DndMode.INDEFINITE))
        assertTrue(DndPolicy.isAppDndActive(23 * 60, 12 * 60, 12 * 60, true, DndMode.INDEFINITE))
        // 关闭开关后不再生效
        assertFalse(DndPolicy.isAppDndActive(12 * 60, 22 * 60, 8 * 60, false, DndMode.INDEFINITE))
        // 定时模式仍按时间窗判断
        assertFalse(DndPolicy.isAppDndActive(12 * 60, 22 * 60, 8 * 60, true, DndMode.SCHEDULED))
    }

    @Test
    fun midnightAndRetry_rulesMatchApprovedStateMachine() {
        assertTrue(DndPolicy.shouldVoidAtMidnight(dndActive = true))
        assertFalse(DndPolicy.shouldVoidAtMidnight(dndActive = false))
        assertTrue(DndPolicy.shouldVoidAfterRetry(dndActive = true))
        assertFalse(DndPolicy.shouldVoidAfterRetry(dndActive = false))
    }

    @Test
    fun randomDelay_isWithinZeroToNinetyMinutes() {
        val low = object : Random() {
            override fun nextDouble(): Double = 0.0
        }
        val high = object : Random() {
            override fun nextDouble(): Double = 0.999999999
        }
        assertEquals(0L, DndPolicy.randomDelayMillis(low))
        assertEquals(90L * 60_000L, DndPolicy.randomDelayMillis(high))
    }

    @Test
    fun nextMidnight_isNextLocalMidnight() {
        val now = Calendar.getInstance().apply {
            set(2026, Calendar.NOVEMBER, 30, 12, 34, 56)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val midnight = Calendar.getInstance().apply { timeInMillis = DndPolicy.nextMidnight(now) }
        assertEquals(2026, midnight.get(Calendar.YEAR))
        assertEquals(Calendar.DECEMBER, midnight.get(Calendar.MONTH))
        assertEquals(1, midnight.get(Calendar.DAY_OF_MONTH))
        assertEquals(0, midnight.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, midnight.get(Calendar.MINUTE))
    }

    @Test
    fun quotaSampler_usesSingleDrawWithApprovedDistribution() {
        assertEquals(0, DailyQuotaSampler.sample(fixedRandom(0.0)))
        assertEquals(0, DailyQuotaSampler.sample(fixedRandom(0.299999)))
        assertEquals(1, DailyQuotaSampler.sample(fixedRandom(0.3)))
        assertEquals(1, DailyQuotaSampler.sample(fixedRandom(0.799999)))
        assertEquals(2, DailyQuotaSampler.sample(fixedRandom(0.8)))
        assertEquals(2, DailyQuotaSampler.sample(fixedRandom(0.999999)))
    }

    @Test
    fun lightRunPromptStillCarriesMemoryContext() {
        val context = DreamMemoryContext.render(
            profiles = listOf(DreamMemoryContext.Line("p1", "profile", "2026-11-01", "用户养了一只叫团子的猫")),
            maintainable = listOf(DreamMemoryContext.Line("m1", "preference", "2026-11-02", "用户偏好深色模式"))
        )
        val light = DreamPrompt.user(
            input = "- 【碎片】今天买了两斤苹果",
            nowText = "2026-12-04 21:00",
            diaryDate = "2026-12-04",
            quota = 1,
            daily = false,
            context = context
        )
        assertTrue(light.contains(DreamMemoryContext.PROFILE_TITLE))
        assertTrue(light.contains("用户养了一只叫团子的猫"))
        assertTrue(light.contains("用户偏好深色模式"))

        val withoutContext = DreamPrompt.user(
            input = "- 【碎片】今天买了两斤苹果",
            nowText = "2026-12-04 21:00",
            diaryDate = "2026-12-04",
            quota = 1,
            daily = false
        )
        assertFalse(withoutContext.contains(DreamMemoryContext.PROFILE_TITLE))
    }

    @Test
    fun memoryContextHidesProfileIdsAndOrdersProfileFirst() {
        val context = DreamMemoryContext.render(
            profiles = listOf(DreamMemoryContext.Line("p1", "profile", "2026-11-01", "用户叫小林")),
            maintainable = listOf(DreamMemoryContext.Line("m1", "preference", "2026-11-02", "用户偏好深色模式"))
        )
        // 档案段不给 id，模型就无法把 profile 写进 memory_maintenance 候选。
        assertFalse(context.contains("p1"))
        assertTrue(context.contains("[m1]"))
        assertTrue(
            context.indexOf(DreamMemoryContext.PROFILE_TITLE) < context.indexOf(DreamMemoryContext.MEMORY_TITLE)
        )
    }

    @Test
    fun memoryContextRendersEmptySectionsAsPlaceholder() {
        val context = DreamMemoryContext.render(emptyList(), emptyList())
        assertTrue(context.contains(DreamMemoryContext.PROFILE_TITLE))
        assertTrue(context.contains(DreamMemoryContext.MEMORY_TITLE))
        assertEquals(2, context.split("（暂无）").size - 1)
    }

    @Test
    fun systemPromptForbidsReaskingWhatIsAlreadyRemembered() {
        assertTrue(DreamPrompt.system.contains(DreamMemoryContext.PROFILE_TITLE))
        assertTrue(DreamPrompt.system.contains("同一件事只是换了说法，也算已覆盖"))
        assertTrue(DreamPrompt.system.contains("confirmations 每次最多 5 条"))
    }

    @Test
    fun inputBuilder_prioritizesNotesAndRespectsBudget() {
        val items = listOf(
            DreamInputItem("对话", "chat", 10, "聊".repeat(10_000)),
            DreamInputItem("笔记", "note", 1, "重要笔记".repeat(100))
        )
        val output = DreamInputBuilder.build(items, maxChars = 2_000)
        assertTrue(output.length <= 2_000)
        assertTrue(output.indexOf("【笔记】") < output.indexOf("【对话】"))
        assertTrue(output.contains("重要笔记"))
    }

    @Test
    fun inputBuilder_longConversationKeepsHeadAndTail() {
        val text = buildString {
            append("HEAD-START")
            append("x".repeat(5_000))
            append("TAIL-END")
        }
        val output = DreamInputBuilder.build(
            listOf(DreamInputItem("对话", "chat", 1, text)),
            maxChars = 2_000
        )
        assertTrue(output.contains("HEAD-START"))
        assertTrue(output.contains("TAIL-END"))
        assertTrue(output.contains("中间省略"))
    }

    @Test
    fun inputBatch_keepsWholeItemsAndReturnsSafeCheckpoint() {
        val items = listOf(
            DreamInputItem("笔记", "first", 10, "完整内容"),
            DreamInputItem("笔记", "second", 20, "后续内容".repeat(100))
        )
        val batch = DreamInputBuilder.buildBatch(items, maxChars = 100)
        assertEquals(1, batch.itemCount)
        assertEquals(20L, batch.nextPendingAt)
        assertTrue(batch.input.contains("完整内容"))
        assertFalse(batch.input.contains("后续内容"))
    }

    @Test
    fun inputBatch_doesNotSilentlyTruncateLongConversation() {
        val text = "HEAD" + "x".repeat(5_000) + "TAIL"
        val batch = DreamInputBuilder.buildBatch(listOf(DreamInputItem("对话", "chat", 1, text)))
        assertEquals(1, batch.itemCount)
        assertEquals(null, batch.nextPendingAt)
        assertTrue(batch.input.contains("HEAD"))
        assertTrue(batch.input.contains("TAIL"))
        assertFalse(batch.input.contains("中间省略"))
    }

    @Test
    fun inputBatch_dropsDataUriImagesFromPrompt() {
        val items = listOf(
            DreamInputItem("笔记", "page-1", 10, "第 1 页\n![PDF 页面](data:image/jpeg;base64,${"A".repeat(50_000)})"),
            DreamInputItem("笔记", "page-2", 11, "第 2 页\n![PDF 页面](data:image/jpeg;base64,${"B".repeat(50_000)})")
        )
        val batch = DreamInputBuilder.buildBatch(items)
        assertEquals(2, batch.itemCount)
        assertEquals(null, batch.nextPendingAt)
        assertFalse(batch.input.contains("base64"))
        assertTrue(batch.input.contains("〔图示〕"))
        assertTrue(batch.input.length < 200)
    }

    @Test
    fun inputBatch_consumesSameTimestampGroupTogetherToKeepWatermarkMoving() {
        val items = listOf(
            DreamInputItem("笔记", "a", 1_000, "甲".repeat(70_000)),
            DreamInputItem("笔记", "b", 1_000, "乙".repeat(70_000)),
            DreamInputItem("笔记", "c", 2_000, "丙".repeat(10))
        )
        val batch = DreamInputBuilder.buildBatch(items)
        assertEquals(0, batch.itemCount)
        assertEquals(1_000L, batch.nextPendingAt)
    }

    private fun fixedRandom(value: Double): Random = object : Random() {
        override fun nextDouble(): Double = value
    }
}
