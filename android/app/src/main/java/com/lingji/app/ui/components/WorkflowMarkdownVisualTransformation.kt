package com.lingji.app.ui.components

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

/**
 * 工作流节点 Markdown 里的图示（data URI）片段规则。
 *
 * 编辑器把 data URI 折叠成占位符展示，但底层文本仍是完整 base64：
 * 用户直接退格或部分选中删除时，会先得到"不完整的图片语法"，折叠立即失效，
 * 整段 base64 铺进输入框导致卡死。因此编辑回调里先用 [removeBroken] 把残片整体删掉。
 */
object WorkflowMarkdownImages {

    /** 完整的图示语法（旧 data URI 或 lingji 资产引用，必须闭合）。 */
    val COMPLETE_REGEX = Regex(
        """!\[[^\]]*]\(((?:data:image/[^)]+)|(?:lingji://img/[^)\s]+))\)""",
        RegexOption.IGNORE_CASE
    )

    private const val DATA_URI = "data:image/"

    /** data URI 允许出现的字符，用于判断残片结束位置。 */
    private fun isUriChar(c: Char): Boolean =
        c.isLetterOrDigit() || c in "+/=;,:._-"

    /**
     * 删除编辑后产生的残缺图示片段。
     *
     * 完整图示原样保留；其余位置出现的 `data:image/` 视为被删坏的残片，
     * 连同前面的 `![标签](` 一起整段移除，避免 base64 泄漏到编辑框。
     */
    fun removeBroken(text: String): String {
        if (!text.contains(DATA_URI)) return text
        val completeRanges = COMPLETE_REGEX.findAll(text).map { it.range }.toList()
        if (completeRanges.isEmpty()) return cleanSegment(text)
        val builder = StringBuilder(text.length)
        var cursor = 0
        completeRanges.forEach { range ->
            builder.append(cleanSegment(text.substring(cursor, range.first)))
            builder.append(text, range.first, range.last + 1)
            cursor = range.last + 1
        }
        builder.append(cleanSegment(text.substring(cursor)))
        return builder.toString()
    }

    private fun cleanSegment(segment: String): String {
        if (!segment.contains(DATA_URI)) return segment
        val out = StringBuilder(segment.length)
        var index = 0
        while (index < segment.length) {
            val dataAt = segment.indexOf(DATA_URI, index)
            if (dataAt < 0) {
                out.append(segment, index, segment.length)
                break
            }
            out.append(segment, index, fragmentStart(segment, index, dataAt))
            var end = dataAt
            while (end < segment.length && segment[end] != ')' && isUriChar(segment[end])) end++
            if (end < segment.length && segment[end] == ')') end++
            index = end
        }
        return out.toString()
    }

    /** 残片起点：把紧邻的 `![标签](` 一并算进去，避免留下空标签残留。 */
    private fun fragmentStart(segment: String, from: Int, dataAt: Int): Int {
        var start = dataAt
        val linkOpen = segment.lastIndexOf("](", dataAt)
        if (linkOpen >= from && linkOpen + 2 == dataAt) {
            start = linkOpen
            val bracket = if (linkOpen - 1 >= from) segment.lastIndexOf('[', linkOpen - 1) else -1
            // 标签必须在同一行内，避免把无关的左侧方括号也算进来
            if (bracket >= from && !segment.substring(bracket, linkOpen).contains('\n')) {
                start = bracket
                if (bracket - 1 >= from && segment[bracket - 1] == '!') start = bracket - 1
            }
        }
        return start
    }
}

/**
 * 编辑工作流节点时折叠 data URI 图示，避免把大段 base64 展示在输入框中。
 *
 * 底层 [AnnotatedString.text] 不会被修改；光标落在被折叠图片内部时锚定到图片起点，
 * 占位符末端则映射到图片终点，使整个占位符仍可被一次选中或替换。
 */
class WorkflowMarkdownVisualTransformation(
    private val imagePlaceholder: String
) : VisualTransformation {

    init {
        require(imagePlaceholder.isNotEmpty()) { "imagePlaceholder must not be empty" }
    }

    override fun filter(text: AnnotatedString): TransformedText {
        val matches = WorkflowMarkdownImages.COMPLETE_REGEX.findAll(text.text).toList()
        if (matches.isEmpty()) {
            return TransformedText(text, OffsetMapping.Identity)
        }

        val transformed = StringBuilder(text.length)
        val ranges = mutableListOf<CollapsedRange>()
        var originalCursor = 0

        matches.forEach { match ->
            transformed.append(text.text, originalCursor, match.range.first)
            val transformedStart = transformed.length
            transformed.append(imagePlaceholder)
            ranges += CollapsedRange(
                originalStart = match.range.first,
                originalEnd = match.range.last + 1,
                transformedStart = transformedStart,
                transformedEnd = transformed.length
            )
            originalCursor = match.range.last + 1
        }
        transformed.append(text.text, originalCursor, text.length)

        return TransformedText(
            text = AnnotatedString(transformed.toString()),
            offsetMapping = CollapsedImageOffsetMapping(
                originalLength = text.length,
                transformedLength = transformed.length,
                ranges = ranges
            )
        )
    }

    private data class CollapsedRange(
        val originalStart: Int,
        val originalEnd: Int,
        val transformedStart: Int,
        val transformedEnd: Int
    )

    private class CollapsedImageOffsetMapping(
        private val originalLength: Int,
        private val transformedLength: Int,
        private val ranges: List<CollapsedRange>
    ) : OffsetMapping {

        override fun originalToTransformed(offset: Int): Int {
            require(offset in 0..originalLength) { "original offset out of bounds: $offset" }
            var delta = 0
            for (range in ranges) {
                when {
                    offset <= range.originalStart -> return offset + delta
                    offset < range.originalEnd -> return range.transformedStart
                }
                delta += (range.transformedEnd - range.transformedStart) -
                    (range.originalEnd - range.originalStart)
            }
            return offset + delta
        }

        override fun transformedToOriginal(offset: Int): Int {
            require(offset in 0..transformedLength) { "transformed offset out of bounds: $offset" }
            var delta = 0
            for (range in ranges) {
                when {
                    offset <= range.transformedStart -> return offset + delta
                    offset < range.transformedEnd -> return range.originalStart
                }
                delta += (range.originalEnd - range.originalStart) -
                    (range.transformedEnd - range.transformedStart)
            }
            return offset + delta
        }
    }
}
