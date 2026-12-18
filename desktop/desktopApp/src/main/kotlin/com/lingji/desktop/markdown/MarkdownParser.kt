package com.lingji.desktop.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

/**
 * A 路线 Markdown 渲染：commonmark 解析 AST → 块列表 + AnnotatedString。
 * 内联 HTML 走 Jsoup 白名单映射；复杂 HTML 块标记为 [MdBlock.HtmlBlock] 交给 WebView。
 */
object MarkdownParser {

    private val extensions = listOf(TablesExtension.create(), StrikethroughExtension.create())
    private val parser: Parser = Parser.builder().extensions(extensions).build()

    private val linkColor = Color(0xFF2563EB)
    private val codeColor = Color(0xFF6D28D9)
    private val codeBackground = Color(0xFFF1EEE7)

    fun parse(markdown: String): List<MdBlock> {
        val document = parser.parse(markdown)
        val out = mutableListOf<MdBlock>()
        collect(document.firstChild, out)
        return out
    }

    private fun collect(first: Node?, out: MutableList<MdBlock>) {
        var node = first
        while (node != null) {
            out += toBlocks(node)
            node = node.next
        }
    }

    private fun toBlocks(node: Node): List<MdBlock> = when (node) {
        is Heading -> listOf(MdBlock.Heading(node.level, inlineText(node)))
        is Paragraph -> {
            val image = node.firstChild as? Image
            if (image != null && image.next == null && image.destination.startsWith("data:image/"))
                listOf(MdBlock.Picture(image.destination))
            else listOf(MdBlock.Paragraph(inlineText(node)))
        }
        is FencedCodeBlock -> listOf(
            MdBlock.CodeBlock(node.info.orEmpty().trim().substringBefore(' '), node.literal.orEmpty().trimEnd())
        )
        is IndentedCodeBlock -> listOf(MdBlock.CodeBlock("", node.literal.orEmpty().trimEnd()))
        is ThematicBreak -> listOf(MdBlock.Divider)
        is BulletList -> listOf(MdBlock.ListBlock(false, flattenList(node)))
        is OrderedList -> listOf(MdBlock.ListBlock(true, flattenList(node)))
        is BlockQuote -> listOf(MdBlock.Quote(quoteText(node)))
        is TableBlock -> listOf(tableBlock(node))
        is HtmlBlock -> htmlBlocks(node.literal.orEmpty())
        else -> if (node.firstChild != null) {
            buildList { collect(node.firstChild, this) }
        } else emptyList()
    }

    // ───────────────────────── 列表 ─────────────────────────

    private fun flattenList(list: Node): List<MdListItem> {
        val items = mutableListOf<MdListItem>()
        val ordered = list is OrderedList
        val start = (list as? OrderedList)?.startNumber ?: 1
        var number = start
        var child = list.firstChild
        while (child != null) {
            if (child is ListItem) {
                val text = listItemText(child)
                if (text.isNotEmpty()) items += MdListItem(0, if (ordered) number else null, text)
                collectNestedLists(child, 1, items)
                number++
            }
            child = child.next
        }
        return items
    }

    private fun collectNestedLists(item: ListItem, depth: Int, out: MutableList<MdListItem>) {
        var child = item.firstChild
        // 首个 Paragraph 已作为条目主文本输出，避免重复
        var mainParagraphSeen = false
        while (child != null) {
            when (child) {
                is BulletList, is OrderedList -> {
                    val ordered = child is OrderedList
                    var number = (child as? OrderedList)?.startNumber ?: 1
                    var sub = child.firstChild
                    while (sub != null) {
                        if (sub is ListItem) {
                            val text = listItemText(sub)
                            if (text.isNotEmpty()) {
                                out += MdListItem(depth, if (ordered) number else null, text)
                            }
                            collectNestedLists(sub, depth + 1, out)
                            number++
                        }
                        sub = sub.next
                    }
                }
                is Paragraph -> {
                    if (mainParagraphSeen) {
                        // 条目内额外段落：作为续行输出
                        val text = inlineText(child)
                        if (text.isNotEmpty()) out += MdListItem(depth, null, text)
                    } else {
                        mainParagraphSeen = true
                    }
                }
            }
            child = child.next
        }
    }

    private fun listItemText(item: ListItem): AnnotatedString {
        var child = item.firstChild
        while (child != null) {
            if (child is Paragraph) return inlineText(child)
            child = child.next
        }
        return AnnotatedString("")
    }

