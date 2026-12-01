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
