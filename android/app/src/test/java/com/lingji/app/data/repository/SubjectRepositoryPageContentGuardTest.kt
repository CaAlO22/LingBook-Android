package com.lingji.app.data.repository

import com.lingji.app.data.db.dao.FragmentDao
import com.lingji.app.data.db.dao.FolderDao
import com.lingji.app.data.db.dao.NoteRevisionDao
import com.lingji.app.data.db.dao.NotebookPageDao
import com.lingji.app.data.db.dao.SubjectDao
import com.lingji.app.data.db.dao.SubjectSummaryDao
import com.lingji.app.data.db.dao.SyncTombstoneDao
import com.lingji.app.data.db.dao.TodoItemDao
import com.lingji.app.data.db.entities.NoteRevisionEntity
import com.lingji.app.data.db.entities.NotebookPageEntity
import com.lingji.app.data.reminder.TodoReminderScheduler
import com.lingji.app.domain.model.NotebookPage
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
import org.junit.Before
import org.junit.Test

/**
 * 信息岛：笔记页面写入链路的保护。
 * 一次按键过去会整本 SELECT *、逐键写一份整页 Base64 修订快照、再整行重写，
 * 页面越大越容易卡死甚至把库撑到读取崩溃。
 */
class SubjectRepositoryPageContentGuardTest {

    private val pageDao = mockk<NotebookPageDao>(relaxed = true)
    private val revisionDao = mockk<NoteRevisionDao>(relaxed = true)
    private lateinit var repo: SubjectRepository

    private fun stored(content: String, title: String = "标题") = NotebookPageEntity(
        id = "p1", subjectId = "s1", title = title, content = content,
        orderIndex = 0, createdAt = 0L, updatedAt = 0L, indexedAt = 0L
    )

    @Before
    fun setup() {
        repo = SubjectRepository(
            mockk<SubjectDao>(relaxed = true),
            mockk<FragmentDao>(relaxed = true),
            pageDao,
            mockk<FolderDao>(relaxed = true),
            revisionDao,
            mockk<SubjectSummaryDao>(relaxed = true),
            mockk<SyncTombstoneDao>(relaxed = true),
            mockk<TodoItemDao>(relaxed = true),
            mockk<TodoReminderScheduler>(relaxed = true)
        )
    }

    @Test
    fun update_reads_only_the_target_row() = runTest {
        coEvery { pageDao.getById("p1") } returns stored("旧内容")

        repo.updatePage("s1", NotebookPage(id = "p1", title = "标题", content = "新内容", updatedAt = 10L))

        coVerify(exactly = 1) { pageDao.getById("p1") }
        coVerify(exactly = 0) { pageDao.getPagesBySubjectOnce(any()) }
        coVerify(exactly = 1) { pageDao.update("p1", "标题", "新内容", 10L) }
    }

    @Test
    fun addPage_counts_instead_of_loading_every_body() = runTest {
        coEvery { pageDao.countBySubject("s1") } returns 3

        repo.addPage("s1", NotebookPage(id = "p9", title = "新页", content = "正文"))

        coVerify(exactly = 1) { pageDao.insert(any()) }
        coVerify(exactly = 0) { pageDao.getPagesBySubjectOnce(any()) }
    }

    @Test
    fun unchanged_page_is_not_rewritten_nor_snapshotted() = runTest {
        coEvery { pageDao.getById("p1") } returns stored("一样的正文")

        repo.updatePage("s1", NotebookPage(id = "p1", title = "标题", content = "一样的正文", updatedAt = 20L))

        coVerify(exactly = 0) { pageDao.update(any(), any(), any(), any()) }
        coVerify(exactly = 0) { revisionDao.insert(any()) }
    }

    @Test
    fun first_edit_records_a_revision() = runTest {
        coEvery { pageDao.getById("p1") } returns stored("旧内容")
        coEvery { revisionDao.getLatestCreatedAtForPage("p1") } returns null
        val captured = slot<NoteRevisionEntity>()

        repo.updatePage("s1", NotebookPage(id = "p1", title = "标题", content = "新内容", updatedAt = 30L))

        coVerify(exactly = 1) { revisionDao.insert(capture(captured)) }
        assertEquals("旧内容", captured.captured.prevContent)
    }

    @Test
    fun keystroke_burst_within_the_window_writes_once_without_new_revisions() = runTest {
        coEvery { pageDao.getById("p1") } returns stored("旧内容")
        coEvery { revisionDao.getLatestCreatedAtForPage("p1") } returns System.currentTimeMillis() - 1_000L

        repeat(20) { index ->
            repo.updatePage(
                "s1",
                NotebookPage(id = "p1", title = "标题", content = "旧内容${index}", updatedAt = 40L + index)
            )
        }

        coVerify(exactly = 0) { revisionDao.insert(any()) }
        coVerify(exactly = 20) { pageDao.update(any(), any(), any(), any()) }
    }

    @Test
    fun oversized_body_is_compacted_before_it_reaches_sqlite() = runTest {
        val huge = "A".repeat(InlineContentBudget.SAFE_ROW_BYTES + 10_000)
        val compacted = "A".repeat(1_000)
        coEvery { pageDao.getById("p1") } returns stored("旧内容")
        mockkObject(ImageDataUri)
        try {
            every { ImageDataUri.compactInlineImages(huge) } returns compacted

            repo.updatePage("s1", NotebookPage(id = "p1", title = "标题", content = huge, updatedAt = 50L))

            val content = slot<String>()
            coVerify(exactly = 1) { pageDao.update("p1", "标题", capture(content), 50L) }
            assertEquals(compacted, content.captured)
        } finally {
            unmockkObject(ImageDataUri)
        }
    }

    @Test
    fun compaction_that_matches_stored_content_skips_the_write() = runTest {
        val huge = "A".repeat(InlineContentBudget.SAFE_ROW_BYTES + 10_000)
        coEvery { pageDao.getById("p1") } returns stored("已经压好的正文")
        mockkObject(ImageDataUri)
        try {
            every { ImageDataUri.compactInlineImages(huge) } returns "已经压好的正文"

            repo.updatePage("s1", NotebookPage(id = "p1", title = "标题", content = huge, updatedAt = 60L))

            coVerify(exactly = 0) { pageDao.update(any(), any(), any(), any()) }
        } finally {
            unmockkObject(ImageDataUri)
        }
    }
}
