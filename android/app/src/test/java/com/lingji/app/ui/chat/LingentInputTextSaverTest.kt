package com.lingji.app.ui.chat

import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LingentInputTextSaverTest {

    @Test
    fun roundTrip_preservesTextSelectionAndComposition() {
        val original = TextFieldValue(
            text = "灵记草稿",
            selection = TextRange(1, 3),
            composition = TextRange(2, 4)
        )
        val scope = SaverScope { true }

        val saved = with(LingentInputTextSaver) { scope.save(original) }
        val restored = saved?.let { LingentInputTextSaver.restore(it) }

        assertEquals(original, restored)
        assertTrue(requireNotNull(saved) is Map<*, *>)
    }

    @Test
    fun roundTrip_preservesAbsentComposition() {
        val original = TextFieldValue("plain text", selection = TextRange.Zero)
        val scope = SaverScope { true }

        val saved = with(LingentInputTextSaver) { scope.save(original) }
        val restored = saved?.let { LingentInputTextSaver.restore(it) }

        assertEquals(original, restored)
        assertNull(requireNotNull(restored).composition)
    }
}
