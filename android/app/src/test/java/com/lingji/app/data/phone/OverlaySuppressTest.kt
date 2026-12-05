package com.lingji.app.data.phone

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 悬浮岛「临时收起 → 执行 → 恢复」策略与状态机回归。
 *
 * 守住三条线：
 * 1. 岛上有停止按钮后必须能接收点击，但手势与截图期间要真的让路；
 * 2. 恢复时机由动作本身决定（滑动按整段手势到最后一次抬起），不是固定短延时；
 * 3. 并发、异常、取消都不能把岛留在收起状态，也不能提前放回来挡住手势或录进截图。
 */
private class FakeClock(var nowMs: Long = 0L) {
    fun read(): Long = nowMs
    fun advance(ms: Long) {
        nowMs += ms
    }
}

class OverlaySuppressPolicyTest {

    @Test
    fun noSuppression_islandIsVisibleAndClickable() {
        assertEquals(IslandAppearance.Shown, OverlaySuppressPolicy.appearanceOf(emptySet()))
    }

    @Test
    fun captureSuppressions_hidesIslandAndMarkers() {
        val appearance = OverlaySuppressPolicy.appearanceOf(setOf(SuppressReason.ScreenCapture))

        // 截图里既不能出现岛，也不能出现点按圆圈/滑动轨迹
        assertFalse(appearance.islandVisible)
        assertFalse(appearance.islandTouchable)
        assertFalse(appearance.markersVisible)
    }

    @Test
    fun gestureSuppression_hidesIslandButKeepsGestureMarkers() {
        val appearance = OverlaySuppressPolicy.appearanceOf(setOf(SuppressReason.Gesture))

        // 手势期间岛必须让路（不可见、不可点），否则落在岛内的坐标会被挡住或抢走
        assertFalse(appearance.islandVisible)
        assertFalse(appearance.islandTouchable)
        // 但标注层是用户看懂这次手势的唯一反馈，且它本身是全屏穿透层，保留
        assertTrue(appearance.markersVisible)
    }

    @Test
    fun captureAndGestureTogether_takeUnionAndHideMarkers() {
        val appearance = OverlaySuppressPolicy.appearanceOf(
            setOf(SuppressReason.Gesture, SuppressReason.ScreenCapture)
        )

        assertFalse(appearance.islandVisible)
        assertFalse(appearance.markersVisible)
    }

    @Test
    fun swipeHold_coversWholeGestureNotFixedShortDelay() {
        val holdMs = OverlaySuppressPolicy.gestureHoldMs(listOf(GestureStroke(0L, 1_200L)))

        assertEquals(1_200L + OverlaySuppressPolicy.GESTURE_TAIL_MS, holdMs)
        assertTrue(
            "滑动期间的收起时长必须明显长于固定短延时",
            holdMs > OverlaySuppressPolicy.CAPTURE_SETTLE_MS
        )
    }

    @Test
    fun multiStrokeGestureHold_coversLastStrokeLift() {
        // 分段注入：按下 300ms → 拖 900ms → 再拖 1000ms，最后一段在 2200ms 才抬起
        val strokes = listOf(
            GestureStroke(0L, 300L),
            GestureStroke(300L, 900L),
            GestureStroke(1_200L, 1_000L)
        )

        assertEquals(2_200L, OverlaySuppressPolicy.gestureEndMs(strokes))
        assertEquals(2_450L, OverlaySuppressPolicy.gestureHoldMs(strokes))
    }

    @Test
    fun tapHold_onlyCoversItsOwnDuration() {
        assertEquals(
            50L + OverlaySuppressPolicy.GESTURE_TAIL_MS,
            OverlaySuppressPolicy.gestureHoldMs(listOf(GestureStroke(0L, 50L)))
        )
    }

    @Test
    fun emptyStrokeList_stillHidesForTailInsteadOfZero() {
        // 预算为 0 会让看门狗立刻误恢复，策略上必须有下限
        assertEquals(OverlaySuppressPolicy.GESTURE_TAIL_MS, OverlaySuppressPolicy.gestureHoldMs(emptyList()))
        assertTrue(OverlaySuppressPolicy.watchdogDelayMs(0L) >= OverlaySuppressPolicy.MIN_WATCHDOG_MS)
    }

    @Test
    fun bothReasonsWaitForWindowStateBeforeActing() {
        // 改窗口 flags/可见性要刷过一帧才生效，手势与截图都要先等一下
        assertTrue(OverlaySuppressPolicy.settleMs(SuppressReason.ScreenCapture) > 0L)
        assertTrue(OverlaySuppressPolicy.settleMs(SuppressReason.Gesture) > 0L)
    }
}

