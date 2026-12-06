package com.lingji.app.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AI 运行岛时间线：思考行与工具行按到达顺序排在同一条列表上。
 *
 * 回归现场：用户问「凌晨 4 到 6 点有没有大量碎片录入」，「查询碎片列表」连调 7 次，
 * 正文开始前思考计时走到 312 秒。旧口径是 `思考行 + 正文行` 分段拼接，第一条工具行
 * 一旦出现就永远占住岛的 3 行窗口，之后的思考全在折叠线以上。
 */
class AiIslandTimelineTest {

    private fun build(vararg events: Event): List<AiIslandLine> {
        var lines: List<AiIslandLine> = emptyList()
        events.forEach { lines = AiIslandTimeline.append(lines, it.text, it.isReasoning) }
        return lines
    }

    private data class Event(val text: String, val isReasoning: Boolean)

    private fun reasoning(text: String) = Event(text, isReasoning = true)
    private fun content(text: String) = Event(text, isReasoning = false)

    @Test
    fun thinkingArrivingAfterToolLineSitsBehindIt() {
        val lines = build(
            reasoning("先看有没有碎片列表可查"),
            content("🔧 查询碎片列表\n\n"),
            reasoning("列表拿到了，按 createTime 过滤 04:00~06:00"),
            content("🔧 查询碎片列表\n\n"),
            reasoning("两轮都拿到了，开始统计条数")
        )

        assertEquals(
            listOf(
                "先看有没有碎片列表可查",
                "🔧 查询碎片列表",
                "列表拿到了，按 createTime 过滤 04:00~06:00",
                "🔧 查询碎片列表",
                "两轮都拿到了，开始统计条数"
            ),
            lines.map { it.text }
        )
        assertEquals(listOf(true, false, true, false, true), lines.map { it.isReasoning })
    }

    @Test
    fun newestThinkingIsInsideThreeLineWindow() {
        var lines: List<AiIslandLine> = emptyList()
        // 7 轮工具调用之间持续到达思考增量，模拟 200+ 秒的长思考
        repeat(7) { round ->
            lines = AiIslandTimeline.append(lines, "第 $round 轮：核对 04:00~06:00 的碎片时间戳", isReasoning = true)
            lines = AiIslandTimeline.append(lines, "🔧 查询碎片列表（第 $round 次）\n\n", isReasoning = false)
        }
        lines = AiIslandTimeline.append(lines, "最后一次核对完成，正在汇总", isReasoning = true)

        val window = lines.takeLast(3)
        // 岛的窗口固定 3 行、自动滚到底：最新一段思考就在最下面
        assertEquals(
            listOf(
                "第 6 轮：核对 04:00~06:00 的碎片时间戳",
                "🔧 查询碎片列表（第 6 次）",
                "最后一次核对完成，正在汇总"
            ),
            window.map { it.text }
        )
        assertTrue(window.last().isReasoning)
        assertEquals(2, window.count { it.isReasoning })
        assertEquals(7, lines.count { !it.isReasoning })
        // 更早的工具行已被思考增量顶出可见区
        assertFalse(window.any { it.text.contains("第 0 次") || it.text.contains("第 3 次") })
    }

    @Test
    fun thinkingStretchPushesToolLineOutOfWindow() {
        var lines: List<AiIslandLine> = emptyList()
        lines = AiIslandTimeline.append(lines, "先查列表，再按小时分段", isReasoning = true)
        lines = AiIslandTimeline.append(lines, "🔧 查询碎片列表\n\n", isReasoning = false)
        // 工具行之后连续到达的思考增量
        lines = AiIslandTimeline.append(lines, "04:00~05:00 有 5 条\n05:00~06:00 有 7 条\n合计 12 条\n", isReasoning = true)

        assertEquals(
            listOf("04:00~05:00 有 5 条", "05:00~06:00 有 7 条", "合计 12 条"),
            lines.takeLast(3).map { it.text }
        )
        assertTrue(lines.takeLast(3).all { it.isReasoning })
    }

    @Test
    fun thinkingDeltasContinueTheOpenLine() {
        val lines = build(
            reasoning("先想想"),
            reasoning("这个问题要"),
            reasoning("查几个时间段")
        )

        assertEquals(1, lines.size)
        assertEquals("先想想这个问题要查几个时间段", lines.single().text)
        assertTrue(lines.single().streaming)
    }

    @Test
    fun newlineSealedToolLineDoesNotSwallowBodyText() {
        val lines = build(
            content("🔧 查询碎片列表\n\n"),
            content("凌晨 4 到 6 点共有 12 条碎片")
        )

        assertEquals(
            listOf("🔧 查询碎片列表", "凌晨 4 到 6 点共有 12 条碎片"),
            lines.map { it.text }
        )
        assertTrue(lines.last().streaming)
        assertFalse(lines.first().streaming)
    }

    @Test
    fun switchingChannelSealsTheUnfinishedThinkingLine() {
        val lines = build(
            reasoning("需要按小时分段统计"),
            content("🔧 查询碎片列表\n\n"),
            reasoning("，再对照提醒时间")
        )

        assertEquals(
            listOf("需要按小时分段统计", "🔧 查询碎片列表", "，再对照提醒时间"),
            lines.map { it.text }
        )
        assertTrue(lines[0].isReasoning)
        assertTrue(lines[2].isReasoning)
        // 最多只有一行还在续写，且必须是最后一行
        assertEquals(listOf(false, false, true), lines.map { it.streaming })
    }

    @Test
    fun floatingIslandTakesLatestThinkingWithReasoningStyle() {
        val lines = build(
            reasoning("第一段思考"),
            content("🔧 查询碎片列表\n\n"),
            reasoning("第二段思考")
        )

        // SubjectViewModel 同步给悬浮岛的取行口径
        val lastLine = lines.lastOrNull { it.text.isNotBlank() }
        assertEquals("第二段思考", lastLine?.text)
        assertTrue(lastLine?.isReasoning == true)
    }

    @Test
    fun progressSnapshotStillPutsThinkingFirstAndDropsBlankLines() {
        val lines = AiIslandTimeline.of(reasoning = "正在分析页面 3 / 12：周报", content = "")
        assertEquals(1, lines.size)
        assertEquals("正在分析页面 3 / 12：周报", lines.single().text)
        assertTrue(lines.single().isReasoning)
        assertFalse("一次性进度文案不该被当成还在续写的流式行", lines.single().streaming)

        val mixed = AiIslandTimeline.of(reasoning = "思考一\n思考二", content = "\n正文一")
        assertEquals(listOf("思考一", "思考二", "正文一"), mixed.map { it.text })
        assertEquals(listOf(true, true, false), mixed.map { it.isReasoning })
    }
}
