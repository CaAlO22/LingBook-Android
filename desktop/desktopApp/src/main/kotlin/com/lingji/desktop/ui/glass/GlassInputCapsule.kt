package com.lingji.desktop.ui.glass

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.desktop.ui.Accent
import com.lingji.desktop.ui.Ink
import com.lingji.desktop.ui.InkSoft
import com.lingji.desktop.ui.NativeImeTextField
import kotlinx.coroutines.isActive
import org.jetbrains.skia.Image as SkiaImage
import java.awt.Window

/**
 * 液态玻璃胶囊输入框（M5）：玻璃面板来自 glass-spike/desktop-hifi 的
 * SkSL 折射实现，文字输入继续走 [NativeImeTextField]（独立进程原生 IME）。
 *
 * 兼容取舍：Compose 侧只画镜像文字；真正吃键盘与微软拼音候选窗的是独立
 * Swing helper 窗口。为了不遮住玻璃本体，helper 窗口打开时被放在胶囊上方
 * （[openOffsetYDp]），胶囊保持可见并实时镜像输入内容。
 */
@Composable
fun GlassInputCapsule(
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: (String) -> Unit,
    ownerWindow: Window,
    backdrop: SkiaImage?,
    sceneSize: Size,
    bar: Rect,
    modifier: Modifier = Modifier,
    placeholder: String = "输入知识碎片，Enter 快速记录",
    style: LiquidGlassStyle = LiquidGlassStyle(quality = GlassQuality.MEDIUM),
    openSignal: Int = 0,
    onOpenChanged: (Boolean) -> Unit = {},
    onEvent: (String) -> Unit = {},
) {
    var focused by remember { mutableStateOf(false) }
    val focus by animateFloatAsState(
        targetValue = if (focused) 1f else 0f,
        animationSpec = tween(380, easing = FastOutSlowInEasing),
        label = "glass-focus",
    )

    // 仅在聚焦时推进流光相位，空闲时保持静止，避免无谓的逐帧重组。
    var sweep by remember { mutableFloatStateOf(0.58f) }
    LaunchedEffect(focused) {
        if (!focused) return@LaunchedEffect
        val start = withFrameNanos { it }
        while (isActive) {
            val now = withFrameNanos { it }
            sweep = (((now - start) / 1_000_000_000f) / 4.8f) % 1f
        }
    }

    LiquidGlassBar(
        backdrop = backdrop,
        sceneSize = sceneSize,
        bar = bar,
        style = style,
        modifier = modifier,
        focus = focus,
        sweep = sweep,
    ) {
        Box(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxSize().padding(start = 22.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SparkleGlyph(
                    active = focused || value.isNotEmpty(),
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(6.dp))
                NativeImeTextField(
                    value = value,
                    onValueChange = onValueChange,
                    ownerWindow = ownerWindow,
                    singleLine = true,
                    placeholder = placeholder,
                    height = 44.dp,
                    modifier = Modifier.weight(1f),
                    openSignal = openSignal,
                    chrome = false,
                    ghostWindow = true,
                    mirrorCaret = true,
                    textStyle = TextStyle(color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    placeholderColor = InkSoft.copy(alpha = 0.80f),
                    openOffsetYDp = -82f,
                    onOpenChanged = { open ->
                        focused = open
                        onOpenChanged(open)
                    },
                    onEvent = onEvent,
                    onSubmit = { text ->
                        val trimmed = text.trim()
                        if (trimmed.isNotEmpty()) onSubmit(trimmed)
                    },
                )
                Spacer(Modifier.width(4.dp))
                SendButton(onClick = {
                    val trimmed = value.trim()
                    if (trimmed.isNotEmpty()) onSubmit(trimmed)
                })
            }
            // 轻量聚焦反馈：极细内高光描边，随 focus 渐入，不遮挡玻璃折射。
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(1.dp)
                    .border(
                        1.dp,
                        Color.White.copy(alpha = 0.10f + 0.30f * focus),
                        RoundedCornerShape(percent = 50),
                    )
            )
        }
    }
}

/** 四角星 + 小星，与 Web / Android 输入胶囊的 sparkle 一致。 */
@Composable
private fun SparkleGlyph(active: Boolean, modifier: Modifier = Modifier) {
    val color = if (active) Accent.copy(alpha = 0.88f) else InkSoft.copy(alpha = 0.78f)
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f
        val path = Path().apply {
            moveTo(cx, 0f)
            quadraticBezierTo(cx + w * 0.07f, cy - h * 0.07f, w, cy)
            quadraticBezierTo(cx + w * 0.07f, cy + h * 0.07f, cx, h)
            quadraticBezierTo(cx - w * 0.07f, cy + h * 0.07f, 0f, cy)
            quadraticBezierTo(cx - w * 0.07f, cy - h * 0.07f, cx, 0f)
            close()
        }
        drawPath(path, color)
        val small = Path().apply {
            val sx = w * 0.86f
            val sy = h * 0.14f
            val r = w * 0.11f
            moveTo(sx, sy - r)
            quadraticBezierTo(sx + r * 0.3f, sy - r * 0.3f, sx + r, sy)
            quadraticBezierTo(sx + r * 0.3f, sy + r * 0.3f, sx, sy + r)
            quadraticBezierTo(sx - r * 0.3f, sy + r * 0.3f, sx - r, sy)
            quadraticBezierTo(sx - r * 0.3f, sy - r * 0.3f, sx, sy - r)
            close()
        }
        drawPath(small, color)
    }
}

@Composable
private fun SendButton(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(Ink.copy(alpha = 0.92f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(16.dp)) {
            val stroke = 1.9.dp.toPx()
            drawLine(
                color = Color.White.copy(alpha = 0.95f),
                start = Offset(size.width / 2f, size.height * 0.84f),
                end = Offset(size.width / 2f, size.height * 0.18f),
                strokeWidth = stroke,
            )
            drawLine(
                color = Color.White.copy(alpha = 0.95f),
                start = Offset(size.width * 0.24f, size.height * 0.42f),
                end = Offset(size.width / 2f, size.height * 0.16f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = Color.White.copy(alpha = 0.95f),
                start = Offset(size.width * 0.76f, size.height * 0.42f),
                end = Offset(size.width / 2f, size.height * 0.16f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}
