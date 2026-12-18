package com.lingji.desktop.markdown

import androidx.compose.ui.text.AnnotatedString

/** Markdown 解析后的可渲染块；文本块已是带样式的 AnnotatedString。 */
sealed interface MdBlock {
    data class Picture(val uri: String) : MdBlock
    data class Heading(val level: Int, val text: AnnotatedString) : MdBlock
    data class Paragraph(val text: AnnotatedString) : MdBlock
    data class Quote(val text: AnnotatedString) : MdBlock
    data class CodeBlock(val language: String, val code: String) : MdBlock
    data class ListBlock(val ordered: Boolean, val items: List<MdListItem>) : MdBlock
    data class TableBlock(
        val headers: List<AnnotatedString>,
        val rows: List<List<AnnotatedString>>,
        val aligns: List<CellAlign>,
    ) : MdBlock

    /** 复杂 HTML 块：交给 WebView 兜底渲染。 */
    data class HtmlBlock(val html: String) : MdBlock
    data object Divider : MdBlock
}

data class MdListItem(val depth: Int, val number: Int?, val text: AnnotatedString)

enum class CellAlign { LEFT, CENTER, RIGHT }
