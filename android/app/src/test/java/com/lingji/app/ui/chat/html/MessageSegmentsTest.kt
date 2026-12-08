package com.lingji.app.ui.chat.html

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 消息分段：模型输出的 HTML 写法五花八门，漏一种就会整段落进 Markwon 而被整段吞掉
 * （表现为图示不显示、同一气泡里的文字也一起消失）。
 */
class MessageSegmentsTest {

    private val html = "<!DOCTYPE html><html><body><div id=\"c\">0</div></body></html>"

    @Test
    fun closedHtmlBlock_isAtomicAndKeepsSurroundingMarkdown() {
        val segments = parseMessageSegments("before\n```html\n<h1>Hi</h1>\n```\nafter")

        assertEquals(
            listOf(
                MessageSegment.Markdown("before\n"),
                MessageSegment.Html("<h1>Hi</h1>"),
                MessageSegment.Markdown("\nafter")
            ),
            segments
        )
    }

    @Test
    fun openHtmlFence_showsPendingPlaceholderWithoutPartialMarkup() {
        val segments = parseMessageSegments("before\n```html\n<h1>unfinished", streaming = true)

        assertEquals(
            listOf(
                MessageSegment.Markdown("before\n"),
                MessageSegment.HtmlPending("<h1>unfinished")
            ),
            segments
        )
    }

    /** 已结束的消息仍有未闭合围栏（模型被截断、旧数据被裁）：直接渲染，不能永久转圈。 */
    @Test
    fun unclosedFenceInCompletedMessage_rendersInsteadOfPending() {
        val segments = parseMessageSegments("before\n```html\n<h1>unfinished")

        assertEquals(
            listOf(
                MessageSegment.Markdown("before\n"),
                MessageSegment.Html("<h1>unfinished")
            ),
            segments
        )
    }

    @Test
    fun emptyUnclosedFence_producesNoSegment() {
        assertEquals(
            listOf(MessageSegment.Markdown("before\n")),
            parseMessageSegments("before\n```html\n")
        )
    }

    @Test
    fun plainMarkdown_isReturnedUnchanged() {
        assertEquals(
            listOf(MessageSegment.Markdown("plain\nmarkdown")),
            parseMessageSegments("plain\nmarkdown")
        )
    }

    @Test
    fun fenceVariants_areRecognized() {
        listOf("```HTML", "``` html", "~~~html").forEach { fence ->
            val close = if (fence.startsWith("~")) "~~~" else "```"
            val segments = parseMessageSegments("$fence\n$html\n$close")
            assertEquals(fence, 1, segments.size)
            assertEquals(fence, html, (segments[0] as MessageSegment.Html).code)
        }
    }

    @Test
    fun unfencedHtmlDocument_goesToHtmlSegment() {
        val segments = parseMessageSegments("这是效果：\n$html")
        assertEquals(2, segments.size)
        assertTrue(segments[0] is MessageSegment.Markdown)
        assertEquals(html, (segments[1] as MessageSegment.Html).code)
    }

    @Test
    fun unfencedHtmlSnippetStartingWithBlockTag_isNotLeftToMarkwon() {
        val source = "<style>.a{color:red}</style>\n<div class=\"a\">你好</div>"
        val segments = parseMessageSegments(source)
        assertEquals(1, segments.size)
        assertEquals(source, (segments[0] as MessageSegment.Html).code)
    }

    @Test
    fun tagNameMentionedInProse_isStillMarkdown() {
        val text = "在 markdown 里写 <div> 就能起一个块。"
        val segments = parseMessageSegments(text)
        assertEquals(listOf(MessageSegment.Markdown(text)), segments)
    }

    /** 裸 HTML 块之后还有正文：正文必须回到 markdown，不能被一起塞进图示快照。 */
    @Test
    fun markdownAfterRawHtmlBlock_isNotSwallowedIntoHtmlSegment() {
        val source = """
            现在把 A 抽出来单独看。

            <div style="font-family:system-ui">
            <svg viewBox="0 0 340 132">
              <rect x="10" y="22" width="150" height="30" fill="#6aa9e0"/>
              <text x="85" y="42">B₁ 0.5</text>
            </svg>
            </div>

            示例里取似然 ${'$'}P(A|B_1)=0.1${'$'}。**后验与先验的乘积成正比**。
        """.trimIndent()

        val segments = parseMessageSegments(source)

        assertEquals(3, segments.size)
        assertTrue(segments[0] is MessageSegment.Markdown)
        assertEquals("<div style=\"font-family:system-ui\">\n<svg viewBox=\"0 0 340 132\">\n  <rect x=\"10\" y=\"22\" width=\"150\" height=\"30\" fill=\"#6aa9e0\"/>\n  <text x=\"85\" y=\"42\">B₁ 0.5</text>\n</svg>\n</div>", (segments[1] as MessageSegment.Html).code)
        val tail = segments[2] as MessageSegment.Markdown
        assertTrue(tail.text.trimStart().startsWith("示例里取似然"))
        assertTrue(tail.text.contains("**后验与先验的乘积成正比**"))
    }

    /** 连续两个裸 HTML 元素（样式 + 内容）仍算同一段，否则样式会随分段丢失。 */
    @Test
    fun adjacentRawHtmlElements_stayInOneSegment() {
        val source = "<style>.a{color:red}</style>\n\n<div class=\"a\">你好</div>\n\n后面还有正文"
        val segments = parseMessageSegments(source)
        assertEquals(2, segments.size)
        assertEquals("<style>.a{color:red}</style>\n\n<div class=\"a\">你好</div>", (segments[0] as MessageSegment.Html).code)
        assertEquals("后面还有正文", (segments[1] as MessageSegment.Markdown).text.trim())
    }

    @Test
    fun streamingUnclosedHtmlDocument_staysMarkdownUntilClosed() {
        assertTrue(
            parseMessageSegments("给你：\n<div class=\"x\">未闭合", streaming = true)[0]
                is MessageSegment.Markdown
        )
        val closed = parseMessageSegments("给你：\n<style>.a{color:red}</style>", streaming = true)
        assertTrue(closed.last() is MessageSegment.Html)
    }
}
