package com.lingji.desktop.ui.glass

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import org.jetbrains.skia.FilterBlurMode
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.MaskFilter
import org.jetbrains.skia.Paint
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import kotlin.math.max
import kotlin.math.roundToInt
import org.jetbrains.skia.Rect as SkRect

/** 与 Android 端一致的暖白纸色，用于玻璃降级兜底。 */
private val GlassPaper = Color(0xFFFDFBF7)

enum class GlassMode {
    /** 真折射：圆角距离场法线 + 位移采样 + RGB 三通道色散 + 菲涅尔边缘。 */
    REFRACT,

    /** 真高斯：同一套真实背景采样与模糊，但位移为 0（没有折射/色散）。 */
    GAUSS,

    /** 降级：完全不采样背景，半透明纸色 + 噪点（对应 Android <12 的兜底）。 */
    FALLBACK
}

/**
 * SkSL 液态玻璃着色器（移植自 glass-spike/desktop-hifi）。
 *
 * 思路：
 *  - `uBackdrop` 是真实捕获并已做高斯模糊的背景图（child shader）；
 *  - 用圆角盒 SDF 得到像素到边缘的距离与法线，靠近边缘的一圈按法线方向
 *    位移采样坐标，模拟厚玻璃边缘的折射透镜；
 *  - R/G/B 使用不同位移量，产生轻微色散；
 *  - 用距离场做菲涅尔边缘高光/暗边，而不是手绘内阴影。
 */
