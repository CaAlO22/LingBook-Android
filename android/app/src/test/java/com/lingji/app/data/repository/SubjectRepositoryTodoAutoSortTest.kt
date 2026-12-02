package com.lingji.app.data.repository

import com.lingji.app.data.db.dao.FragmentDao
import com.lingji.app.data.db.dao.FolderDao
import com.lingji.app.data.db.dao.NoteRevisionDao
import com.lingji.app.data.db.dao.NotebookPageDao
import com.lingji.app.data.db.dao.SubjectDao
import com.lingji.app.data.db.dao.SubjectSummaryDao
import com.lingji.app.data.db.dao.SyncTombstoneDao
import com.lingji.app.data.db.dao.TodoItemDao
import com.lingji.app.data.db.entities.SubjectEntity
import com.lingji.app.data.db.entities.TodoItemEntity
import com.lingji.app.data.reminder.TodoReminderScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifySequence
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class SubjectRepositoryTodoAutoSortTest {

    private val subjectDao = mockk<SubjectDao>(relaxed = true)
    private val todoItemDao = mockk<TodoItemDao>(relaxed = true)
    private val repo = SubjectRepository(
        subjectDao,
        mockk<FragmentDao>(relaxed = true),
        mockk<NotebookPageDao>(relaxed = true),
        mockk<FolderDao>(relaxed = true),
        mockk<NoteRevisionDao>(relaxed = true),
        mockk<SubjectSummaryDao>(relaxed = true),
        mockk<SyncTombstoneDao>(relaxed = true),
        todoItemDao,
        mockk<TodoReminderScheduler>(relaxed = true)
    )

    @Test
    fun enable_immediatelySinksCompletedItemsAndPreservesRelativeOrder() = runTest {
        coEvery { todoItemDao.getTodoItemsBySubjectOnce("s1") } returns listOf(
            item("done-1", isDone = true, sortOrder = 0),
            item("open-1", isDone = false, sortOrder = 1),
            item("done-2", isDone = true, sortOrder = 2),
            item("open-2", isDone = false, sortOrder = 3)
        )

        repo.updateTodoAutoSortDone("s1", true)

        coVerifySequence {
            subjectDao.updateTodoAutoSortDone("s1", true, any())
            todoItemDao.getTodoItemsBySubjectOnce("s1")
            todoItemDao.updateSortOrder("open-1", 0, any())
            todoItemDao.updateSortOrder("open-2", 1, any())
            todoItemDao.updateSortOrder("done-1", 2, any())
            todoItemDao.updateSortOrder("done-2", 3, any())
        }
    }

    @Test
    fun enable_doesNotRewriteAlreadySortedItems() = runTest {
        coEvery { todoItemDao.getTodoItemsBySubjectOnce("s1") } returns listOf(
            item("open-1", isDone = false, sortOrder = 0),
            item("open-2", isDone = false, sortOrder = 1),
            item("done-1", isDone = true, sortOrder = 2)
        )

        repo.updateTodoAutoSortDone("s1", true)

        coVerify(exactly = 1) { subjectDao.updateTodoAutoSortDone("s1", true, any()) }
        coVerify(exactly = 0) { todoItemDao.updateSortOrder(any(), any(), any()) }
    }

    @Test
    fun addTodoItem_autoSortEnabled_insertsBeforeCurrentFirstItem() = runTest {
        coEvery { subjectDao.getSubjectById("s1") } returns subject(todoAutoSortDone = true)
        coEvery { todoItemDao.minSortOrder("s1") } returns 4
        val inserted = slot<TodoItemEntity>()
        coEvery { todoItemDao.insert(capture(inserted)) } returns Unit

        repo.addTodoItem("s1", "new item")

        assertEquals(3, inserted.captured.sortOrder)
        assertEquals("new item", inserted.captured.content)
        coVerify(exactly = 1) { todoItemDao.minSortOrder("s1") }
        coVerify(exactly = 0) { todoItemDao.maxSortOrder(any()) }
        coVerify(exactly = 0) { todoItemDao.updateSortOrder(any(), any(), any()) }
    }

    @Test
    fun addTodoItem_autoSortEnabled_emptyListStartsAtZero() = runTest {
        coEvery { subjectDao.getSubjectById("s1") } returns subject(todoAutoSortDone = true)
        coEvery { todoItemDao.minSortOrder("s1") } returns null
        val inserted = slot<TodoItemEntity>()
        coEvery { todoItemDao.insert(capture(inserted)) } returns Unit

        repo.addTodoItem("s1", "first item")

        assertEquals(0, inserted.captured.sortOrder)
    }

    @Test
    fun addTodoItem_autoSortDisabled_appendsToEnd() = runTest {
        coEvery { subjectDao.getSubjectById("s1") } returns subject(todoAutoSortDone = false)
        coEvery { todoItemDao.maxSortOrder("s1") } returns 7
        val inserted = slot<TodoItemEntity>()
        coEvery { todoItemDao.insert(capture(inserted)) } returns Unit

        repo.addTodoItem("s1", "new item")

        assertEquals(8, inserted.captured.sortOrder)
        coVerify(exactly = 1) { todoItemDao.maxSortOrder("s1") }
        coVerify(exactly = 0) { todoItemDao.minSortOrder(any()) }
    }

    @Test
    fun disable_keepsCurrentOrderUntouched() = runTest {
        repo.updateTodoAutoSortDone("s1", false)

        coVerify(exactly = 1) { subjectDao.updateTodoAutoSortDone("s1", false, any()) }
        coVerify(exactly = 0) { todoItemDao.getTodoItemsBySubjectOnce(any()) }
        coVerify(exactly = 0) { todoItemDao.updateSortOrder(any(), any(), any()) }
    }

    private fun subject(todoAutoSortDone: Boolean) = SubjectEntity(
        id = "s1",
        title = "T",
        type = "todo",
        aggregatedNote = "",
        prevAggregatedNote = null,
        studyPlan = "",
        createdAt = 0L,
        todoAutoSortDone = todoAutoSortDone
    )

    private fun item(id: String, isDone: Boolean, sortOrder: Int) = TodoItemEntity(
        id = id,
        subjectId = "s1",
        content = id,
        isDone = isDone,
        sortOrder = sortOrder
    )
}
