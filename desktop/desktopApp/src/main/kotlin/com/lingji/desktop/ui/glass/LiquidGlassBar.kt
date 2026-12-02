package com.lingji.desktop.ui.glass

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive
import org.jetbrains.skia.Image as SkiaImage

/**
 * 质量档位：控制背景捕获频率与边缘效果（与 glass-spike/desktop-hifi 一致）。
 *
 * - [HIGH]：每 2 帧捕获 + SDF 折射色散，观感最佳；
 * - [MEDIUM]：每 4 帧捕获 + 折射，移动/动画场景更省；
 * - [LOW]：每 8 帧捕获 + 纯高斯（无折射），低端 GPU 或大窗口降级。
 */
enum class GlassQuality(val captureEvery: Int, val mode: GlassMode) {
    HIGH(2, GlassMode.REFRACT),
    MEDIUM(4, GlassMode.REFRACT),
    LOW(8, GlassMode.GAUSS),
}

/**
 * 液态玻璃参数。
 *
 * @param blurRadius 背景高斯模糊半径（CSS `backdrop-filter: blur(15px)` 对应 15.dp）。
 * @param refraction 边缘折射位移（像素），0 即关闭透镜效果。
 * @param dispersion R/G/B 分通道偏移量，0 即无色散。
 * @param saturation 背景饱和度（CSS 250% → 2.5f）。
 * @param tint 玻璃底色叠加强度（CSS `rgba(255,255,255,0.25)` → 0.25f）。
 * @param darkMode 深色模式：深色底色、弱化内高光、降低描边与阴影亮度。
 * @param quality 性能档位，见 [GlassQuality]。
 */
data class LiquidGlassStyle(
    val blurRadius: Dp = 15.dp,
    val refraction: Dp = 13.dp,
    val dispersion: Dp = 1.15.dp,
    val saturation: Float = 2.6f,
    val tint: Float = 0.22f,
    val darkMode: Boolean = false,
    val quality: GlassQuality = GlassQuality.MEDIUM,
)

/**
 * 可复用的液态玻璃胶囊容器：在 [bar] 位置绘制玻璃面，[content] 悬浮其上。
 *
 * 使用方只需提供：
 *  1. 真实窗口内容的捕获结果 [backdrop]（见 [rememberGlassBackdrop]）；
 *  2. 场景逻辑尺寸 [sceneSize] 与胶囊矩形 [bar]（px，与捕获内容同一坐标系）。
 */
@Composable
fun LiquidGlassBar(
    backdrop: SkiaImage?,
    sceneSize: Size,
    bar: Rect,
    style: LiquidGlassStyle,
    modifier: Modifier = Modifier,
    focus: Float = 0f,
    sweep: Float = 0.58f,
    mode: GlassMode = style.quality.mode,
    content: @Composable BoxScope.() -> Unit,
) {
    val density = LocalDensity.current
    Box(modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            drawLiquidGlass(
                backdrop = backdrop,
                backdropWidth = backdrop?.width ?: 0,
                backdropHeight = backdrop?.height ?: 0,
                sceneSize = sceneSize,
                bar = bar,
                mode = mode,
                blurSigma = style.blurRadius.toPx() * 0.92f,
                refractPx = style.refraction.toPx(),
                aberrationPx = style.dispersion.toPx(),
                focus = focus,
                sweep = sweep,
                saturation = style.saturation,
                tint = style.tint,
                densityScale = density.density,
                dark = style.darkMode,
            )
        }
        val barWidth = with(density) { bar.width.toDp() }
        val barHeight = with(density) { bar.height.toDp() }
        Box(
            Modifier
                .offset { IntOffset(bar.left.toInt(), bar.top.toInt()) }
                .size(barWidth, barHeight)
                .clip(RoundedCornerShape(percent = 50))
        ) {
            content()
        }
    }
}

/**
 * 背景捕获句柄：把 [layer] 记录到场景内容上，并异步回读为位图。
 *
 * @param layer 通过 [rememberGraphicsLayer] 创建。
 * @param image 最近一帧捕获结果，供 [LiquidGlassBar] 采样。
 */
class GlassBackdrop internal constructor(
    val layer: GraphicsLayer,
    val image: State<SkiaImage?>,
)

/**
 * 创建背景捕获：调用方把 [GlassBackdrop.modifier] 挂到“被玻璃映照”的场景层上。
 *
 * 例：
 * ```
 * val glass = rememberGlassBackdrop(style.quality.captureEvery)
 * Box(Modifier.fillMaxSize().then(glass.modifier)) { SceneContent() }
 * LiquidGlassBar(glass.image.value, sceneSize, barRect, style) { InputRow() }
 * ```
 */
@Composable
fun rememberGlassBackdrop(captureEvery: Int = 2): GlassBackdrop {
    val layer = rememberGraphicsLayer()
    val image = remember { mutableStateOf<SkiaImage?>(null) }
    LaunchedEffect(layer, captureEvery) {
        var frame = 0
        while (isActive) {
            withFrameNanos { }
            if (frame % captureEvery.coerceAtLeast(1) == 0) {
                val t0 = System.nanoTime()
                val bitmap = runCatching { layer.toImageBitmap() }.getOrNull()
                GlassPerf.reportCapture((System.nanoTime() - t0) / 1e6)
                if (bitmap != null) image.value = SkiaImage.makeFromBitmap(bitmap.asSkiaBitmap())
            }
            frame++
        }
    }
    return remember(layer, image) { GlassBackdrop(layer, image) }
}

/** 把 [GlassBackdrop] 记录到当前内容上并同步上屏。 */
val GlassBackdrop.modifier: Modifier
    get() = Modifier.drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }
