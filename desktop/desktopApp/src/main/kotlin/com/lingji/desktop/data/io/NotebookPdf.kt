package com.lingji.desktop.data.io

import com.lingji.core.model.NotebookPage
import com.lingji.core.model.Subject
import com.lingji.core.model.SubjectType
import com.lingji.desktop.markdown.MarkdownParser
import com.lingji.desktop.markdown.MdBlock
import com.lingji.desktop.ui.ChatImages
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType0Font
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.jsoup.Jsoup
import java.awt.Color
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import javax.imageio.ImageIO

/** PDF 逐页转换。每页以安卓安全行大小为上限，整批转换成功后再交给仓库事务。 */
internal object NotebookPdf {
    fun read(file: File, folder: String?, asText: Boolean, progress: (Int, Int) -> Unit = { _, _ -> }): Subject {
        Loader.loadPDF(file).use { doc ->
            require(doc.numberOfPages > 0) { "PDF 没有页面" }
            require(doc.currentAccessPermission.canExtractContent()) { "这份 PDF 不允许提取内容" }
            val renderer = PDFRenderer(doc).apply { isSubsamplingAllowed = true }
            val stripper = if (asText) PDFTextStripper().apply { sortByPosition = true } else null
            var total = 0L
            val pages = (0 until doc.numberOfPages).map { i ->
                progress(i + 1, doc.numberOfPages)
                val text = if (stripper != null) {
                    stripper.startPage = i + 1
                    stripper.endPage = i + 1
                    stripper.getText(doc).trim()
                } else ""
                val body = text.ifBlank {
                    val page = doc.getPage(i)
                    val rect = page.cropBox
                    val sideways = page.rotation % 180 != 0
                    val w = if (sideways) rect.height else rect.width
                    val h = if (sideways) rect.width else rect.height
                    require(w.isFinite() && h.isFinite() && w > 0 && h > 0) { "无效页面尺寸" }
                    val maxScale = minOf(1440f / w, 2400f / h)
                    var body = ""
                    for (ratio in listOf(1f, .78f, .58f, .42f)) {
                        val bitmap = renderer.renderImage(i, maxScale * ratio)
                        val bytes = ByteArrayOutputStream().use { buffer ->
                            check(ImageIO.write(bitmap, "jpg", buffer))
                            buffer.toByteArray()
                        }
                        bitmap.flush()
                        if (bytes.size < 670_000) {
                            body = "![PDF 第 ${i + 1} 页](data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes) + ")"
                            break
                        }
                    }
                    body.ifEmpty { error("第 ${i + 1} 页过大") }
                }
                val size = body.toByteArray().size
                require(size <= 900_000) { "第 ${i + 1} 页内容过长，请改用原貌导入" }
                total += size
                require(total <= 96L * 1024 * 1024) { "导入后超过 96 MB，请拆分 PDF 后重试" }
                NotebookPage(title = "第 ${i + 1} 页", content = body)
            }
            return Subject(title = file.nameWithoutExtension.ifBlank { "PDF 笔记" }, type = SubjectType.NOTEBOOK,
                folderId = folder, pages = pages)
        }
    }

    fun write(file: File, note: Subject, range: IntRange, progress: (Int, Int) -> Unit = { _, _ -> }) {
        val pages = if (note.type == SubjectType.NOTEBOOK) note.pages.orEmpty()
            else listOf(NotebookPage(content = LibraryIo.noteMarkdown(note)))
        require(!range.isEmpty() && range.first >= 1 && range.last <= pages.size) { "页码超出范围" }
        val temporary = Files.createTempFile(file.absoluteFile.parentFile.toPath(), "lingji-", ".pdf")
        try {
            PDDocument().use { doc ->
                doc.documentInformation.title = note.title
                doc.documentInformation.creator = "灵记"
                val layout = PdfLayout(doc, note.title)
                for (number in range) {
                    progress(number - range.first + 1, range.last - range.first + 1)
                    layout.page(pages[number - 1])
                }
                doc.save(temporary.toFile())
            }
            Files.move(temporary, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temporary) }
    }
}

private class PdfLayout(val document: PDDocument, val title: String) {
    private val fonts = File(System.getenv("WINDIR") ?: "C:/Windows", "Fonts")
    private fun font(vararg choices: String): PDType0Font {
        val path = choices.map { File(fonts, it) }.firstOrNull { it.isFile }
            ?: error("未找到中文字体，请安装等线或黑体")
        return PDType0Font.load(document, path)
    }
    private val body = font("simhei.ttf", "Deng.ttf", "simkai.ttf")
    private val heading = body
    private val green = Color(20, 116, 102)
    private val ink = Color(34, 50, 46)
    private val muted = Color(80, 102, 96)
    private val edge = 46f
    private val width = PDRectangle.A4.width - 2 * edge
    private var y = 0f
    private lateinit var canvas: PDPageContentStream

