package com.lingji.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 信息岛：内联图片体积策略（聊天与笔记共用）的单测。
 * 压缩动作以假函数注入，这里只验证“预算怎么算、什么时候丢图、什么时候绝不动文字”。
 */
class InlineContentBudgetTest {

    private fun image(payload: String): String = "![图片](data:image/png;base64,$payload)"

    private fun bigImage(chars: Int): String = image("A".repeat(chars))

    @Test
    fun budget_check_uses_char_bounds_before_measuring_bytes() {
        assertFalse(InlineContentBudget.exceedsRowBudget("a".repeat(1_000)))
        assertFalse(InlineContentBudget.exceedsRowBudget("汉".repeat(100_000)))
        // 字符数不到预算，但 UTF-8 三字节已超
        assertTrue(InlineContentBudget.exceedsRowBudget("汉".repeat(400_000)))
        assertTrue(
            InlineContentBudget.exceedsRowBudget("a".repeat(InlineContentBudget.SAFE_ROW_BYTES + 1))
        )
    }

    @Test
    fun content_within_budget_is_returned_untouched() {
        val content = "正文" + bigImage(100)
        val out = InlineContentBudget.compactInlineImages(content, compress = { _, _ -> error("不该触发压缩") })
        assertEquals(content, out)
    }

    @Test
    fun oversized_single_image_is_recompressed_and_text_stays_intact() {
        val text = "前面的正文"
        val content = text + bigImage(1_000_000)
        val out = InlineContentBudget.compactInlineImages(
            content = content,
            maxRowBytes = 100_000,
            compress = { _, budget -> image("B".repeat(budget * 3 / 4)) }
        )
        assertTrue(out, out.startsWith(text))
        assertTrue("图片必须保留（只是降画质）", InlineContentBudget.INLINE_IMAGE_REGEX.containsMatchIn(out))
        assertFalse(InlineContentBudget.exceedsRowBudget(out, 100_000))
    }

    @Test
    fun per_image_budget_is_shared_and_tightened_round_by_round() {
        val budgets = mutableListOf<Int>()
        val content = (1..4).joinToString("") { bigImage(400_000) }
        val out = InlineContentBudget.compactInlineImages(
            content = content,
            maxRowBytes = 200_000,
            compress = { _, budget ->
                budgets += budget
                image("C".repeat(budget * 2)) // 故意压不到目标，验证会逐轮收紧
            }
        )
        assertEquals(8, budgets.size)
        assertEquals(listOf(37_500, 18_750), budgets.distinct())
        assertFalse(InlineContentBudget.exceedsRowBudget(out, 200_000))
        assertEquals(4, InlineContentBudget.INLINE_IMAGE_REGEX.findAll(out).count())
    }

    @Test
    fun notes_keep_images_when_compression_cannot_converge() {
        val content = (1..6).joinToString("") { bigImage(400_000) }
        val out = InlineContentBudget.compactInlineImages(
            content = content,
            maxRowBytes = 100_000,
            compress = { _, _ -> bigImage(400_000) }
        )
        assertEquals(6, InlineContentBudget.INLINE_IMAGE_REGEX.findAll(out).count())
    }

    @Test
    fun chat_may_drop_images_as_last_resort_and_write_side_notes_truncate_no_text() {
        val content = "正文" + (1..6).joinToString("") { bigImage(400_000) }
        val dropped = InlineContentBudget.compactInlineImages(
            content = content,
            maxRowBytes = 100_000,
            compress = { _, _ -> bigImage(400_000) },
            dropImagesWhenStillOver = true
        )
        assertFalse(InlineContentBudget.exceedsRowBudget(dropped, 100_000))
        assertTrue(dropped, dropped.contains("正文"))
        assertEquals(0, InlineContentBudget.INLINE_IMAGE_REGEX.findAll(dropped).count())

        val textOnly = "汉".repeat(200_000)
        val untouched = InlineContentBudget.compactInlineImages(
            content = textOnly,
            maxRowBytes = 100_000,
            compress = { _, _ -> null }
        )
        assertEquals("笔记侧不截正文", textOnly, untouched)

        val label = "\n\n[内容过长，已截断]"
        val truncated = InlineContentBudget.compactInlineImages(
            content = textOnly,
            maxRowBytes = 100_000,
            compress = { _, _ -> null },
            truncateTextWhenStillOver = true
        )
        // 截断标记本身也占预算，正文只能取 (预算 - 标记字节) / 3 个汉字。
        assertEquals((100_000 - InlineContentBudget.utf8Bytes(label)) / 3 + label.length, truncated.length)
        assertTrue(truncated.endsWith(label))
        assertFalse(InlineContentBudget.exceedsRowBudget(truncated, 100_000))
    }

    @Test
    fun broken_image_is_labelled_instead_of_left_unreadable() {
        val content = "正文" + bigImage(1_000_000)
        val out = InlineContentBudget.compactInlineImages(
            content = content,
            maxRowBytes = 100_000,
            compress = { _, _ -> null }
        )
        assertTrue(out, out.contains("[图片已损坏]"))
        assertFalse(InlineContentBudget.INLINE_IMAGE_REGEX.containsMatchIn(out))
    }
}
