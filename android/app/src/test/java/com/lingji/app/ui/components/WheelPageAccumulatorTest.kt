package com.lingji.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class WheelPageAccumulatorTest {

    @Test
    fun accumulates_until_threshold_then_turns_once() {
        val accumulator = WheelPageAccumulator(48f)
        assertEquals(0, accumulator.onScroll(20f, 0f, false, 0))
        assertEquals(0, accumulator.onScroll(20f, 0f, false, 50))
        assertEquals(1, accumulator.onScroll(20f, 0f, false, 100))
    }

    @Test
    fun cooldown_drops_inertial_events() {
        val accumulator = WheelPageAccumulator(48f)
        assertEquals(1, accumulator.onScroll(60f, 0f, false, 0))
        assertEquals(0, accumulator.onScroll(60f, 0f, false, 100))
        assertEquals(0, accumulator.onScroll(60f, 0f, false, 349))
        assertEquals(1, accumulator.onScroll(60f, 0f, false, 350))
    }

    @Test
    fun direction_reversal_clears_previous_accumulation() {
        val accumulator = WheelPageAccumulator(48f)
        assertEquals(0, accumulator.onScroll(40f, 0f, false, 0))
        assertEquals(0, accumulator.onScroll(-10f, 0f, false, 20))
        assertEquals(0, accumulator.onScroll(-30f, 0f, false, 40))
        assertEquals(-1, accumulator.onScroll(-20f, 0f, false, 60))
    }

    @Test
    fun idle_gap_clears_previous_accumulation() {
        val accumulator = WheelPageAccumulator(48f)
        assertEquals(0, accumulator.onScroll(40f, 0f, false, 0))
        assertEquals(0, accumulator.onScroll(20f, 0f, false, 201))
        assertEquals(1, accumulator.onScroll(30f, 0f, false, 220))
    }

    @Test
    fun plain_vertical_wheel_never_turns_pages() {
        val accumulator = WheelPageAccumulator(10f)
        repeat(5) { index ->
            assertEquals(0, accumulator.onScroll(0f, 100f, false, index * 10L))
        }
    }

    @Test
    fun shift_vertical_wheel_turns_pages() {
        val accumulator = WheelPageAccumulator(48f)
        assertEquals(0, accumulator.onScroll(0f, 20f, true, 0))
        assertEquals(-1, accumulator.onScroll(0f, -50f, true, 20))
    }

    @Test
    fun dominant_horizontal_axis_wins_over_shift_vertical() {
        val accumulator = WheelPageAccumulator(48f)
        assertEquals(1, accumulator.onScroll(50f, -20f, true, 0))
    }

    @Test
    fun mouse_drag_direction_matches_natural_swipe() {
        assertEquals(-1, mouseDragPageDirection(80f))
        assertEquals(1, mouseDragPageDirection(-80f))
    }

    @Test
    fun diagonal_vertical_axis_resolution() {
        assertEquals(0f, wheelPageDelta(10f, 50f, false), 0f)
        assertEquals(50f, wheelPageDelta(10f, 50f, true), 0f)
        assertEquals(-30f, wheelPageDelta(-30f, 20f, false), 0f)
    }
}
