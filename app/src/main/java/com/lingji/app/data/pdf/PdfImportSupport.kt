package com.lingji.app.data.pdf

import java.util.Base64
import java.util.Locale

/** PDF 导入过程中不依赖 Android Framework 的纯逻辑，便于本地单元测试。 */
internal object PdfImportSupport {
    const val MAX_RENDER_WIDTH = 1440
    const val MAX_RENDER_HEIGHT = 2400
    const val JPEG_QUALITY = 82
    const val MAX_IMPORTED_PAGE_CONTENT_CHARS = 1_200_000

    data class RenderSize(val width: Int, val height: Int)

    fun titleFromFileName(fileName: String?, fallback: String): String {
        val trimmed = fileName?.trim().orEmpty()
        if (trimmed.isEmpty()) return fallback
        val withoutExtension = trimmed.substringBeforeLast('.', trimmed).trim()
        return withoutExtension.ifEmpty { fallback }
    }

    fun pageTitle(pageNumber: Int, template: String): String =
        String.format(Locale.ROOT, template, pageNumber)

    fun renderSize(
        pageWidth: Int,
        pageHeight: Int,
        maxWidth: Int = MAX_RENDER_WIDTH,
        maxHeight: Int = MAX_RENDER_HEIGHT
    ): RenderSize {
        require(pageWidth > 0 && pageHeight > 0) { "PDF 页面尺寸无效" }
        require(maxWidth > 0 && maxHeight > 0) { "渲染尺寸上限无效" }
        val scale = minOf(
            maxWidth.toDouble() / pageWidth,
            maxHeight.toDouble() / pageHeight
        )
        return RenderSize(
            width = (pageWidth * scale).toInt().coerceAtLeast(1),
            height = (pageHeight * scale).toInt().coerceAtLeast(1)
        )
    }

    fun pageFileName(pageIndex: Int): String =
        String.format(Locale.ROOT, "page-%08d.jpg", pageIndex)

    fun jpegMarkdown(altText: String, bytes: ByteArray): String {
        val safeAlt = altText.replace("]", "\\]")
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return "![$safeAlt](data:image/jpeg;base64,$encoded)"
    }

    fun jpegMarkdownLength(altText: String, byteCount: Int): Int {
        require(byteCount >= 0) { "JPEG 字节数无效" }
        val safeAlt = altText.replace("]", "\\]")
        val prefix = "![$safeAlt](data:image/jpeg;base64,"
        return prefix.length + ((byteCount + 2) / 3) * 4 + 1
    }
}
