package com.lingji.app.ui.components

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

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
        val matches = DATA_IMAGE_REGEX.findAll(text.text).toList()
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

    private companion object {
        val DATA_IMAGE_REGEX = Regex(
            """!\[[^\]]*]\((data:image/[^)]+)\)""",
            RegexOption.IGNORE_CASE
        )
    }
}
