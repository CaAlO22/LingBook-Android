package com.lingji.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Window

/**
 * 信息岛：自绘窗口顶栏。
 *
 * 窗口去掉系统标题栏后，最小化、最大化 / 还原、关闭、拖动移动和双击最大化都在这条栏里完成。
 * 边缘缩放由 Compose 自带的无边框缩放器提供，这里不重复实现。
 */
@Composable
internal fun AppTitleBar(window: Window, state: WindowState, onClose: () -> Unit) {
    val maximized = state.placement == WindowPlacement.Maximized
    Row(Modifier.fillMaxWidth().height(36.dp).background(PaperDeep), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).fillMaxHeight()
                .windowDrag(window, enabled = !maximized)
                .pointerInput(maximized) {
                    detectTapGestures(onDoubleTap = {
                        state.placement = if (maximized) WindowPlacement.Floating else WindowPlacement.Maximized
                    })
                }
                .padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(20.dp).background(Accent, RoundedCornerShape(6.dp)), Alignment.Center) {
                Glyph(Mark.Book, Color.White, 13)
            }
            Text("灵记", Modifier.padding(start = 8.dp), color = Ink, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
        }
        ControlButton(Control.Minimize, maximized) { state.isMinimized = true }
        ControlButton(Control.Maximize, maximized) {
            state.placement = if (maximized) WindowPlacement.Floating else WindowPlacement.Maximized
        }
        ControlButton(Control.Close, maximized, onClose)
    }
}

private enum class Control { Minimize, Maximize, Close }

@Composable
private fun ControlButton(control: Control, maximized: Boolean, onClick: () -> Unit) {
    val title = when (control) {
        Control.Minimize -> "最小化"
        Control.Maximize -> if (maximized) "还原" else "最大化"
        Control.Close -> "关闭"
    }
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val danger = control == Control.Close && hover
    Box(
        Modifier.width(46.dp).fillMaxHeight()
            .background(if (danger) Color(0xFFE5484D) else if (hover) Outline.copy(.65f) else Color.Transparent)
            .pointerHoverIcon(PointerIcon.Hand)
            .semantics { contentDescription = title }
            .clickable(interactionSource = source, indication = null, onClick = onClick),
        Alignment.Center,
    ) {
        Canvas(Modifier.size(12.dp)) {
            val color = if (danger) Color.White else Ink
            val width = 1.3.dp.toPx()
            val w = size.width
            val h = size.height
            when (control) {
                Control.Minimize -> drawLine(color, Offset(0f, h / 2), Offset(w, h / 2), width, StrokeCap.Round)
                Control.Maximize -> if (maximized) {
                    drawRect(color, Offset(w * 0.35f, 0f), Size(w * 0.65f, h * 0.65f), style = Stroke(width))
                    drawRect(color, Offset(0f, h * 0.35f), Size(w * 0.65f, h * 0.65f), style = Stroke(width))
                } else {
                    drawRect(color, Offset(0.5f, 0.5f), Size(w - 1f, h - 1f), style = Stroke(width))
                }
                Control.Close -> {
                    drawLine(color, Offset(0f, 0f), Offset(w, h), width, StrokeCap.Round)
                    drawLine(color, Offset(w, 0f), Offset(0f, h), width, StrokeCap.Round)
                }
            }
        }
    }
}

/** 顶栏拖动：用屏幕坐标定位窗口，与无边框缩放器同一口径，不受界面缩放比例影响。 */
private fun Modifier.windowDrag(window: Window, enabled: Boolean): Modifier = pointerInput(window, enabled) {
    var origin = Point()
    var pointer = Point()
    detectDragGestures(
        onDragStart = {
            origin = window.location
            pointer = MouseInfo.getPointerInfo()?.location ?: origin
        },
        onDrag = { change, _ ->
            change.consume()
            val now = MouseInfo.getPointerInfo()?.location ?: return@detectDragGestures
            if (enabled) window.location = Point(origin.x + now.x - pointer.x, origin.y + now.y - pointer.y)
        },
    )
}
