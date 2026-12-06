package com.lingji.core.agent.workflow

import com.lingji.agent.workflow.WorkflowIslandText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 运行岛正文裁剪：长段落必须露出最新内容，而不是一直停在开头。
 *
 * 回归点：旧实现只取流式文本的「最后一行」，模型吐不带换行的长段落时岛上永远显示同一截，
 * 看起来像卡住不动。改为取尾部一段后，长段落也能持续看到新内容。
 */
class WorkflowIslandTextTest {

    @Test
    fun blankInputStaysBlank() {
        assertEquals("", WorkflowIslandText.tail(""))
        assertEquals("", WorkflowIslandText.tail("\n  \n"))
    }

    @Test
    fun shortTextIsKeptAndWhitespaceCollapsed() {
        assertEquals("第一行 第二行", WorkflowIslandText.tail("第一行\n第二行\n"))
    }

    @Test
    fun longParagraphKeepsTailInsteadOfHead() {
        val text = (1..100).joinToString("") { "第${it}段" }

        val tail = WorkflowIslandText.tail(text)

        assertTrue(tail.startsWith("…"), "截断后需要前导省略号：$tail")
        assertEquals(WorkflowIslandText.TAIL_CHARS + 1, tail.length, "只保留上限字数：$tail")
        assertTrue(tail.endsWith("第100段"), "最新内容必须落在末尾：$tail")
        assertFalse(tail.contains("第1段"), "开头旧内容应被裁掉：$tail")
    }

    @Test
    fun emojiIsNotSplitMidCharacter() {
        // 每个 emoji 由两个 UTF-16 code unit 组成，截断不能劈开代理对
        val text = "📱".repeat(200)

        val tail = WorkflowIslandText.tail(text, maxChars = 20)

        assertTrue(tail.startsWith("…"), "截断后需要前导省略号")
        assertTrue(tail.length <= 21, "长度不超过上限（+省略号）：${tail.length}")
        val codePoints = tail.removePrefix("…").codePoints().toArray()
        assertTrue(codePoints.isNotEmpty(), "截断后不能是空串")
        assertTrue(codePoints.all { it == 0x1F4F1 }, "不能出现半个 emoji 变成乱码")
    }
}
