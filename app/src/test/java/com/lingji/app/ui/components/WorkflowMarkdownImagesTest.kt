package com.lingji.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 图示残片清理：删坏占位符时必须整段移除 data URI，避免 base64 铺进编辑框导致卡死。
 */
class WorkflowMarkdownImagesTest {

    private val image = "![图示](data:image/jpeg;base64,AAAA)"

    @Test
    fun `完整图示原样保留`() {
        val text = "#描述\n$image\n结束"
        assertEquals(text, WorkflowMarkdownImages.removeBroken(text))
    }

    @Test
    fun `退格删掉右括号后整段图示被移除`() {
        val text = "#描述\n${image.dropLast(1)}"
        assertEquals("#描述\n", WorkflowMarkdownImages.removeBroken(text))
    }

    @Test
    fun `删掉感叹号后残留的图示也被移除`() {
        val text = "#描述\n${image.drop(1)}"
        assertEquals("#描述\n", WorkflowMarkdownImages.removeBroken(text))
    }

    @Test
    fun `多个图示中只有删坏的那个被移除`() {
        val text = "$image\n正文\n${image.dropLast(1)}"
        assertEquals("$image\n正文\n", WorkflowMarkdownImages.removeBroken(text))
    }

    @Test
    fun `没有图示的文本保持不变`() {
        val text = "#描述\ndata:image 只是正文里的一段说明"
        assertEquals(text, WorkflowMarkdownImages.removeBroken(text))
    }
}
