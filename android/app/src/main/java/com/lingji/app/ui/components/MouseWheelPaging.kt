package com.lingji.app.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import kotlin.math.abs
import kotlin.math.sign

private const val WHEEL_IDLE_RESET_MS = 200L
private const val DEFAULT_WHEEL_COOLDOWN_MS = 350L
internal const val MOUSE_PAGE_TURN_THRESHOLD_DP = 48

class WheelPageAccumulator(
    private val thresholdPx: Float,
    private val cooldownMs: Long = DEFAULT_WHEEL_COOLDOWN_MS
) {
    init {
        require(thresholdPx > 0f)
    }

    private var accumulated = 0f
    private var cooldownUntilMs = Long.MIN_VALUE
    private var lastScrollMs = Long.MIN_VALUE

    fun onScroll(deltaX: Float, deltaY: Float, shiftPressed: Boolean, nowMs: Long): Int {
        val delta = wheelPageDelta(deltaX, deltaY, shiftPressed)
        if (delta == 0f || nowMs < cooldownUntilMs) return 0

        if (nowMs - lastScrollMs > WHEEL_IDLE_RESET_MS) accumulated = 0f
        if (accumulated != 0f && sign(delta) != sign(accumulated)) accumulated = 0f
        accumulated += delta
        lastScrollMs = nowMs

        if (abs(accumulated) < thresholdPx) return 0
        val direction = sign(accumulated).toInt()
        accumulated = 0f
        cooldownUntilMs = nowMs + cooldownMs
        return direction
    }
}

internal fun wheelPageDelta(deltaX: Float, deltaY: Float, shiftPressed: Boolean): Float = when {
    abs(deltaX) > abs(deltaY) -> deltaX
    shiftPressed && deltaY != 0f -> deltaY
    else -> 0f
}

internal fun mouseDragPageDirection(deltaX: Float): Int = -sign(deltaX).toInt()

@Composable
fun Modifier.mouseWheelPageTurn(
    enabled: Boolean,
    canTurnPage: (Int) -> Boolean = { true },
    onTurnPage: (Int) -> Unit
): Modifier {
    if (!enabled) return this
    val currentCanTurn by rememberUpdatedState(canTurnPage)
    val currentOnTurn by rememberUpdatedState(onTurnPage)
    return pointerInput(Unit) {
        val accumulator = WheelPageAccumulator(MOUSE_PAGE_TURN_THRESHOLD_DP.dp.toPx())
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Scroll) continue
                val delta = event.changes.fold(Offset.Zero) { acc, change -> acc + change.scrollDelta }
                if (delta == Offset.Zero) continue
                val direction = sign(wheelPageDelta(delta.x, delta.y, event.keyboardModifiers.isShiftPressed))
                if (direction == 0f || !currentCanTurn(direction.toInt())) continue

                val now = System.currentTimeMillis()
                val turn = accumulator.onScroll(
                    deltaX = delta.x,
                    deltaY = delta.y,
                    shiftPressed = event.keyboardModifiers.isShiftPressed,
                    nowMs = now
                )
                if (turn != 0) currentOnTurn(turn)
                // 接管横向/Shift 滚轮，避免 Pager 内建滚轮与自研通道同时响应。
                event.changes.forEach { it.consume() }
            }
        }
    }
}

@Composable
fun Modifier.mouseDragPageTurn(
    enabled: Boolean,
    canTurnPage: (Int) -> Boolean = { true },
    onTurnPage: (Int) -> Unit
): Modifier {
    if (!enabled) return this
    val currentCanTurn by rememberUpdatedState(canTurnPage)
    val currentOnTurn by rememberUpdatedState(onTurnPage)
    return pointerInput(Unit) {
        val threshold = MOUSE_PAGE_TURN_THRESHOLD_DP.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.type != PointerType.Mouse || !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            var total = Offset.Zero
            var direction = 0
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (change.changedToUpIgnoreConsumed()) {
                    if (direction != 0 && currentCanTurn(direction)) {
                        change.consume()
                        currentOnTurn(direction)
                    }
                    break
                }
                if (!change.pressed) continue
                total += change.positionChange()
                if (direction == 0 && abs(total.x) >= threshold && abs(total.x) > abs(total.y)) {
                    direction = mouseDragPageDirection(total.x)
                }
                if (direction != 0 && currentCanTurn(direction)) change.consume()
            }
        }
    }
}
