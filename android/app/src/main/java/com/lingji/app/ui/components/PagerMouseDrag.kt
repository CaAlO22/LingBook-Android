package com.lingji.app.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.pager.PagerState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 信息岛：Pager 鼠标左右拖动切换分页。
 * 触摸拖动由 Pager 自身处理；这里只接管鼠标指针——模拟器/鼠标场景下 Pager 默认不响应按住拖动。
 * 若子级（Pager 或卡片长按拖拽）已消费事件则自动让位，避免双重滚动。
 */
fun Modifier.mouseDragPageSwitch(
    pagerState: PagerState,
    scope: CoroutineScope
): Modifier = pointerInput(pagerState) {
    val threshold = 48.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.type != PointerType.Mouse) return@awaitEachGesture
        val touchSlop = viewConfiguration.touchSlop
        var totalX = 0f
        var dragging = false
        var aborted = false
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (change.isConsumed) {
                aborted = true
                break
            }
            if (!change.pressed) break
            totalX += change.positionChange().x
            if (!dragging && abs(totalX) > touchSlop) {
                // 按住不动超过长按阈值后应让位给卡片拖拽排序
                if (change.uptimeMillis - down.uptimeMillis > viewConfiguration.longPressTimeoutMillis) {
                    aborted = true
                    break
                }
                dragging = true
            }
            if (dragging) change.consume()
        }
        if (dragging && !aborted && abs(totalX) >= threshold) {
            val target = pagerState.currentPage + if (totalX < 0) 1 else -1
            if (target in 0 until pagerState.pageCount) {
                scope.launch { pagerState.animateScrollToPage(target) }
            }
        }
    }
}
