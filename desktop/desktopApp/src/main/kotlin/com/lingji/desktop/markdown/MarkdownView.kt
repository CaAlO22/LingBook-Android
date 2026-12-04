package com.lingji.desktop.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import javafx.application.Platform
import javafx.embed.swing.JFXPanel
import javafx.scene.Scene
import javafx.scene.web.WebView
import javax.swing.JComponent

private val Ink = Color(0xFF292524)
private val InkSoft = Color(0xFF57534E)
private val Outline = Color(0xFFE7E5E4)
private val Paper = Color(0xFFFDFBF7)
private val CodeBg = Color(0xFFF5F2EC)
private val HeaderBg = Color(0xFFF5F3EF)
private val Accent = Color(0xFF9333EA)

/** Markdown 预览：块级 Compose 渲染 + 复杂 HTML 块 JavaFX WebView 兜底。 */
@Composable
fun MarkdownView(markdown: String, modifier: Modifier = Modifier, scrollable: Boolean = true) {
    val blocks = remember(markdown) { MarkdownParser.parse(markdown) }
    val scrolling = if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier
    Column(
        modifier = modifier.fillMaxWidth().then(scrolling),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        blocks.forEach { block -> MdBlockView(block) }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun MdBlockView(block: MdBlock) {
    when (block) {
        is MdBlock.Heading -> Text(
            text = block.text,
            color = Ink,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
            fontSize = when (block.level) {
                1 -> 27.sp
                2 -> 22.sp
                3 -> 18.sp
                else -> 16.sp
            },
            lineHeight = when (block.level) {
                1 -> 38.sp
                2 -> 32.sp
                else -> 26.sp
            },
            modifier = Modifier.padding(top = if (block.level <= 2) 6.dp else 2.dp),
        )

        is MdBlock.Paragraph -> Text(
            text = block.text,
            color = Ink,
            fontSize = 15.sp,
            lineHeight = 25.sp,
        )

        is MdBlock.Quote -> Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFFF7F4EE))
                .padding(start = 12.dp),
        ) {
            Box(
                Modifier
                    .width(3.dp)
                    .height(40.dp)
                    .padding(vertical = 8.dp)
                    .background(Accent, RoundedCornerShape(2.dp)),
            )
            Text(
                text = block.text,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                color = InkSoft,
                fontSize = 14.sp,
                lineHeight = 23.sp,
            )
        }

        is MdBlock.CodeBlock -> Column(Modifier.fillMaxWidth()) {
            if (block.language.isNotBlank()) {
                Text(
                    block.language,
                    fontSize = 11.sp,
                    color = InkSoft,
                    modifier = Modifier.padding(bottom = 4.dp),
                    fontFamily = FontFamily.Monospace,
                )
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(CodeBg)
                    .border(1.dp, Outline, RoundedCornerShape(8.dp))
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp),
            ) {
                Text(
                    block.code,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                    color = Color(0xFF3F3A34),
                )
            }
        }

        is MdBlock.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            block.items.forEach { item ->
                Row(Modifier.padding(start = (item.depth * 18).dp)) {
                    Text(
                        text = item.number?.let { "$it." } ?: "•",
                        color = Accent,
                        fontSize = 14.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.width(26.dp),
                        textAlign = TextAlign.End,
                    )
                    Text(
                        text = item.text,
                        color = Ink,
                        fontSize = 15.sp,
                        lineHeight = 23.sp,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
        }

        is MdBlock.TableBlock -> TableView(block)

        is MdBlock.HtmlBlock -> HtmlFallbackBlock(block.html)

        MdBlock.Divider -> HorizontalDivider(color = Outline)
    }
}

@Composable
private fun TableView(table: MdBlock.TableBlock) {
    val shape = RoundedCornerShape(8.dp)
    Column(Modifier.fillMaxWidth().clip(shape).border(1.dp, Outline, shape)) {
        Row(Modifier.background(HeaderBg)) {
            table.headers.forEachIndexed { index, header ->
                TableCell(header, isHeader = true, align = table.aligns.getOrNull(index) ?: CellAlign.LEFT)
            }
        }
        table.rows.forEach { row ->
            HorizontalDivider(color = Outline)
            Row(Modifier.background(Color.White)) {
                row.forEachIndexed { index, cell ->
                    TableCell(cell, isHeader = false, align = table.aligns.getOrNull(index) ?: CellAlign.LEFT)
                }
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.TableCell(
    text: AnnotatedString,
    isHeader: Boolean,
    align: CellAlign,
) {
    Text(
        text = text,
        modifier = Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 8.dp),
        fontSize = if (isHeader) 13.5.sp else 14.sp,
        lineHeight = 20.sp,
        fontWeight = if (isHeader) FontWeight.SemiBold else FontWeight.Normal,
        color = Ink,
        textAlign = when (align) {
            CellAlign.CENTER -> TextAlign.Center
            CellAlign.RIGHT -> TextAlign.Right
            CellAlign.LEFT -> TextAlign.Left
        },
    )
}

@Composable
private fun HtmlFallbackBlock(html: String) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "HTML 块",
                fontSize = 11.sp,
                color = Accent,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFFF3E8FF))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
            Text("JavaFX WebView 兜底渲染", fontSize = 11.sp, color = InkSoft)
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(220.dp)
                .clip(RoundedCornerShape(8.dp))
                .border(1.dp, Outline, RoundedCornerShape(8.dp))
                .background(Color.White),
        ) {
            HtmlWebView(html, Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun HtmlWebView(html: String, modifier: Modifier) {
    var failed by remember(html) { mutableStateOf(false) }
    if (failed) {
        Text(
            "HTML 块渲染不可用，已降级为纯文本",
            modifier = modifier.padding(12.dp),
            fontSize = 13.sp,
            color = InkSoft,
        )
    } else {
        SwingPanel(
            modifier = modifier,
            background = Color.White,
            factory = {
                runCatching { createWebPanel(html) }.getOrElse {
                    failed = true
                    javax.swing.JLabel("HTML 块渲染不可用")
                }
            },
        )
    }
}

private fun createWebPanel(html: String): JComponent {
    val panel = JFXPanel()
    Platform.runLater {
        runCatching {
            val view = WebView()
            view.isContextMenuEnabled = false
            view.engine.isJavaScriptEnabled = false
            val scene = Scene(view)
            panel.scene = scene
            view.engine.loadContent(wrapHtml(html), "text/html")
        }
    }
    return panel
}

private fun wrapHtml(body: String): String = """
    <!DOCTYPE html>
    <html><head><meta charset="utf-8"/>
    <style>
      html, body { margin: 0; padding: 0; background: #FFFFFF; }
      body { padding: 12px; font-family: "Microsoft YaHei UI", "Segoe UI", sans-serif;
             font-size: 13px; line-height: 1.65; color: #292524; }
      table { border-collapse: collapse; }
      td, th { border: 1px solid #E7E5E4; padding: 4px 8px; }
      pre { background: #F5F2EC; padding: 8px; border-radius: 6px; }
      code { font-family: Consolas, monospace; }
    </style></head>
    <body>$body</body></html>
""".trimIndent()
