package com.lingji.app.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageViewerMathTest {

    private val container = IntSize(1000, 800)
    private val base = IntSize(1000, 500)

    @Test
    fun contain_size_preserves_aspect_and_fits_both_axes() {
        assertEquals(IntSize(500, 1000), containSize(IntSize(1200, 1000), 1000, 2000))
        assertEquals(IntSize(1000, 250), containSize(IntSize(1000, 800), 4000, 1000))
    }

    @Test
    fun zoom_keeps_the_anchor_point_stationary() {
        val anchor = Offset(200f, -120f)
        val originalOffset = Offset(40f, 25f)
        val result = zoomAt(2f, originalOffset, anchor, 1.5f, container, base)

        assertEquals(3f, result.scale, 0.001f)
        assertEquals(originalOffset.x * 1.5f + anchor.x, result.offset.x + anchor.x * 1.5f, 0.01f)
        assertEquals(originalOffset.y * 1.5f + anchor.y, result.offset.y + anchor.y * 1.5f, 0.01f)
    }

    @Test
    fun scale_one_resets_offset() {
        val result = zoomAt(2f, Offset(100f, 50f), Offset.Zero, 0.4f, container, base)
        assertEquals(1f, result.scale, 0f)
        assertEquals(Offset.Zero, result.offset)
    }

    @Test
    fun clamp_respects_independent_axis_bounds() {
        val clamped = clampOffset(2f, Offset(500f, 500f), container, base)
        assertEquals(500f, clamped.x, 0f)
        assertEquals(100f, clamped.y, 0f)
        assertEquals(Offset(-500f, -100f), clampOffset(2f, Offset(-5000f, -5000f), container, base))
    }

    @Test
    fun smaller_axis_remains_centered() {
        val clamped = clampOffset(1.2f, Offset(20f, 50f), container, base)
        assertEquals(20f, clamped.x, 0f)
        assertEquals(0f, clamped.y, 0f)
    }

    @Test
    fun resizing_reclamps_without_changing_scale() {
        val resized = clampOffset(3f, Offset(2000f, 2000f), IntSize(500, 400), base)
        assertEquals(1250f, resized.x, 0f)
        assertEquals(550f, resized.y, 0f)
    }

    @Test
    fun saver_round_trip_stores_only_request_and_transform() {
        val state = ImageViewerState(ViewerRequest("page-1", 3), 2.5f, Offset(12f, -8f))
        val saved = with(ImageViewerStateSaver) { SaverScope { true }.save(state) } as List<Any>
        val restored = ImageViewerStateSaver.restore(saved)

        assertEquals(ViewerRequest("page-1", 3), restored?.request)
        assertEquals(2.5f, restored!!.scale, 0f)
        assertEquals(Offset(12f, -8f), restored.offset)
        assertTrue(saved.none { it is String && it.startsWith("data:image") })
    }
}