    // ───────────────────────── 引用 / 代码 ─────────────────────────

    private fun quoteText(quote: BlockQuote): AnnotatedString = buildAnnotatedString {
        var child = quote.firstChild
        var first = true
        while (child != null) {
            if (!first) append("\n")
            when (child) {
                is Paragraph -> appendInlineChildren(child)
                else -> if (child.firstChild != null) appendInlineChildren(child)
            }
            first = false
            child = child.next
        }
    }

    // ───────────────────────── 表格 ─────────────────────────

    private fun tableBlock(table: TableBlock): MdBlock.TableBlock {
        var headers: List<AnnotatedString> = emptyList()
        var aligns: List<CellAlign> = emptyList()
        val rows = mutableListOf<List<AnnotatedString>>()

        fun visit(node: Node, isHead: Boolean) {
            var child = node.firstChild
            while (child != null) {
                if (child is TableRow) {
                    val cells = mutableListOf<AnnotatedString>()
                    var cell = child.firstChild
                    while (cell != null) {
                        if (cell is TableCell) {
                            cells += cellInline(cell)
                            if (aligns.isEmpty()) aligns += cell.alignment.toCellAlign()
                        }
                        cell = cell.next
                    }
                    if (isHead && headers.isEmpty()) headers = cells else rows += cells
                } else {
                    visit(child, isHead || child is TableHead)
                }
                child = child.next
            }
        }
        visit(table, false)
        if (headers.isEmpty() && rows.isNotEmpty()) {
            headers = rows.first()
            rows.removeAt(0)
        }
        return MdBlock.TableBlock(headers, rows, aligns)
    }

    private fun cellInline(cell: TableCell): AnnotatedString = inlineText(cell)

    private fun TableCell.Alignment?.toCellAlign(): CellAlign = when (this) {
        TableCell.Alignment.CENTER -> CellAlign.CENTER
        TableCell.Alignment.RIGHT -> CellAlign.RIGHT
        else -> CellAlign.LEFT
    }

    // ───────────────────────── HTML ─────────────────────────

    private fun htmlBlocks(raw: String): List<MdBlock> {
        val sanitized = HtmlSafety.sanitize(raw)
        if (sanitized.isBlank()) return emptyList()
        val doc = Jsoup.parseBodyFragment(sanitized)
        val complex = doc.body().allElements.any {
            it !== doc.body() && it.normalName() !in HtmlSafety.INLINE_TAGS
        }
        return if (complex) {
            listOf(MdBlock.HtmlBlock(sanitized))
        } else {
            listOf(MdBlock.Paragraph(buildAnnotatedString { appendHtmlChildren(doc.body()) }))
        }
    }

    // ───────────────────────── 内联 ─────────────────────────

    private fun inlineText(parent: Node): AnnotatedString = buildAnnotatedString {
        appendInlineChildren(parent)
    }

    private fun AnnotatedString.Builder.appendInlineChildren(parent: Node) {
        var node = parent.firstChild
        while (node != null) {
            appendInlineNode(node)
            node = node.next
        }
    }

