package com.lingji.desktop.ui

import com.lingji.core.model.NotebookPage
import com.lingji.core.model.Subject
import com.lingji.core.model.SubjectType
import com.lingji.desktop.data.io.NotebookPdf
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

class NotebookPdfTest {
    @TempDir lateinit var dir: File

    @Test fun pdfRoundTrip() {
        val book = Subject(title = "自然观察手记", type = SubjectType.NOTEBOOK, pages = listOf(
            NotebookPage(title = "封面", content = "不导出这页"),
            NotebookPage(title = "春季物候记录", content = """
                ## 观察方法
                按固定路线步行，每周记录一次发芽和开花时间。

                - 记录气温和降水
                - 标注每次观察的日期

                | 地点 | 树种 | 温度 |
                | --- | --- | --- |
                | 北岸 | 玉兰 | 16 C |
                | 南坡 | 海棠 | 18 C |

                > 下一次回访时，比较两处花期的变化。
            """.trimIndent()),
            NotebookPage(title = "附录", content = "附录内容\n\n" + "长段落分页内容。".repeat(400))
        ))
        val target = File(dir, "物候观察.pdf")
        NotebookPdf.write(target, book, 2..3)
        Loader.loadPDF(target).use { doc ->
            assertTrue(doc.numberOfPages >= 3)
            val text = PDFTextStripper().getText(doc)
            assertContains(text, "玉兰")
            assertContains(text, "春季物候记录")
            assertFalse(text.contains("不导出这页"))
        }
        val asText = NotebookPdf.read(target, "folder", true)
        assertEquals("folder", asText.folderId)
        assertContains(asText.pages!!.first().content, "海棠")
        val images = NotebookPdf.read(target, null, false)
        assertTrue(images.pages!!.all { it.content.startsWith("![PDF ") && it.content.length < 900000 })
        val imageCopy = File(dir, "图片页.pdf")
        NotebookPdf.write(imageCopy, images, 1..1)
        Loader.loadPDF(imageCopy).use { assertTrue(it.getPage(0).resources.xObjectNames.any()) }
        val old = target.readBytes()
        assertFails { NotebookPdf.write(target, book, 3..2) }
        assertContentEquals(old, target.readBytes())
        File("build/reports/pdf-check").apply { mkdirs() }.let {
            target.copyTo(File(it, "sample.pdf"), overwrite = true)
            imageCopy.copyTo(File(it, "image.pdf"), overwrite = true)
        }
    }
}