    private fun text(value: String, x: Float, baseline: Float, size: Float, font: PDType0Font, color: Color) {
        canvas.beginText()
        canvas.setFont(font, size)
        canvas.setNonStrokingColor(color)
        canvas.newLineAtOffset(x, baseline)
        canvas.showText(value)
        canvas.endText()
    }

    private fun rule() {
        canvas.setStrokingColor(Color(206, 221, 216))
        canvas.setLineWidth(.65f)
        canvas.moveTo(edge, y)
        canvas.lineTo(edge + width, y)
        canvas.stroke()
    }

    private fun sheet() {
        val page = PDPage(PDRectangle.A4)
        document.addPage(page)
        canvas = PDPageContentStream(document, page)
        y = PDRectangle.A4.height - 52f
        text("灵记    /    " + lines(title, body, 10f, width - 72).firstOrNull().orEmpty(), edge, y + 10, 10f, body, green)
        text(document.numberOfPages.toString(), edge + width - 18, 28f, 10f, body, muted)
        rule()
        y -= 25
    }

    private fun ensure(height: Float) {
        if (y - height < 46) { canvas.close(); sheet() }
    }

    private fun lines(raw: String, font: PDType0Font, size: Float, available: Float): List<String> = buildList {
        val line = StringBuilder()
        var used = 0f
        for (code in raw.replace("\t", "    ").codePoints().iterator()) {
            if (code == 10) {
                add(line.toString()); line.clear(); used = 0f
                continue
            }
            if (code < 32) continue
            val glyph = String(Character.toChars(code))
            val printable = try { font.encode(glyph); glyph } catch (_: IllegalArgumentException) { "?" }
            val length = font.getStringWidth(printable) * size / 1000f
            if (used + length > available && line.isNotEmpty()) {
                add(line.toString()); line.clear(); used = 0f
            }
            line.append(printable)
            used += length
        }
        if (line.isNotEmpty()) add(line.toString())
    }

    private fun paragraph(raw: String, size: Float = 12f, font: PDType0Font = body,
                          color: Color = ink, indent: Float = 0f) {
        val height = size * 1.6f
        val rows = lines(raw, font, size, width - indent)
        if (size >= 15f) ensure(height * minOf(rows.size, 2) + 20)
        for (line in rows) {
            ensure(height)
            text(line, edge + indent, y - size, size, font, color)
            y -= height
        }
        y -= 6
    }

    private fun picture(uri: String) {
        require(uri.length <= 28 * 1024 * 1024) { "图片过大" }
        val bitmap = ChatImages.decode(Base64.getDecoder().decode(uri.substringAfter(',')))
        val image = JPEGFactory.createFromImage(document, bitmap, .92f)
        val scale = minOf(width / bitmap.width, 650f / bitmap.height, 1f)
        val h = bitmap.height * scale
        val w = bitmap.width * scale
        ensure(h)
        canvas.drawImage(image, edge + (width - w) / 2, y - h, w, h)
        y -= h + 10
        bitmap.flush()
    }

    private fun table(block: MdBlock.TableBlock) {
        val columns = maxOf(1, block.headers.size, block.rows.maxOfOrNull { it.size } ?: 0)
        val colWidth = width / columns
        (listOf(block.headers) + block.rows).forEachIndexed { index, row ->
            val cells = row.map { lines(it.text, body, 10f, colWidth - 12) }
            val count = cells.maxOfOrNull { it.size } ?: 0
            if (count <= 40) ensure(count * 16f + 10)
            y -= 4
            for (line in 0 until count) {
                ensure(18f)
                cells.forEachIndexed { col, cell ->
                    text(cell.getOrNull(line).orEmpty(), edge + col * colWidth + 5, y - 11f, 10f, body, if (index == 0) green else ink)
                }
                y -= 16
            }
            y -= 4
            rule()
        }
        y -= 12
    }

    fun page(page: NotebookPage) {
        sheet()
        try {
            if (page.title.isNotBlank()) paragraph(page.title, 21f, heading)
            MarkdownParser.parse(page.content).forEach { block ->
                when (block) {
                    is MdBlock.Heading -> paragraph(block.text.text, if (block.level == 1) 19f else 15f, heading, green)
                    is MdBlock.Paragraph -> paragraph(block.text.text)
                    is MdBlock.Quote -> paragraph(block.text.text, 12f, body, muted, 16f)
                    is MdBlock.CodeBlock -> paragraph(block.code, 10f, body, muted, 12f)
                    is MdBlock.ListBlock -> block.items.forEach {
                        paragraph((it.number?.let { n -> "$n. " } ?: "- ") + it.text.text, indent = (it.depth.coerceAtMost(12) + 1) * 12f)
                    }
                    is MdBlock.Picture -> picture(block.uri)
                    is MdBlock.TableBlock -> table(block)
                    is MdBlock.HtmlBlock -> paragraph(Jsoup.parse(block.html).text())
                    MdBlock.Divider -> { rule(); y -= 12 }
                }
            }
        } finally { canvas.close() }
    }
}
