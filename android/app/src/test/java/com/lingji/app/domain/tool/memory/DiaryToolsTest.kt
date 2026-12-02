package com.lingji.app.domain.tool.memory

import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.entities.DiaryEntity
import com.lingji.app.domain.tool.ScopedToolRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiaryToolsTest {

    private val dao = mockk<DiaryDao>()
    private val entry = DiaryEntity(
        id = "diary:2026-11-30",
        date = "2026-11-30",
        body = "日记正文",
        summary = "一句话总结",
        createdAt = 1L,
        updatedAt = 1L
    )

    @Test
    fun diaryTools_areReadOnlyAndDeleteToolIsNotExposed() = runTest {
        assertTrue(DiaryTools.create(dao).all { it.name == "query_diary" })
        assertFalse(ScopedToolRegistry.SINGLE_NOTE_TOOLS.contains("delete_diary_summary"))
    }

    @Test
    fun query_usesDateAndKeywordFilters() = runTest {
        coEvery { dao.query("2026-11-30", "正文") } returns listOf(entry)
        val tool = DiaryTools.create(dao).first { it.name == "query_diary" }

        val result = tool.execute(
            JsonObject().apply {
                addProperty("date", "2026-11-30")
                addProperty("keyword", "正文")
            }
        )

        assertTrue(result.contains("日记正文"))
        coVerify(exactly = 1) { dao.query("2026-11-30", "正文") }
    }
}
