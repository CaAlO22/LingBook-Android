package com.lingji.desktop.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

/** 只折叠编辑器里长串的图片载荷。存储、复制和 Markdown 预览仍使用原文。 */
internal object ImageSourceDisplay : VisualTransformation {
    private val payload = Regex("""(?<=\()data:image/[\w.+-]+;base64,[A-Za-z0-9+/=]{16,}(?=\))""")
    private const val label = "本地图片"

    override fun filter(text: AnnotatedString): TransformedText {
        if ("data:image/" !in text.text) return TransformedText(text, OffsetMapping.Identity)
        val ranges = payload.findAll(text.text).map { it.range }.toList()
        val display = payload.replace(text.text, label)
        return TransformedText(AnnotatedString(display), object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int {
                var hidden = 0
                for (range in ranges) {
                    if (offset <= range.first) break
                    if (offset <= range.last) return range.first - hidden
                    hidden += range.last + 1 - range.first - label.length
                }
                return offset - hidden
            }

            override fun transformedToOriginal(offset: Int): Int {
                var hidden = 0
                for (range in ranges) {
                    val start = range.first - hidden
                    if (offset <= start) break
                    if (offset < start + label.length) return range.first
                    hidden += range.last + 1 - range.first - label.length
                }
                return offset + hidden
            }
        })
    }
}
