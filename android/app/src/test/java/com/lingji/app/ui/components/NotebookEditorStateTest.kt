package com.lingji.app.ui.components

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotebookEditorStateTest {

    @Test
    fun editor_host_restores_preview_mode() {
        val host = NotebookPageEditorHostState(initialPreview = true)
        assertTrue(host.isPreview)
        host.setPreview(false)
        assertFalse(host.isPreview)
    }

    @Test
    fun opening_and_closing_viewer_resets_transform() {
        val state = ImageViewerState(null, 2f, Offset(20f, 30f))
        state.open("page-1", 2)
        assertEquals(ViewerRequest("page-1", 2), state.request)
        assertEquals(1f, state.scale, 0f)
        assertEquals(Offset.Zero, state.offset)

        state.close()
        assertNull(state.request)
        assertEquals(1f, state.scale, 0f)
        assertEquals(Offset.Zero, state.offset)
    }
}
