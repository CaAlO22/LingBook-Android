package com.lingji.app.data.pdf

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class PdfImportSupportTest {
    @Test
    fun titleFromFileName_removesLastExtensionAndTrimsWhitespace() {
        assertEquals("report.final", PdfImportSupport.titleFromFileName("  report.final.PDF  ", "fallback"))
        assertEquals("notes", PdfImportSupport.titleFromFileName("notes", "fallback"))
    }

    @Test
    fun titleFromFileName_usesFallbackForEmptyName() {
        assertEquals("fallback", PdfImportSupport.titleFromFileName(null, "fallback"))
        assertEquals("fallback", PdfImportSupport.titleFromFileName("   ", "fallback"))
        assertEquals("fallback", PdfImportSupport.titleFromFileName(".pdf", "fallback"))
    }

    @Test
    fun pageTitle_usesOneBasedPageNumber() {
        assertEquals("第 3 页", PdfImportSupport.pageTitle(3, "第 %1\$d 页"))
    }

    @Test
    fun renderSize_capsPortraitAndLandscapePagesWithoutDistortion() {
        assertEquals(PdfImportSupport.RenderSize(1440, 1920), PdfImportSupport.renderSize(1200, 1600))
        assertEquals(PdfImportSupport.RenderSize(1440, 720), PdfImportSupport.renderSize(2000, 1000))
    }

    @Test
    fun renderSize_neverReturnsZeroDimension() {
        assertEquals(PdfImportSupport.RenderSize(1, 2400), PdfImportSupport.renderSize(1, 2000))
    }

    @Test
    fun pageFileName_preservesNumericPageOrder() {
        assertEquals("page-00000002.jpg", PdfImportSupport.pageFileName(2))
        assertTrue(PdfImportSupport.pageFileName(2) < PdfImportSupport.pageFileName(10))
    }

    @Test
    fun jpegMarkdown_usesRenderableDataUriAndRoundTripsBytes() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val markdown = PdfImportSupport.jpegMarkdown("第 1 页", bytes)
        assertTrue(markdown.startsWith("![第 1 页](data:image/jpeg;base64,"))
        assertTrue(markdown.endsWith(")"))
        val encoded = markdown.substringAfter("base64,").removeSuffix(")")
        assertArrayEquals(bytes, Base64.getDecoder().decode(encoded))
    }

    @Test
    fun jpegMarkdownLength_matchesGeneratedMarkdownLength() {
        val bytes = ByteArray(1024) { it.toByte() }
        val markdown = PdfImportSupport.jpegMarkdown("PDF 页面", bytes)
        assertEquals(
            markdown.length,
            PdfImportSupport.jpegMarkdownLength("PDF 页面", bytes.size)
        )
    }
}