object GlassShader {
    private const val SRC = """
uniform shader uBackdrop;
uniform float2 uCenter;
uniform float2 uHalf;
uniform float uCorner;
uniform float uLens;
uniform float uRim;
uniform float uRefract;
uniform float uAberr;
uniform float uFocus;
uniform float uSweep;
uniform float uSat;
uniform float uTint;
uniform int uRaw;
uniform int uDark;
uniform float2 uRegion;

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

float3 saturate3(float3 c, float s) {
    float l = dot(c, float3(0.2126, 0.7152, 0.0722));
    return mix(float3(l), c, s);
}

half4 main(float2 coord) {
    float2 p = coord - uCenter;
    float d = sdRoundBox(p, uHalf, uCorner);
    float edge = -d;
    float mask = smoothstep(0.75, -0.75, d);
    if (mask <= 0.0) {
        return half4(0.0);
    }
    if (uRaw > 0) {
        if (uRaw == 11) {
            half4 raw = uBackdrop.eval(coord);
            return half4(raw.rgb, raw.a * mask);
        }
        if (uRaw == 12) {
            half4 raw = uBackdrop.eval(float2(uRegion.x - coord.x, uRegion.y - coord.y));
            return half4(raw.rgb, raw.a * mask);
        }
        if (uRaw == 13) {
            half4 raw = uBackdrop.eval(float2(coord.x, uRegion.y - coord.y));
            return half4(raw.rgb, raw.a * mask);
        }
        if (uRaw == 14) {
            half4 raw = uBackdrop.eval(float2(uRegion.x - coord.x, coord.y));
            return half4(raw.rgb, raw.a * mask);
        }
        if (uRaw == 15) {
            half4 raw = uBackdrop.eval(coord * 0.5);
            return half4(raw.rgb, raw.a * mask);
        }
        if (uRaw == 16) {
            return half4(1.0, 0.0, 1.0, 1.0);
        }
        if (uRaw == 17) {
            return half4(coord.x / 800.0, coord.y / 800.0, 0.0, 1.0);
        }
    }

    // 圆角盒距离场的外法线（有限差分）。
    float e = 1.0;
    float2 n = float2(
        sdRoundBox(p + float2(e, 0.0), uHalf, uCorner) - sdRoundBox(p - float2(e, 0.0), uHalf, uCorner),
        sdRoundBox(p + float2(0.0, e), uHalf, uCorner) - sdRoundBox(p - float2(0.0, e), uHalf, uCorner)
    );
    n = normalize(n + float2(1e-6, 1e-6));

    // 边缘透镜带：越靠近边缘位移越强，内部为 0。
    float lens = 1.0 - smoothstep(0.0, uLens, edge);
    float bend = lens * lens * uRefract * (0.72 + 0.28 * uFocus);
    float2 off = n * bend;
    float ab = uAberr * lens * lens;

    float3 col;
    col.r = uBackdrop.eval(coord + off + n * ab).r;
    col.g = uBackdrop.eval(coord + off).g;
    col.b = uBackdrop.eval(coord + off - n * ab).b;

    if (uRaw == 18) {
        return half4(col.rgb, 1.0);
    }
    // —— 与原型滤镜链对齐：saturate(250%) → 底色叠加 → 六层 inset → saturate(150%) ——
    col = saturate3(col, uSat);
    float3 baseTint = uDark == 1 ? float3(0.075, 0.078, 0.088) : float3(1.0, 0.985, 0.958);
    col = mix(col, baseTint, uTint + 0.03 * uFocus);

    // CSS 六层 box-shadow 的距离场校准（dT/dB/dL/dR 为到上/下/左/右内边的距离，px）。
    float dT = coord.y - (uCenter.y - uHalf.y);
    float dB = (uCenter.y + uHalf.y) - coord.y;
    float dL = coord.x - (uCenter.x - uHalf.x);
    float dR = (uCenter.x + uHalf.x) - coord.x;
    float wm = uDark == 1 ? 0.42 : 1.0;
    // L1 inset 0 1px 2px rgba(255,255,255,.95)
    float l1 = 0.95 * wm * exp(-pow(max(dT - 1.0, 0.0) / 1.6, 2.0));
    // L2 inset 0 -1px 4px rgba(0,0,0,.08)
    float l2 = 0.08 * exp(-pow(max(dB - 1.0, 0.0) / 2.8, 2.0));
    // L3 inset 0 8px 16px rgba(255,255,255,.35)
    float l3 = 0.35 * wm * exp(-pow(max(dT - 2.0, 0.0) / 11.0, 2.0));
    // L4 inset ±2px 0 8px rgba(255,255,255,.2)
    float l4l = 0.20 * wm * exp(-pow(max(dL - 2.0, 0.0) / 4.5, 2.0));
    float l4r = 0.20 * wm * exp(-pow(max(dR - 2.0, 0.0) / 4.5, 2.0));
    float3 white = float3(1.0, 0.99, 0.97);
    float wsum = l1 + l3 + l4l + l4r;
    col = 1.0 - (1.0 - col) * (1.0 - white * wsum);   // screen：近白区不提亮
    col *= 1.0 - l2;                                   // 底部暗线
    if (uRaw == 20) {
        return half4(col.rgb, 1.0);
    }
    col = saturate3(col, 1.5);

    // 真折射带来的透镜边缘微光（CSS 配方之外，但 screen 混合不会过曝）。
    float fres = pow(1.0 - smoothstep(0.0, uRim, edge), 2.4);
    float topness = clamp(0.5 - n.y * 0.5, 0.0, 1.0);
    col = 1.0 - (1.0 - col) * (1.0 - white * (fres * topness * (uDark == 1 ? 0.20 : 0.26)));
    col *= 1.0 - fres * clamp(0.5 + n.y * 0.5, 0.0, 1.0) * (uDark == 1 ? 0.16 : 0.09);

    // 聚焦时的紫色辉光（交互叠加，非 CSS）。
    float ring = pow(1.0 - smoothstep(0.0, uRim * 1.9, edge), 3.0) * uFocus * (uDark == 1 ? 0.5 : 1.0);
    col = 1.0 - (1.0 - col) * (1.0 - float3(0.58, 0.45, 0.98) * (ring * 0.09));

    // 缓慢扫过的流光（screen 混合，白区不过曝）。
    float u = (coord.x - (uCenter.x - uHalf.x)) / max(uHalf.x * 2.0, 1.0);
    float v = (coord.y - (uCenter.y - uHalf.y)) / max(uHalf.y * 2.0, 1.0);
    float diag = u * 0.85 + (1.0 - v) * 0.15;
    float band = exp(-pow((diag - (uSweep * 1.5 - 0.25)) * 3.4, 2.0));
    col = 1.0 - (1.0 - col) * (1.0 - white * (band * (0.02 + 0.02 * uFocus)));

    if (uRaw == 21) {
        return half4(col.rgb, mask);
    }
    float alpha = mask * (uDark == 1 ? 0.94 : 0.975);
    return half4(col * alpha, alpha);
}
"""

    val effect: RuntimeEffect? by lazy {
        runCatching { RuntimeEffect.makeForShader(SRC) }
            .onFailure {
                println("SkSL compile FAILED: ${it.message}")
                it.printStackTrace()
            }
            .onSuccess { println("SkSL compiled OK") }
            .getOrNull()
    }
}

/**
 * 从真实捕获的窗口位图中裁出胶囊周边区域，做真高斯模糊，再用 SkSL 透镜着色器绘制。
 *
 * @param backdrop 由 `GraphicsLayer.toImageBitmap()` 捕获的真实窗口内容。
 * @param sceneSize 捕获时场景的逻辑尺寸（px），用于位图与场景坐标换算。
 * @param bar 胶囊在场景坐标中的矩形（px）。
 * @param mode 折射 / 纯高斯 / 降级。
 */