class OverlaySuppressStateMachineTest {

    private val clock = FakeClock()
    private val machine = OverlaySuppressStateMachine { clock.read() }

    @Test
    fun acquireThenRelease_restoresAndOnlySignalsChanges() {
        assertTrue(machine.acquire(SuppressReason.Gesture, holdMs = 500L))
        assertFalse(machine.appearance.islandVisible)

        assertTrue(machine.release(SuppressReason.Gesture))
        assertEquals(IslandAppearance.Shown, machine.appearance)
        // 一次隐藏 + 一次恢复，中间没有抖动
        assertEquals(2, machine.changeCount)
    }

    @Test
    fun sameReasonReentry_needsMatchingReleases() {
        machine.acquire(SuppressReason.Gesture, holdMs = 500L)
        machine.acquire(SuppressReason.Gesture, holdMs = 500L)

        // 第二个手势释放不能把第一个还需要的隐藏顶掉：计数减一层但仍在抑制中，外观没变
        assertFalse(machine.release(SuppressReason.Gesture))
        assertTrue(machine.isSuppressing)
        assertFalse(machine.appearance.islandVisible)
        assertEquals(1, machine.changeCount)

        // 最后一层释放才真的恢复窗口
        assertTrue(machine.release(SuppressReason.Gesture))
        assertFalse(machine.isSuppressing)
        assertEquals(IslandAppearance.Shown, machine.appearance)
        assertEquals(2, machine.changeCount)
    }

    @Test
    fun captureReleasedDuringSwipe_islandStaysSuppressed() {
        // 滑动进行中插进来一次截图
        machine.acquire(SuppressReason.Gesture, holdMs = 1_500L)
        machine.acquire(SuppressReason.ScreenCapture, holdMs = 200L)

        machine.release(SuppressReason.ScreenCapture)

        // 截图结束绝不能提前把岛放回来：滑动后半程还在路上，且截图里也不该又冒出岛
        assertEquals(setOf(SuppressReason.Gesture), machine.activeReasons())
        assertFalse(machine.appearance.islandVisible)
        assertFalse(machine.appearance.islandTouchable)

        machine.release(SuppressReason.Gesture)
        assertEquals(IslandAppearance.Shown, machine.appearance)
    }

    @Test
    fun unknownOrDoubleRelease_isSafeNoOp() {
        assertFalse(machine.release(SuppressReason.ScreenCapture))

        machine.acquire(SuppressReason.Gesture, holdMs = 500L)
        assertTrue(machine.release(SuppressReason.Gesture))
        // 释放干净后再释放一次：不改变状态，也不会把计数打成负数
        assertFalse(machine.release(SuppressReason.Gesture))
        assertFalse(machine.isSuppressing)
        assertEquals(IslandAppearance.Shown, machine.appearance)
    }

    @Test
    fun releaseAll_clearsEveryPendingSuppression() {
        machine.acquire(SuppressReason.Gesture, holdMs = 5_000L)
        machine.acquire(SuppressReason.ScreenCapture, holdMs = 5_000L)

        assertTrue(machine.releaseAll())

        assertFalse(machine.isSuppressing)
        assertEquals(IslandAppearance.Shown, machine.appearance)
        assertNull(machine.watchdogDelayMs())
        // 已经干净时再调用是空操作，不会重复刷新窗口
        assertFalse(machine.releaseAll())
    }

    @Test
    fun watchdog_doesNotExpireWhileSwipeIsStillRunning() {
        clock.nowMs = 1_000L
        machine.acquire(SuppressReason.Gesture, holdMs = 3_000L)

        // 看门狗要等到手势预算用完再加宽限
        assertEquals(3_500L, machine.watchdogDelayMs())

        clock.advance(2_000L)
        assertFalse("滑动还没结束就不能强制恢复", machine.expireIfOverdue())
        assertTrue(machine.isSuppressing)

        clock.advance(2_000L)
        assertTrue(machine.expireIfOverdue())
        assertEquals(IslandAppearance.Shown, machine.appearance)
        assertFalse(machine.isSuppressing)
    }

    @Test
    fun watchdogDeadline_keepsTheLongestHold_notTheShortest() {
        machine.acquire(SuppressReason.Gesture, holdMs = 5_000L)
        clock.advance(100L)
        machine.acquire(SuppressReason.ScreenCapture, holdMs = 100L)

        // 截图先结束也不该把长滑动的兜底期限缩短，否则会提前把岛放回屏幕
        clock.advance(2_000L)
        machine.release(SuppressReason.ScreenCapture)
        assertFalse(machine.expireIfOverdue())
        assertFalse(machine.appearance.islandVisible)

        clock.advance(3_000L)
        assertTrue(machine.expireIfOverdue())
    }