    private fun AnnotatedString.Builder.appendInlineNode(node: Node) {
        when (node) {
            is Text -> append(node.literal)
            is Code -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = codeBackground,
                    color = codeColor,
                )
            ) { append(node.literal) }
            is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                appendInlineChildren(node)
            }
            is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendInlineChildren(node)
            }
            is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                appendInlineChildren(node)
            }
            is Link -> withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) {
                appendInlineChildren(node)
            }
            is Image -> {
                append("[图片")
                if (node.firstChild != null) { append(" · "); appendInlineChildren(node) }
                append("]")
            }
            is SoftLineBreak -> append(" ")
            is HardLineBreak -> append("\n")
            is HtmlInline -> appendHtmlInline(node.literal.orEmpty())
            else -> if (node.firstChild != null) appendInlineChildren(node)
        }
    }

    private fun AnnotatedString.Builder.appendHtmlInline(fragment: String) {
        val body = Jsoup.parseBodyFragment(fragment).body()
        appendHtmlChildren(body)
    }

    private fun AnnotatedString.Builder.appendHtmlChildren(parent: org.jsoup.nodes.Node) {
        for (child in parent.childNodes()) {
            when (child) {
                is TextNode -> append(child.wholeText)
                is Element -> appendHtmlElement(child)
            }
        }
    }

    private fun AnnotatedString.Builder.appendHtmlElement(el: Element) {
        when (el.normalName()) {
            "br" -> append("\n")
            "b", "strong" -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                appendHtmlChildren(el)
            }
            "i", "em" -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendHtmlChildren(el)
            }
            "u" -> withStyle(SpanStyle(textDecoration = TextDecoration.Underline)) {
                appendHtmlChildren(el)
            }
            "s", "del", "strike" -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                appendHtmlChildren(el)
            }
            "mark" -> withStyle(SpanStyle(background = Color(0xFFFDE68A), color = Color(0xFF292524))) {
                appendHtmlChildren(el)
            }
            "kbd" -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = Color(0xFFEDEAE4),
                    color = Color(0xFF44403C),
                )
            ) { appendHtmlChildren(el) }
            "code" -> withStyle(
                SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground, color = codeColor)
            ) { appendHtmlChildren(el) }
            "sup" -> withStyle(SpanStyle(baselineShift = androidx.compose.ui.text.style.BaselineShift.Superscript)) {
                appendHtmlChildren(el)
            }
            "sub" -> withStyle(SpanStyle(baselineShift = androidx.compose.ui.text.style.BaselineShift.Subscript)) {
                appendHtmlChildren(el)
            }
            "span" -> {
                val style = el.attr("style")
                val color = cssColor(style, "color")
                val background = cssColor(style, "background-color", "background")
                val weight = cssFontWeight(style)
                val italic = style.contains("font-style", ignoreCase = true) && style.contains("italic", true)
                val underline = style.contains("text-decoration", true) && style.contains("underline", true)
                val computed = SpanStyle(
                    color = color ?: Color.Unspecified,
                    background = background ?: Color.Unspecified,
                    fontWeight = weight,
                    fontStyle = if (italic) FontStyle.Italic else null,
                    textDecoration = if (underline) TextDecoration.Underline else null,
                )
                if (computed == SpanStyle()) appendHtmlChildren(el)
                else withStyle(computed) { appendHtmlChildren(el) }
            }
            "a" -> withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) {
                appendHtmlChildren(el)
            }
            else -> appendHtmlChildren(el)
        }
    }

    private fun cssColor(style: String, vararg keys: String): Color? {
        val parts = style.split(';')
        for (part in parts) {
            val idx = part.indexOf(':')
            if (idx <= 0) continue
            val key = part.substring(0, idx).trim().lowercase()
            if (key !in keys) continue
            return parseColor(part.substring(idx + 1).trim())
        }
        return null
    }

    private fun cssFontWeight(style: String): FontWeight? {
        val parts = style.split(';')
        for (part in parts) {
            val idx = part.indexOf(':')
            if (idx <= 0) continue
            if (part.substring(0, idx).trim().lowercase() != "font-weight") continue
            val value = part.substring(idx + 1).trim().lowercase()
            return when {
                value == "bold" || value.toIntOrNull()?.let { it >= 600 } == true -> FontWeight.Bold
                value == "normal" -> FontWeight.Normal
                else -> null
            }
        }
        return null
    }

    private fun parseColor(raw: String): Color? {
        val v = raw.lowercase()
        return when {
            v.startsWith("#") -> {
                val hex = v.removePrefix("#")
                when (hex.length) {
                    3 -> Color(
                        hex.substring(0, 1).repeat(2).toInt(16),
                        hex.substring(1, 2).repeat(2).toInt(16),
                        hex.substring(2, 3).repeat(2).toInt(16),
                    )
                    6 -> Color(hex.toInt(16) or 0xFF000000.toInt())
                    8 -> Color(hex.toLong(16))
                    else -> null
                }
            }
            v.startsWith("rgb") -> {
                val nums = v.substringAfter('(').substringBefore(')').split(',').mapNotNull { it.trim().toIntOrNull() }
                if (nums.size >= 3) Color(nums[0], nums[1], nums[2]) else null
            }
            else -> when (v) {
                "red" -> Color.Red
                "blue" -> Color(0xFF2563EB)
                "green" -> Color(0xFF16A34A)
                "purple" -> Color(0xFF9333EA)
                "orange" -> Color(0xFFEA580C)
                "gray", "grey" -> Color.Gray
                else -> null
            }
        }
    }
}
