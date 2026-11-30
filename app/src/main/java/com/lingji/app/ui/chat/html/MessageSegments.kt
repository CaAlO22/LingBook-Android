package com.lingji.app.ui.chat.html

/**
 * 消息内容分段：markdown 段走 Markwon 渲染，```html 围栏块走内联图示。
 * HTML 块是原子的——流式期间围栏未闭合只给出占位段，不渲染半截 HTML。
 */
sealed class MessageSegment {
    data class Markdown(val text: String) : MessageSegment()
    data class Html(val code: String) : MessageSegment()
    /** 流式期间未闭合的 ```html 围栏（含已收到的部分源码）。 */
    data class HtmlPending(val partial: String) : MessageSegment()
}

private val CLOSED_HTML_BLOCK = Regex("```html[^\\n]*\\n([\\s\\S]*?)```")
private val OPEN_HTML_FENCE = Regex("```html[^\\n]*\\n?")

fun parseMessageSegments(content: String): List<MessageSegment> {
    if (!content.contains("```html")) {
        return if (content.isEmpty()) emptyList() else listOf(MessageSegment.Markdown(content))
    }
    val segments = mutableListOf<MessageSegment>()
    var lastEnd = 0
    for (match in CLOSED_HTML_BLOCK.findAll(content)) {
        if (match.range.first > lastEnd) {
            segments.add(MessageSegment.Markdown(content.substring(lastEnd, match.range.first)))
        }
        segments.add(MessageSegment.Html(match.groupValues[1].trim()))
        lastEnd = match.range.last + 1
    }
    val tail = content.substring(lastEnd)
    val openMatch = OPEN_HTML_FENCE.find(tail)
    if (openMatch != null) {
        if (openMatch.range.first > 0) {
            segments.add(MessageSegment.Markdown(tail.substring(0, openMatch.range.first)))
        }
        segments.add(MessageSegment.HtmlPending(tail.substring(openMatch.range.last + 1)))
    } else if (tail.isNotEmpty()) {
        segments.add(MessageSegment.Markdown(tail))
    }
    return segments
}