    @Test
    fun expireWithoutAnyHold_doesNothing() {
        assertFalse(machine.expireIfOverdue())
        assertEquals(0, machine.changeCount)
    }

    @Test
    fun nestingDoesNotPulseWindow() {
        // 三层嵌套、逐层释放：岛的隐藏态一路保持，只有最后一次释放才放回屏幕
        val islandVisibility = mutableListOf<Boolean>()
        fun sample() {
            islandVisibility += machine.appearance.islandVisible
        }

        machine.acquire(SuppressReason.Gesture, holdMs = 1_000L)
        sample()
        machine.acquire(SuppressReason.Gesture, holdMs = 1_000L)
        sample()
        machine.acquire(SuppressReason.ScreenCapture, holdMs = 1_000L)
        sample()
        machine.release(SuppressReason.ScreenCapture)
        sample()
        machine.release(SuppressReason.Gesture)
        sample()
        machine.release(SuppressReason.Gesture)
        sample()

        assertEquals(listOf(false, false, false, false, false, true), islandVisibility)
        assertEquals(IslandAppearance.Shown, machine.appearance)
        // 中间多出来的是标注层的两次变化（截图要求连圆圈/轨迹一起藏），不是岛在抖动
        assertEquals(4, machine.changeCount)
    }
}

class OverlaySuppressLifecycleTest {

    @Test
    fun heldRestoresIslandAfterBlockReturns() = runTest {
        val machine = OverlaySuppressStateMachine()
        var syncs = 0

        val result = machine.held(
            SuppressReason.Gesture,
            holdMs = 1_000L,
            syncAppearance = { syncs++ }
        ) {
            assertTrue(machine.isSuppressing)
            assertFalse(machine.appearance.islandVisible)
            "ok"
        }

        assertEquals("ok", result)
        assertFalse(machine.isSuppressing)
        assertEquals(IslandAppearance.Shown, machine.appearance)
        // 进入与退出各同步一次
        assertEquals(2, syncs)
    }

    @Test
    fun heldRestoresIslandWhenBlockThrows() = runTest {
        val machine = OverlaySuppressStateMachine()

        val failure = runCatching {
            machine.held(SuppressReason.ScreenCapture, holdMs = 1_000L) { error("取帧失败") }
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertFalse("执行失败后悬浮岛不能一直不恢复", machine.isSuppressing)
        assertEquals(IslandAppearance.Shown, machine.appearance)
    }

    @Test
    fun heldRestoresIslandWhenGestureBlockIsCancelled() = runTest {
        val machine = OverlaySuppressStateMachine()
        val entered = CompletableDeferred<Unit>()

        val job = launch {
            machine.held(SuppressReason.Gesture, holdMs = 60_000L) {
                entered.complete(Unit)
                // 回调永远不来的手势：外层取消时也必须把岛放回来
                delay(60_000L)
            }
        }
        entered.await()
        assertTrue(machine.isSuppressing)

        job.cancel()
        job.join()

        assertFalse(machine.isSuppressing)
        assertEquals(IslandAppearance.Shown, machine.appearance)
    }

    @Test
    fun nestedCaptureInsideLongSwipeKeepsIslandHiddenUntilSwipeFinishes() = runTest {
        val machine = OverlaySuppressStateMachine()
        val swipeStarted = CompletableDeferred<Unit>()
        val captureFinished = CompletableDeferred<Unit>()
        val finishSwipe = CompletableDeferred<Unit>()
        var hiddenAfterCapture = true

        val swipe = launch {
            machine.held(SuppressReason.Gesture, holdMs = 5_000L) {
                swipeStarted.complete(Unit)
                // 长滑动进行中（手指还没抬起）插进来一次截图
                machine.held(SuppressReason.ScreenCapture, holdMs = 1_000L) { delay(10L) }
                hiddenAfterCapture = !machine.appearance.islandVisible
                captureFinished.complete(Unit)
                finishSwipe.await()
            }
        }

        swipeStarted.await()
        captureFinished.await()
        // 截图结束不能把岛放回来：滑动后半程还在路上，截图里也不该又冒出岛
        assertTrue(hiddenAfterCapture)
        assertTrue(machine.isSuppressing)
        assertFalse(machine.appearance.islandVisible)

        finishSwipe.complete(Unit)
        swipe.join()

        // 手势真正抬起之后才恢复
        assertFalse(machine.isSuppressing)
        assertTrue(machine.appearance.islandVisible)
        assertTrue(machine.appearance.islandTouchable)
    }
}
