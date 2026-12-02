package com.lingji.app.ui.chat.html

/**
 * 消息内容分段：markdown 段走 Markwon 渲染，```html 围栏块与裸 HTML 走内联图示。
 * HTML 块是原子的——流式期间围栏未闭合只给出占位段，不渲染半截 HTML。
 *
 * 必须兼容模型的几种常见写法：只认 ```html 一种时，其余写法会整段落在 Markwon 里，
 * 而 Markwon 会丢弃原始 HTML 块，表现为「图示渲染不出来、旁边的文字也一起消失」：
 * 1. 围栏大小写/空格变体（```HTML、``` html、~~~html）；
 * 2. 不写围栏，直接输出整段 HTML（`<!DOCTYPE html>`、`<html>`、`<div>` 起始）。
 */
sealed class MessageSegment {
    data class Markdown(val text: String) : MessageSegment()
    data class Html(val code: String) : MessageSegment()
    /** 流式期间未闭合的 ```html 围栏（含已收到的部分源码）。 */
    data class HtmlPending(val partial: String) : MessageSegment()
}

/** 围栏起始行：``` 或 ~~~ 加 html 语言标记（大小写不敏感，允许缩进与尾随说明）。 */
private val FENCE_OPEN = Regex(
    "^[ \t]*(`{3,}|~{3,})[ \t]*html\\b[^\n]*$",
    setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
)

/** 块级标签：这些标签不是正文里随手会提到的名字，出现即视为 HTML 片段起点。 */
private val BLOCK_TAG = Regex(
    "<(?:!doctype[ \t]+html|html|head|body|style|script|svg|canvas|div|section|article" +
        "|main|aside|header|footer|nav|table|form|iframe|video|audio)(?=[\\s>/])",
    RegexOption.IGNORE_CASE
)

/** 出现这些闭合标签，说明这段确实是完整 HTML（而非正文里提到的一个标签名）。 */
private val STRONG_HTML_TAIL = Regex(
    "</(?:html|body|style|script|svg|canvas|table|iframe|video|audio)>",
    RegexOption.IGNORE_CASE
)

fun parseMessageSegments(content: String, streaming: Boolean = false): List<MessageSegment> {
    if (content.isBlank()) return emptyList()
    val segments = mutableListOf<MessageSegment>()
    var cursor = 0
    while (true) {
        val open = FENCE_OPEN.find(content, cursor) ?: break
        val fence = open.groupValues[1]
        val codeStart = open.range.last + 1
        if (open.range.first > cursor) {
            segments += markdownSegments(content.substring(cursor, open.range.first), streaming)
        }
        val close = findFenceClose(content, codeStart, fence)
        if (close == null) {
            val partial = content.substring(codeStart).removePrefix("\r").removePrefix("\n").trim()
            // 流式期间围栏未闭合只给占位，不渲染半截 HTML；
            // 已结束的完整消息若仍没有闭合围栏（模型被截断、历史数据被裁），照样送去渲染，
            // 否则用户只能看着一个永远转圈的占位块，源码和图示都看不到。
            if (partial.isNotEmpty()) {
                segments += if (streaming) MessageSegment.HtmlPending(partial) else MessageSegment.Html(partial)
            }
            return segments
        }
        segments += MessageSegment.Html(content.substring(codeStart, close.first).trim())
        cursor = close.last + 1
    }
    if (cursor < content.length) {
        segments += markdownSegments(content.substring(cursor), streaming)
    }
    return segments
}

/** 与起始围栏同字符、长度不短于起始围栏的独占一行，才算闭合。 */
private fun findFenceClose(content: String, from: Int, fence: String): IntRange? {
    val char = Regex.escape(fence.take(1))
    val closing = Regex(
        "^[ \t]*$char{${fence.length},}[ \t]*$",
        RegexOption.MULTILINE
    )
    return closing.find(content, from)?.range
}

/** markdown 段里可能还混着裸 HTML：拆出来交给图示渲染，避免被 Markwon 整段吞掉。 */
private fun markdownSegments(text: String, streaming: Boolean): List<MessageSegment> {
    if (text.isBlank()) return emptyList()
    val start = findRawHtmlStart(text, streaming)
    if (start < 0) return listOf(MessageSegment.Markdown(text))
    val head = text.substring(0, start)
    return buildList {
        if (head.isNotBlank()) add(MessageSegment.Markdown(head))
        add(MessageSegment.Html(text.substring(start).trim()))
    }
}

private fun findRawHtmlStart(text: String, streaming: Boolean): Int {
    val match = BLOCK_TAG.find(text) ?: return -1
    val tail = text.substring(match.range.first)
    val complete = STRONG_HTML_TAIL.containsMatchIn(tail)
    val atLineStart = text.substring(0, match.range.first).substringAfterLast('\n').isBlank()
    // 行首标签直接认定；正文里提到标签名时，要求同一段里确实有 HTML 结构闭合标签。
    if (!atLineStart && !complete) return -1
    // 流式期间裸 HTML 每个 token 都在变，等到结构闭合再切换，避免逐字重渲染快照。
    if (streaming && !complete) return -1
    return match.range.first
}
