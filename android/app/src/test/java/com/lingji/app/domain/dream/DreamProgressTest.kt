package com.lingji.app.domain.dream

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test

class DreamProgressTest {
    private fun input(rev: Long, id: String, time: Long) = JsonArray().apply {
        add(rev)
        add("fragments")
        add(id)
        add(time)
    }

    @Test fun lateEditsAreConsumedOnceAndKeepTheDailyCursorIndependent() {
        val checkpoint = JsonObject().apply {
            addProperty("lightRev", 10)
            addProperty("dailyRev", 8)
        }
        val inputs = JsonArray().apply {
            add(input(9, "seen", 30))
            add(input(11, "a", 20))
            add(input(12, "b", 40))
        }
        val progress = DreamProgress(checkpoint, inputs, 12)
        val first = progress.window(false, 100, 110)
        val a = DreamInputItem("碎片", "a", 20, "a", "fragments")
        val b = a.copy(id = "b", updatedAt = 40)
        val seen = a.copy(id = "seen", updatedAt = 30)
        assertTrue(first.accepts(a))
        assertFalse(first.accepts(seen))
        assertFalse(first.accepts(a.copy(table = "")))
        assertFalse(first.accepts(a.copy(updatedAt = 19)))
        assertEquals(19, first.lowerBound)
        assertEquals(100, first.advance(40, "2026-12-14"))

        val nextOwner = DreamProgress(checkpoint.deepCopy(), inputs, 12)
        val second = nextOwner.window(false, 100, 120)
        assertTrue(second.accepts(b))
        assertFalse(second.accepts(a))
        assertEquals(120, second.advance(null, "2026-12-14"))
        assertFalse(nextOwner.window(false, 120, 130).accepts(b))

        val daily = nextOwner.window(true, 90, 125)
        assertTrue(daily.accepts(seen))
        assertTrue(daily.accepts(a))
        assertFalse(nextOwner.dailyDone("2026-12-14"))
        daily.advance(null, "2026-12-14")
        assertTrue(nextOwner.dailyDone("2026-12-14"))
        assertFalse(nextOwner.dailyDone("2026-12-15"))
    }

    @Test fun handoffContinuesTheUnfinishedDailyBatchEvenOnTheSameDay() {
        val checkpoint = JsonObject()
        val first = DreamProgress(checkpoint, JsonArray(), 21)
        first.window(true, 1, 10).advance(8, "2026-12-14")
        val second = DreamProgress(checkpoint.deepCopy(), JsonArray(), 23)
        assertTrue(second.dailyPending)
        assertFalse(second.dailyDone("2026-12-14"))
        second.window(true, 7, 12).advance(null, "2026-12-14")
        assertFalse(second.dailyPending)
        assertTrue(second.dailyDone("2026-12-14"))
    }

    @Test fun initialSyncDoesNotReprocessExistingHistory() {
        val progress = DreamProgress(JsonObject(), JsonArray(), 500)
        val window = progress.window(false, 100, 130)
        val item = DreamInputItem("笔记", "s", 100, "old", "subjects")
        assertFalse(window.accepts(item))
        assertTrue(window.accepts(item.copy(updatedAt = 101)))
        assertEquals(100, window.lowerBound)
        assertEquals(109, window.advance(110, "2026-12-14"))
    }
}
