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
import java.util.WeakHashMap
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
            .usePlugin(StableImageSizePlugin(maxImageHeightPx, limitImageHeight))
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
            // AndroidView 的 update 每次重组都会执行；setMarkdown 会重建全部 AsyncDrawable，
            // 加载完成前图片尺寸为空，气泡高度先塌陷再撑开，在 LazyColumn 里表现为滑动跳变。
            if (appliedMarkdown.put(textView, safeMarkdown) != safeMarkdown) {
                markwon.setMarkdown(textView, safeMarkdown)
            }
            if (textColor != null) textView.setTextColor(textColor.toArgb())
            if (textSizeSp != null) textView.textSize = textSizeSp
            textView.gravity = if (alignEnd) Gravity.END else Gravity.START
            // 放在 setMarkdown 之后：选择模式会接管 movement method
            if (textView.isTextSelectable != selectable) textView.setTextIsSelectable(selectable)
            onTextViewReady?.invoke(textView)
        },
        modifier = modifier
    )
}

/** 每个 TextView 最近一次 setMarkdown 用过的文本，避免重复重建 span。 */
private val appliedMarkdown = WeakHashMap<TextView, String>()

/**
 * 图片最终尺寸缓存。Markwon 每次 setMarkdown 都会新建 AsyncDrawable，加载完成前
 * 尺寸解析结果为空，行高会先塌陷再撑开；气泡高度变化会把 LazyColumn 里它下面的
 * 所有内容整体顶走，表现为滑动时跳变。命中缓存时直接给出最终尺寸。
 */
private val knownImageSizes = object : LinkedHashMap<String, Rect>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Rect>): Boolean = size > 512
}

private fun imageSizeKey(destination: String): String =
    "${destination.length}:${destination.hashCode()}"

private class StableImageSizeResolver(
    private val maxHeightPx: Int,
    private val shouldLimit: ((Int, Int) -> Boolean)?
) : ImageSizeResolverDef() {
    override fun resolveImageSize(drawable: AsyncDrawable): Rect {
        val key = imageSizeKey(drawable.destination)
        if (!drawable.hasResult()) {
            val cached = knownImageSizes[key]
            return cached ?: super.resolveImageSize(drawable)
        }
        val base = super.resolveImageSize(drawable)
        val width = base.width()
        val height = base.height()
        val result = drawable.result
        val limit = shouldLimit?.invoke(result.intrinsicWidth, result.intrinsicHeight) ?: true
        val resolved = if (!limit || maxHeightPx <= 0 || width <= 0 || height <= 0 || height <= maxHeightPx) {
            base
        } else {
            val ratio = maxHeightPx.toFloat() / height.toFloat()
            Rect(0, 0, (width * ratio).roundToInt().coerceAtLeast(1), maxHeightPx)
        }
        knownImageSizes[key] = resolved
        return resolved
    }
}

private class StableImageSizePlugin(
    maxHeightPx: Int?,
    shouldLimit: ((Int, Int) -> Boolean)?
) : AbstractMarkwonPlugin() {
    private val resolver = StableImageSizeResolver(maxHeightPx ?: 0, shouldLimit)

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
