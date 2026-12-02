package com.lingji.app.ui.components

import android.graphics.Color
import android.graphics.Typeface
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.RenderProps
import io.noties.markwon.html.HtmlPlugin
import io.noties.markwon.html.HtmlTag
import io.noties.markwon.html.tag.SimpleTagHandler

/**
 * Markdown 内嵌 HTML 的最小支持：
 * 1. 清洗：移除 script/style/iframe 等危险标签、on* 事件属性、javascript: 等危险 URL；
 * 2. 白名单转换：HTML 表格转 GFM 表格、块级标签转为换行，复杂样式（div 边框等）降级为纯文本；
 * 3. 行内样式：u/sub/mark/kbd/span style 通过 Markwon HtmlPlugin 自定义 TagHandler 还原。
 *
 * 不走 WebView，渲染内容仍是 TextView 内的 Spanned，天然隔离脚本执行。
 */
object MarkdownHtmlSupport {

    private val HTML_OPTIONS = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)

    /** script/style 等危险标签：连同内容一起删除。 */
    private val DANGEROUS_BLOCK = Regex(
        "<\\s*(script|style|iframe|object|embed|form|noscript|template|svg|math|link|meta|base)\\b[^>]*>.*?<\\s*/\\s*\\1\\s*>",
        HTML_OPTIONS
    )
    private val DANGEROUS_TAG = Regex(
        "<\\s*/?\\s*(script|style|iframe|object|embed|form|noscript|template|svg|math|link|meta|base)\\b[^>]*>",
        RegexOption.IGNORE_CASE
    )
    private val TABLE = Regex("<table\\b[^>]*>(.*?)</table\\s*>", HTML_OPTIONS)
    private val TABLE_ROW = Regex("<tr\\b[^>]*>(.*?)</tr\\s*>", HTML_OPTIONS)
    private val TABLE_CELL = Regex("<(td|th)\\b[^>]*>(.*?)</\\1\\s*>", HTML_OPTIONS)
    private val ANY_TAG = Regex("<[^>]+>")
    /** 块级标签没有对应原生块，用空行分隔，避免文字粘成一段。 */
    private val BLOCK_TAG = Regex(
        "</?\\s*(div|p|section|article|header|footer|main|aside|figure|figcaption|details|summary|center|hgroup)\\b[^>]*>",
        RegexOption.IGNORE_CASE
    )
    private val EVENT_ATTR =
        Regex("\\s+on[a-z]+\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)", RegexOption.IGNORE_CASE)
    private val URL_ATTR =
        Regex("\\s+(href|src)\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)", RegexOption.IGNORE_CASE)

    fun createPlugin(): HtmlPlugin = HtmlPlugin.create().addHandler(InlineStyleTagHandler())

    /** 清洗 Markdown 中的原始 HTML，代码围栏内的内容保持原样。 */
    fun sanitizeMarkdown(markdown: String): String {
        if (markdown.indexOf('<') < 0) return markdown
        return transformOutsideFences(markdown) { chunk -> sanitizeChunk(chunk) }
    }

    private fun transformOutsideFences(markdown: String, transform: (String) -> String): String {
        val out = StringBuilder(markdown.length + 16)
        val pending = StringBuilder()
        var fence: String? = null
        for (line in markdown.split('\n')) {
            val start = line.trimStart()
            val marker = when {
                start.startsWith("```") -> "```"
                start.startsWith("~~~") -> "~~~"
                else -> null
            }
            if (fence == null) {
                if (marker != null) {
                    out.append(transform(pending.toString()))
                    pending.setLength(0)
                    fence = marker
                    out.append(line).append('\n')
                } else {
                    pending.append(line).append('\n')
                }
            } else {
                out.append(line).append('\n')
                if (marker == fence) fence = null
            }
        }
        if (pending.isNotEmpty()) out.append(transform(pending.toString()))
        return out.toString()
    }

    private fun sanitizeChunk(chunk: String): String {
        var text = chunk
        text = DANGEROUS_BLOCK.replace(text, "")
        text = DANGEROUS_TAG.replace(text, "")
        text = convertTables(text)
        text = BLOCK_TAG.replace(text, "\n\n")
        text = EVENT_ATTR.replace(text, "")
        text = URL_ATTR.replace(text) { match ->
            val attr = match.groupValues[1].lowercase()
            val raw = match.groupValues[2].trim().trim('"', '\'').trim()
            if (isSafeUrl(attr, raw)) match.value else ""
        }
        return text
    }

    private fun isSafeUrl(attr: String, url: String): Boolean {
        val lower = url.lowercase()
        return when {
            lower.startsWith("#") -> true
            lower.startsWith("http://") || lower.startsWith("https://") -> true
            lower.startsWith("mailto:") || lower.startsWith("tel:") -> true
            lower.startsWith("data:") -> attr == "src" && lower.startsWith("data:image/")
            !lower.contains(":") -> true
            else -> false
        }
    }

    private fun convertTables(chunk: String): String = TABLE.replace(chunk) { table ->
        val rows = TABLE_ROW.findAll(table.groupValues[1]).map { row ->
            TABLE_CELL.findAll(row.groupValues[1]).map { cell ->
                decodeEntities(cell.groupValues[2].replace(ANY_TAG, ""))
                    .replace("|", "\\|")
                    .replace('\n', ' ')
                    .trim()
            }.toList()
        }.filter { it.isNotEmpty() }.toList()
        if (rows.isEmpty()) {
            ""
        } else {
            val columns = rows.maxOf { it.size }
            val normalized = rows.map { it + List(columns - it.size) { "" } }
            buildString {
                append("\n\n")
                append("| ").append(normalized.first().joinToString(" | ")).append(" |")
                append('\n')
                append("| ").append(List(columns) { "---" }.joinToString(" | ")).append(" |")
                for (row in normalized.drop(1)) {
                    append('\n').append("| ").append(row.joinToString(" | ")).append(" |")
                }
                append("\n\n")
            }
        }
    }

    private fun decodeEntities(text: String): String = text
        .replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&amp;", "&")

    private class InlineStyleTagHandler : SimpleTagHandler() {

        override fun supportedTags(): Collection<String> = TAGS

        override fun getSpans(
            configuration: MarkwonConfiguration,
            props: RenderProps,
            tag: HtmlTag
        ): Any? = when (tag.name()) {
            "u" -> UnderlineSpan()
            "sub" -> arrayOf(RelativeSizeSpan(0.75f), SubscriptSpan())
            "mark" -> BackgroundColorSpan(MARK_BG)
            "kbd" -> arrayOf(
                TypefaceSpan("monospace"),
                BackgroundColorSpan(KBD_BG),
                ForegroundColorSpan(KBD_FG),
                RelativeSizeSpan(0.92f)
            )
            "span" -> spanStyles(tag.attributes()["style"])
            else -> null
        }

        private fun spanStyles(style: String?): Any? {
            if (style.isNullOrBlank()) return null
            val spans = ArrayList<Any>()
            style.split(';').forEach { declaration ->
                val separator = declaration.indexOf(':')
                if (separator <= 0) return@forEach
                val key = declaration.substring(0, separator).trim().lowercase()
                val value = declaration.substring(separator + 1).trim()
                when (key) {
                    "color" -> parseColor(value)?.let { spans.add(ForegroundColorSpan(it)) }
                    "background", "background-color" ->
                        parseColor(value)?.let { spans.add(BackgroundColorSpan(it)) }
                    "font-size" -> parseFontScale(value)?.let { spans.add(RelativeSizeSpan(it)) }
                    "font-weight" -> {
                        val weight = value.toIntOrNull()
                        if (value.equals("bold", true) || (weight != null && weight >= 600)) {
                            spans.add(StyleSpan(Typeface.BOLD))
                        }
                    }
                    "font-style" -> {
                        if (value.equals("italic", true) || value.equals("oblique", true)) {
                            spans.add(StyleSpan(Typeface.ITALIC))
                        }
                    }
                    "text-decoration" -> {
                        if (value.contains("underline", true)) spans.add(UnderlineSpan())
                        if (value.contains("line-through", true)) spans.add(StrikethroughSpan())
                    }
                }
            }
            return if (spans.isEmpty()) null else spans.toTypedArray()
        }

        private fun parseFontScale(value: String): Float? {
            val match = FONT_SIZE.matchEntire(value) ?: return null
            val number = match.groupValues[1].toFloatOrNull() ?: return null
            val scale = when (match.groupValues[2].lowercase()) {
                "px" -> number / 16f
                "em", "rem" -> number
                "%" -> number / 100f
                "" -> number / 16f
                else -> return null
            }
            return scale.coerceIn(0.5f, 3f)
        }

        private fun parseColor(value: String): Int? {
            val text = value.trim()
            if (text.isEmpty()) return null
            RGB_COLOR.matchEntire(text)?.let { match ->
                val r = match.groupValues[1].toInt().coerceIn(0, 255)
                val g = match.groupValues[2].toInt().coerceIn(0, 255)
                val b = match.groupValues[3].toInt().coerceIn(0, 255)
                return Color.rgb(r, g, b)
            }
            return try {
                Color.parseColor(text)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private val FONT_SIZE = Regex("(\\d+(?:\\.\\d+)?)\\s*(px|em|rem|%)?", RegexOption.IGNORE_CASE)
        private val RGB_COLOR =
            Regex("rgba?\\(\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})[^)]*\\)", RegexOption.IGNORE_CASE)
    }

    private const val MARK_BG = 0xFFFFF3B0.toInt()
    private const val KBD_BG = 0xFFF1EFE9.toInt()
    private const val KBD_FG = 0xFF44403C.toInt()

    private val TAGS = listOf("u", "sub", "mark", "kbd", "span")
}
