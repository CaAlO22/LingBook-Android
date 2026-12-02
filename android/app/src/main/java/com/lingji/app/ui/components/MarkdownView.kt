package com.lingji.app.ui.components

import android.graphics.Rect
import android.text.Spanned
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.TextView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.ext.latex.JLatexMathPlugin
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.image.AsyncDrawable
import io.noties.markwon.image.AsyncDrawableSpan
import io.noties.markwon.image.ImageSizeResolverDef
import io.noties.markwon.image.ImagesPlugin
import io.noties.markwon.image.data.DataUriSchemeHandler
import io.noties.markwon.inlineparser.MarkwonInlineParser
import io.noties.markwon.inlineparser.MarkwonInlineParserPlugin
import kotlin.math.hypot
import kotlin.math.roundToInt

@Composable
fun MarkdownView(
    markdown: String,
    modifier: Modifier = Modifier,
    textColor: Color? = null,
    textSizeSp: Float? = null,
    alignEnd: Boolean = false,
    /** agent 气泡文字选择：启用原生选择手柄与系统复制浮层。 */
    selectable: Boolean = false,
    onTextViewReady: ((TextView) -> Unit)? = null,
    onImageClick: ((String, Int) -> Unit)? = null,
    maxImageHeightPx: Int? = null,
    limitImageHeight: ((imageWidth: Int, imageHeight: Int) -> Boolean)? = null
) {
    val context = LocalContext.current
    val currentOnImageClick = rememberUpdatedState(onImageClick)
    // HTML 先清洗再渲染：禁用脚本/事件属性/危险链接，代码围栏原样保留。
    val safeMarkdown = remember(markdown) { MarkdownHtmlSupport.sanitizeMarkdown(markdown) }
    val markwon = remember(context, maxImageHeightPx, limitImageHeight) {
        val inlineParserBuilder = MarkwonInlineParser.factoryBuilderNoDefaults()
        inlineParserBuilder.addInlineProcessor(BackslashLatexInlineProcessor())
        inlineParserBuilder.includeDefaults()
        inlineParserBuilder.addInlineProcessor(DollarLatexInlineProcessor())

        val builder = Markwon.builder(context)
            .usePlugin(
                ImagesPlugin.create { plugin ->
                    plugin.addSchemeHandler(DataUriSchemeHandler.create())
                }
            )
            .usePlugin(TablePlugin.create(context))
            .usePlugin(MarkwonInlineParserPlugin.create(inlineParserBuilder))
            .usePlugin(JLatexMathPlugin.create(48f) { it.inlinesEnabled(true) })
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(MarkdownHtmlSupport.createPlugin())

        if (maxImageHeightPx != null && maxImageHeightPx > 0) {
            builder.usePlugin(MaxImageHeightPlugin(maxImageHeightPx, limitImageHeight))
        }
        builder.build()
    }
    AndroidView(
        factory = { ctx ->
            TextView(ctx).also { textView ->
                var candidate: AsyncDrawableSpan? = null
                var downX = 0f
                var downY = 0f
                val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
                textView.setOnTouchListener { view, event ->
                    val callback = currentOnImageClick.value
                    if (callback == null) return@setOnTouchListener false
                    val touchedSpan = asyncDrawableAt(textView, event.x, event.y)
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            candidate = touchedSpan
                            downX = event.x
                            downY = event.y
                            false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (hypot(event.x - downX, event.y - downY) > touchSlop) {
                                candidate = null
                            }
                            false
                        }
                        MotionEvent.ACTION_UP -> {
                            val clicked = candidate
                            candidate = null
                            if (clicked != null && touchedSpan === clicked) {
                                val text = textView.text as? Spanned
                                val ordinal = text?.asyncDrawableOrdinal(clicked) ?: -1
                                if (ordinal >= 0) {
                                    callback(clicked.drawable.destination, ordinal)
                                    view.performClick()
                                    true
                                } else {
                                    false
                                }
                            } else {
                                false
                            }
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            candidate = null
                            false
                        }
                        else -> false
                    }
                }
            }
        },
        update = { textView ->
            markwon.setMarkdown(textView, safeMarkdown)
            if (textColor != null) textView.setTextColor(textColor.toArgb())
            if (textSizeSp != null) textView.textSize = textSizeSp
            textView.gravity = if (alignEnd) Gravity.END else Gravity.START
            // 放在 setMarkdown 之后：选择模式会接管 movement method
            textView.setTextIsSelectable(selectable)
            onTextViewReady?.invoke(textView)
        },
        modifier = modifier
    )
}

private class MaxImageHeightResolver(
    private val maxHeightPx: Int,
    private val shouldLimit: ((Int, Int) -> Boolean)?
) : ImageSizeResolverDef() {
    override fun resolveImageSize(drawable: AsyncDrawable): Rect {
        if (!drawable.hasResult()) return Rect(0, 0, 1, 1)
        val base = super.resolveImageSize(drawable)
        val width = base.width()
        val height = base.height()
        val result = drawable.result
        val limit = shouldLimit?.invoke(result.intrinsicWidth, result.intrinsicHeight) ?: true
        if (!limit || maxHeightPx <= 0 || width <= 0 || height <= 0 || height <= maxHeightPx) {
            return base
        }

        val ratio = maxHeightPx.toFloat() / height.toFloat()
        return Rect(
            0,
            0,
            (width * ratio).roundToInt().coerceAtLeast(1),
            maxHeightPx
        )
    }
}

private class MaxImageHeightPlugin(
    maxHeightPx: Int,
    shouldLimit: ((Int, Int) -> Boolean)?
) : AbstractMarkwonPlugin() {
    private val resolver = MaxImageHeightResolver(maxHeightPx, shouldLimit)

    override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
        builder.imageSizeResolver(resolver)
    }
}

/** Markwon 的 drawable.bounds 是局部坐标，这里使用 span 起点和 baseline 换算到 Layout 坐标。 */
private fun asyncDrawableAt(textView: TextView, x: Float, y: Float): AsyncDrawableSpan? {
    val spanned = textView.text as? Spanned ?: return null
    val layout = textView.layout ?: return null
    val contentX = x - textView.totalPaddingLeft + textView.scrollX
    val contentY = y - textView.totalPaddingTop + textView.scrollY
    if (contentX < 0f || contentY < 0f) return null

    val line = layout.getLineForVertical(contentY.toInt())
    if (contentY < layout.getLineTop(line) || contentY >= layout.getLineBottom(line)) return null

    val spans = spanned.getSpans(
        layout.getLineStart(line),
        layout.getLineEnd(line),
        AsyncDrawableSpan::class.java
    )
    for (span in spans) {
        val start = spanned.getSpanStart(span)
        val end = spanned.getSpanEnd(span)
        if (start < 0 || end <= start || end > spanned.length) continue
        if (layout.getLineForOffset(start) != line) continue
        val drawable = span.drawable
        if (!drawable.hasResult()) continue
        val bounds = drawable.bounds
        if (bounds.isEmpty || bounds.width() <= 0 || bounds.height() <= 0) continue

        val spanX = layout.getPrimaryHorizontal(start)
        val translatedTop = layout.getLineBaseline(line) - bounds.bottom
        val left = spanX + bounds.left
        val top = translatedTop + bounds.top
        val right = spanX + bounds.right
        val bottom = translatedTop + bounds.bottom
        if (contentX >= left && contentX < right && contentY >= top && contentY < bottom) {
            return span
        }
    }
    return null
}

private fun Spanned.asyncDrawableOrdinal(target: AsyncDrawableSpan): Int =
    getSpans(0, length, AsyncDrawableSpan::class.java)
        .sortedBy { getSpanStart(it) }
        .indexOf(target)