fun DrawScope.drawLiquidGlass(
    backdrop: Image?,
    backdropWidth: Int,
    backdropHeight: Int,
    sceneSize: Size,
    bar: Rect,
    mode: GlassMode,
    blurSigma: Float,
    refractPx: Float,
    aberrationPx: Float,
    focus: Float,
    sweep: Float,
    saturation: Float,
    tint: Float,
    densityScale: Float,
    dark: Boolean = false,
    debugRawBlur: Int = 0,
) {
    if (mode == GlassMode.FALLBACK || backdrop == null) {
        drawFallbackGlass(bar)
        return
    }

    val bleed = 44f * densityScale
    val region = Rect(bar.left - bleed, bar.top - bleed, bar.right + bleed, bar.bottom + bleed)
    val rw = region.width.roundToInt().coerceAtLeast(1)
    val rh = region.height.roundToInt().coerceAtLeast(1)

    val image = backdrop
    val bmpWidth = backdropWidth
    val bmpHeight = backdropHeight
    val scaleX = bmpWidth / sceneSize.width
    val scaleY = bmpHeight / sceneSize.height

    // 胶囊外投影（CSS 的 0 8px 24px -4px rgba(0,0,0,.15)），用 Skia 模糊笔刷一次画出。
    drawIntoCanvas { canvas ->
        val native = canvas.nativeCanvas
        val shadow = Paint().apply {
            color = 0x22000000
            maskFilter = MaskFilter.makeBlur(FilterBlurMode.NORMAL, 16f * densityScale)
            isAntiAlias = true
        }
        native.save()
        native.translate(region.left, region.top)
        native.drawRRect(
            org.jetbrains.skia.RRect.makeLTRB(
                bar.left - region.left,
                bar.top - region.top + 5f * densityScale,
                bar.right - region.left,
                bar.bottom - region.top + 9f * densityScale,
                bar.height * 0.5f
            ),
            shadow
        )
        native.restore()
    }

    // ---- 真实背景采样 + 真高斯（Skia ImageFilter）----
    val blurStart = System.nanoTime()
    val surface = Surface.makeRasterN32Premul(rw, rh)
    val blurPaint = Paint().apply {
        imageFilter = ImageFilter.makeBlur(blurSigma, blurSigma, FilterTileMode.CLAMP)
        isAntiAlias = true
    }
    val sx0 = (region.left * scaleX).coerceIn(0f, bmpWidth.toFloat())
    val sy0 = (region.top * scaleY).coerceIn(0f, bmpHeight.toFloat())
    val sx1 = (region.right * scaleX).coerceIn(0f, bmpWidth.toFloat())
    val sy1 = (region.bottom * scaleY).coerceIn(0f, bmpHeight.toFloat())
    val dx0 = (sx0 / scaleX - region.left)
    val dy0 = (sy0 / scaleY - region.top)
    val dw = (sx1 - sx0) / scaleX
    val dh = (sy1 - sy0) / scaleY
    surface.canvas.drawImageRect(
        image,
        SkRect.makeLTRB(sx0, sy0, sx1, sy1),
        SkRect.makeLTRB(dx0, dy0, dx0 + dw, dy0 + dh),
        SamplingMode.LINEAR,
        blurPaint,
        true
    )
    val blurred = surface.makeImageSnapshot()
    val blurMs = (System.nanoTime() - blurStart) / 1e6

    if (debugRawBlur == 1) {
        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            native.save()
            native.translate(region.left, region.top)
            native.drawImage(blurred, 0f, 0f)
            native.restore()
        }
        return
    }

    val effect = GlassShader.effect
    if (effect == null) {
        drawBlurredFallback(blurred, region, bar, tint)
        return
    }

    // ---- SkSL：折射 + 色散 + 菲涅尔 ----
    val shaderStart = System.nanoTime()
    val builder = RuntimeShaderBuilder(effect)
    builder.uniform("uCenter", bar.center.x - region.left, bar.center.y - region.top)
    builder.uniform("uHalf", bar.width * 0.5f, bar.height * 0.5f)
    builder.uniform("uCorner", bar.height * 0.5f)
    builder.uniform("uLens", max(10f, bar.height * 0.42f))
    builder.uniform("uRim", max(6f, 10f * densityScale))
    builder.uniform("uRefract", if (mode == GlassMode.REFRACT) refractPx else 0f)
    builder.uniform("uAberr", if (mode == GlassMode.REFRACT) aberrationPx else 0f)
    builder.uniform("uFocus", focus)
    builder.uniform("uSweep", sweep)
    builder.uniform("uSat", saturation)
    builder.uniform("uTint", tint)
    builder.uniform("uRaw", debugRawBlur)
    builder.uniform("uDark", if (dark) 1 else 0)
    builder.uniform("uRegion", rw.toFloat(), rh.toFloat())
    builder.child(
        "uBackdrop",
        blurred.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, SamplingMode.LINEAR)
    )
    val shader = builder.makeShader(null)
    val paint = Paint().apply {
        this.shader = shader
        isAntiAlias = true
    }
    val shaderMs = (System.nanoTime() - shaderStart) / 1e6

    val drawStart = System.nanoTime()
    drawIntoCanvas { canvas ->
        val native = canvas.nativeCanvas
        native.save()
        native.translate(region.left, region.top)
        native.drawRect(SkRect.makeWH(rw.toFloat(), rh.toFloat()), paint)
        native.restore()
    }

    // 一道极细的外轮廓，压住着色器抗锯齿边缘（不是内阴影，只是 0.8px 描边）。
    val stroke = 0.8f * densityScale
    translate(region.left, region.top) {
        drawRoundRect(
            color = Color.White.copy(alpha = if (dark) 0.16f + 0.10f * focus else 0.30f + 0.20f * focus),
            topLeft = androidx.compose.ui.geometry.Offset(bar.left - region.left, bar.top - region.top),
            size = Size(bar.width, bar.height),
            cornerRadius = CornerRadius(bar.height * 0.5f),
            style = Stroke(width = stroke)
        )
    }
    val drawMs = (System.nanoTime() - drawStart) / 1e6

    GlassPerf.report(blurMs, shaderMs, drawMs)
}

