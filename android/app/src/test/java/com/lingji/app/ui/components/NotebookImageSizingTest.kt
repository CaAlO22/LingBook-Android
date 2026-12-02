package com.lingji.app.ui.components

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotebookImageSizingTest {

    @Test
    fun window_class_uses_current_short_side() {
        assertEquals(NotebookWindowClass.COMPACT, classifyNotebookWindow(800, 599))
        assertEquals(NotebookWindowClass.EXPANDED, classifyNotebookWindow(800, 600))
        assertEquals(NotebookWindowClass.EXPANDED, classifyNotebookWindow(600, 800))
        assertEquals(NotebookWindowClass.COMPACT, classifyNotebookWindow(1280, 400))
    }

    @Test
    fun compact_landscape_horizontal_image_is_contained() {
        val size = computeInlineImageSize(
            imageWidthPx = 1600,
            imageHeightPx = 900,
            maxWidth = 800.dp,
            viewportHeight = 400.dp,
            windowClass = NotebookWindowClass.COMPACT,
            isWindowLandscape = true
        )

        assertEquals(340f, size.height.value, 0.01f)
        assertEquals(1600f / 900f, size.width.value / size.height.value, 0.001f)
        assertTrue(size.width.value <= 800f)
    }

    @Test
    fun compact_landscape_portrait_image_stays_fit_width() {
        val size = computeInlineImageSize(
            imageWidthPx = 900,
            imageHeightPx = 1600,
            maxWidth = 800.dp,
            viewportHeight = 400.dp,
            windowClass = NotebookWindowClass.COMPACT,
            isWindowLandscape = true
        )

        assertEquals(800f, size.width.value, 0.01f)
        assertEquals(1600f / 900f, size.height.value / size.width.value, 0.001f)
    }

    @Test
    fun compact_portrait_keeps_fit_width_for_all_aspect_ratios() {
        val size = computeInlineImageSize(
            imageWidthPx = 1600,
            imageHeightPx = 900,
            maxWidth = 800.dp,
            viewportHeight = 400.dp,
            windowClass = NotebookWindowClass.COMPACT,
            isWindowLandscape = false
        )

        assertEquals(800f, size.width.value, 0.01f)
        assertEquals(450f, size.height.value, 0.01f)
    }

    @Test
    fun expanded_window_contains_portrait_image() {
        val size = computeInlineImageSize(
            imageWidthPx = 900,
            imageHeightPx = 1600,
            maxWidth = 1000.dp,
            viewportHeight = 800.dp,
            windowClass = NotebookWindowClass.EXPANDED,
            isWindowLandscape = true
        )

        assertEquals(680f, size.height.value, 0.01f)
        assertEquals(900f / 1600f, size.width.value / size.height.value, 0.001f)
    }

    @Test
    fun extremely_wide_image_is_not_stretched_by_min_height() {
        val size = computeInlineImageSize(
            imageWidthPx = 4000,
            imageHeightPx = 100,
            maxWidth = 800.dp,
            viewportHeight = 300.dp,
            windowClass = NotebookWindowClass.COMPACT,
            isWindowLandscape = true
        )

        assertEquals(20f, size.height.value, 0.01f)
        assertEquals(800f, size.width.value, 0.01f)
    }

    @Test
    fun invalid_dimensions_return_zero_size() {
        val size = computeInlineImageSize(
            imageWidthPx = 0,
            imageHeightPx = 100,
            maxWidth = 800.dp,
            viewportHeight = 400.dp,
            windowClass = NotebookWindowClass.EXPANDED,
            isWindowLandscape = true
        )

        assertEquals(0f, size.width.value, 0f)
        assertEquals(0f, size.height.value, 0f)
    }
}
