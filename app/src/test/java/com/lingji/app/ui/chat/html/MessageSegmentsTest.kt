package com.lingji.app.ui.chat.html

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageSegmentsTest {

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
        val segments = parseMessageSegments("before\n```html\n<h1>unfinished")

        assertEquals(
            listOf(
                MessageSegment.Markdown("before\n"),
                MessageSegment.HtmlPending("<h1>unfinished")
            ),
            segments
        )
    }

    @Test
    fun plainMarkdown_isReturnedUnchanged() {
        assertEquals(
            listOf(MessageSegment.Markdown("plain\nmarkdown")),
            parseMessageSegments("plain\nmarkdown")
        )
    }
}
