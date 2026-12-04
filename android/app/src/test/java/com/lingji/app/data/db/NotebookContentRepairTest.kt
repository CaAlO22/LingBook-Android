package com.lingji.app.data.db

import com.lingji.app.data.db.dao.NoteRevisionDao
import com.lingji.app.data.db.dao.NotebookPageDao
import com.lingji.app.util.ImageDataUri
import com.lingji.app.util.InlineContentBudget
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 信息岛：笔记超大正文的自愈。
 * 修复必须绕开整行读取（分块），并且只在正文真的变小时写回，否则一次启动就会把整库重写一遍。
 */
class NotebookContentRepairTest {

    private val pageDao = mockk<NotebookPageDao>(relaxed = true)
    private val revisionDao = mockk<NoteRevisionDao>(relaxed = true)
    private val repair = NotebookContentRepair(pageDao, revisionDao)

    private val chunk = InlineContentBudget.CHUNK_CHARS

    @Test
    fun oversized_page_is_read_in_chunks_and_written_back_compacted() = runTest {
        mockkObject(ImageDataUri)
        try {
            coEvery { pageDao.getOversizedPageIds(any()) } returns listOf("p1")
            coEvery { pageDao.readContentChunk("p1", any(), chunk) } returnsMany
                listOf("前半", "后半", "")
            every {
                ImageDataUri.compactInlineImages("前半后半", InlineContentBudget.SAFE_ROW_BYTES, true, true, any())
            } returns "压好的正文"

            val repaired = repair.repairAll()

            val content = slot<String>()
            coVerify(exactly = 1) { pageDao.updateContent("p1", capture(content), any()) }
            assertEquals(1, repaired)
            assertEquals("压好的正文", content.captured)
        } finally {
            unmockkObject(ImageDataUri)
        }
    }

    @Test
    fun page_that_cannot_be_shrunk_is_left_untouched() = runTest {
        mockkObject(ImageDataUri)
        try {
            coEvery { pageDao.getOversizedPageIds(any()) } returns listOf("p1")
            coEvery { pageDao.readContentChunk("p1", any(), chunk) } returnsMany listOf("正文", "")
            every { ImageDataUri.compactInlineImages(any(), any(), any(), any(), any()) } returns "正文"

            val repaired = repair.repairAll()

            assertEquals(0, repaired)
            coVerify(exactly = 0) { pageDao.updateContent(any(), any(), any()) }
        } finally {
            unmockkObject(ImageDataUri)
        }
    }

    @Test
    fun oversized_revision_snapshot_is_compacted_without_touching_pages() = runTest {
        mockkObject(ImageDataUri)
        try {
            coEvery { pageDao.getOversizedPageIds(any()) } returns emptyList()
            coEvery { revisionDao.getOversizedRevisionIds(any()) } returns listOf("r1")
            coEvery { revisionDao.readPrevContentChunk("r1", any(), chunk) } returnsMany listOf("旧整页", "")
            every { ImageDataUri.compactInlineImages(any(), any(), any(), any(), any()) } returns "旧整页压缩版"

            val repaired = repair.repairAll()

            coVerify(exactly = 1) { revisionDao.updatePrevContent("r1", "旧整页压缩版") }
            coVerify(exactly = 0) { pageDao.updateContent(any(), any(), any()) }
            assertEquals(1, repaired)
        } finally {
            unmockkObject(ImageDataUri)
        }
    }

    @Test
    fun repair_subject_only_touches_that_note() = runTest {
        mockkObject(ImageDataUri)
        try {
            coEvery { pageDao.getOversizedPageIdsInSubject("s1", any()) } returns listOf("p1")
            coEvery { pageDao.readContentChunk("p1", any(), chunk) } returnsMany listOf("大正文", "")
            every { ImageDataUri.compactInlineImages(any(), any(), any(), any(), any()) } returns "小正文"

            val repaired = repair.repairSubject("s1")

            assertEquals(1, repaired)
            coVerify(exactly = 1) { pageDao.updateContent("p1", "小正文", any()) }
            coVerify(exactly = 0) { revisionDao.getOversizedRevisionIds(any()) }
        } finally {
            unmockkObject(ImageDataUri)
        }
    }

    /**
     * 旧版 AppModule 的 onOpen 回调会把超限页面整行置空（静默删正文）。
     * 现在走同一套策略：没有图片可压时才截断，正文前段必须保住。
     */
    @Test
    fun image_free_oversized_page_is_truncated_not_blanked() = runTest {
        val text = "汉".repeat(400_000)
        coEvery { pageDao.getOversizedPageIds(any()) } returns listOf("p1")
        coEvery { pageDao.readContentChunk("p1", any(), chunk) } returnsMany listOf(text, "")

        assertEquals(1, repair.repairAll())

        val content = slot<String>()
        coVerify { pageDao.updateContent("p1", capture(content), any()) }
        assertTrue(content.captured.isNotEmpty())
        assertTrue(content.captured, content.captured.startsWith("汉"))
        assertTrue(content.captured, content.captured.endsWith("[内容过长，已截断]"))
        assertFalse(InlineContentBudget.exceedsRowBudget(content.captured))
    }
}
