package com.lingji.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 信息岛：大正文（整页图片 Base64）在编辑器分段/重建链路里的完整性。
 * 每次按键都会把各段拼回整页字符串，图片段一旦被当成普通文本处理就会被反复复制甚至截断。
 */
class NotebookPageContentParseTest {

    private fun imageBody(base64: String): String = "开头\n\n![图片](data:image/jpeg;base64,$base64)\n\n结尾"

    @Test
    fun whole_page_image_body_is_split_into_an_image_segment() {
        val base64 = "A".repeat(200_000)
        val content = imageBody(base64)

        val segments = parsePageContent(content)

        assertEquals(3, segments.size)
        assertEquals("开头\n\n", (segments[0] as PageSegment.Text).text)
        assertEquals("data:image/jpeg;base64,$base64", (segments[1] as PageSegment.Image).url)
        assertEquals("\n\n结尾", (segments[2] as PageSegment.Text).text)
    }

    @Test
    fun rebuild_reproduces_the_body_character_for_character() {
        val content = imageBody("A".repeat(200_000)) + "\n再来一张 ![图片](data:image/png;base64,BBB)"

        assertEquals(content, parsePageContent(content).toContent())
    }

    @Test
    fun editing_text_segment_keeps_the_image_payload_intact() {
        val base64 = "Q".repeat(150_000)
        val segments = parsePageContent(imageBody(base64)).toMutableList()

        // 模拟一次按键：只替换文本段内容，再整页重建
        val first = segments[0] as PageSegment.Text
        segments[0] = PageSegment.Text(first.text + "新敲的字")

        val rebuilt = segments.toContent()
        assertTrue(rebuilt, rebuilt.contains("data:image/jpeg;base64,$base64)\n\n结尾"))
        assertEquals(imageBody(base64).length + "新敲的字".length, rebuilt.length)
    }

    @Test
    fun page_without_image_is_a_single_text_segment() {
        val segments = parsePageContent("纯文字正文")
        assertEquals(1, segments.size)
        assertEquals("纯文字正文", (segments.single() as PageSegment.Text).text)
    }
}