private fun DrawScope.drawBlurredFallback(
    blurred: Image,
    region: Rect,
    bar: Rect,
    tint: Float
) {
    val shader = blurred.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, SamplingMode.LINEAR)
    drawIntoCanvas { canvas ->
        val native = canvas.nativeCanvas
        native.save()
        native.translate(bar.left, bar.top)
        native.clipRRect(
            org.jetbrains.skia.RRect.makeLTRB(
                0f, 0f, bar.width, bar.height, bar.height * 0.5f
            ),
            true
        )
        val p = Paint().apply { this.shader = shader }
        native.drawRect(SkRect.makeWH(bar.width, bar.height), p)
        native.restore()
    }
    drawRoundRect(
        color = Color.White.copy(alpha = tint),
        topLeft = bar.topLeft,
        size = bar.size,
        cornerRadius = CornerRadius(bar.height * 0.5f)
    )
}

/** 无背景采样时的兜底：半透明纸色 + 细噪点。 */
fun DrawScope.drawFallbackGlass(bar: Rect) {
    val path = Path().apply {
        addRoundRect(
            androidx.compose.ui.geometry.RoundRect(
                bar,
                CornerRadius(bar.height * 0.5f)
            )
        )
    }
    clipPath(path) {
        drawRect(
            color = GlassPaper.copy(alpha = 0.94f),
            topLeft = bar.topLeft,
            size = bar.size
        )
        // 轻微噪点，避免纯色太“塑料”。
        var seed = 0x2545F491L
        val step = 5f
        var y = bar.top
        while (y < bar.bottom) {
            var x = bar.left
            while (x < bar.right) {
                seed = seed * 6364136223846793005L + 1442695040888963407L
                val v = ((seed ushr 40) and 0xFF).toInt() / 255f
                drawRect(
                    color = Color.White.copy(alpha = 0.02f + v * 0.03f),
                    topLeft = androidx.compose.ui.geometry.Offset(x, y),
                    size = Size(step, step)
                )
                x += step
            }
            y += step
        }
    }
}

/** 玻璃绘制各阶段耗时（捕获 / 模糊+投影 / 着色器构建 / 绘制），供日志与自动化观察。 */
object GlassPerf {
    @Volatile var captureMs = 0.0; private set
    @Volatile var blurMs = 0.0; private set
    @Volatile var shaderMs = 0.0; private set
    @Volatile var drawMs = 0.0; private set
    @Volatile var captures = 0L; private set
    @Volatile var draws = 0L; private set

    fun reportCapture(ms: Double) {
        captureMs = ema(captureMs, ms, captures == 0L)
        captures++
    }

    fun report(blur: Double, shader: Double, draw: Double) {
        val first = draws == 0L
        blurMs = ema(blurMs, blur, first)
        shaderMs = ema(shaderMs, shader, first)
        drawMs = ema(drawMs, draw, first)
        draws++
    }

    private fun ema(old: Double, v: Double, first: Boolean) = if (first) v else old * 0.85 + v * 0.15

    fun summary(): String = String.format(
        "capture avg %.2fms (n=%d), blur+shadow avg %.2fms, shader-build avg %.2fms, draw-submit avg %.2fms (n=%d)",
        captureMs, captures, blurMs, shaderMs, drawMs, draws
    )
}
