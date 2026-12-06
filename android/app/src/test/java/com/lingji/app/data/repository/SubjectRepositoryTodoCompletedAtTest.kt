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
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.model.TodoItem
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 待办完成时间（completedAt）的读写契约。
 *
 * 立起来的理由：updatedAt 一直在被编辑正文、拖动排序、自动沉底整表重写、新周期重置刷新，
 * 它跟「用户什么时候勾掉这条待办」没有关系，不能拿来充当完成时间。所以完成时间单独立一列，
 * 而这一列的语义只有三条规矩，本文件逐条守住：
 * 1. 勾上 = 写下此刻；
 * 2. 取消 = 清零（不保留上一次的时刻，否则重新勾上会带着旧时间）；
 * 3. 领域模型与实体双向都要带上它，否则一次保存就把时刻冲掉。
 */
class SubjectRepositoryTodoCompletedAtTest {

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
    fun check_writesTheInstantOfChecking() = runTest {
        coEvery { todoItemDao.getByIdOnce("t1") } returns entity("t1")
        coEvery { subjectDao.getSubjectById("s1") } returns null

        val before = System.currentTimeMillis()
        repo.setTodoItemDone("t1", true)
        val after = System.currentTimeMillis()

        val isDone = slot<Boolean>()
        val updatedAt = slot<Long>()
        val completedAt = slot<Long>()
        coVerify(exactly = 1) {
            todoItemDao.updateDone("t1", capture(isDone), capture(updatedAt), capture(completedAt))
        }
        assertTrue("勾选要写 isDone=true", isDone.captured)
        assertTrue(
            "completedAt 必须落在勾选那一刻（$before..$after，实际 ${completedAt.captured}）",
            completedAt.captured in before..after
        )
        // 同一次写入共用一个 now：完成时间不该比 updatedAt 更「新」。
        assertEquals(updatedAt.captured, completedAt.captured)
    }

    @Test
    fun uncheck_clearsCompletedAtInsteadOfKeepingTheOldOne() = runTest {
        coEvery { todoItemDao.getByIdOnce("t1") } returns entity("t1", isDone = true, completedAt = OLD_MOMENT)
        coEvery { subjectDao.getSubjectById("s1") } returns null

        repo.setTodoItemDone("t1", false)

        coVerify(exactly = 1) { todoItemDao.updateDone("t1", false, any(), 0L) }
    }

    /** 取消后重新勾上：第二次勾选要覆盖成新的时刻，而不是复用第一次的。 */
    @Test
    fun recheck_recordsTheNewMoment() = runTest {
        coEvery { todoItemDao.getByIdOnce("t1") } returns entity("t1")
        coEvery { subjectDao.getSubjectById("s1") } returns null
        val moments = mutableListOf<Long>()

        val first = System.currentTimeMillis()
        repo.setTodoItemDone("t1", true)
        repo.setTodoItemDone("t1", false)
        val second = System.currentTimeMillis()
        repo.setTodoItemDone("t1", true)

        coVerify(atLeast = 0) { todoItemDao.updateDone("t1", any(), any(), capture(moments)) }
        assertEquals(3, moments.size)
        assertTrue("第一次勾选", moments[0] >= first)
        assertEquals("取消清零", 0L, moments[1])
        assertTrue("重新勾选记的是本次时刻（$second 起），不是第一次的", moments[2] >= second)
    }

    /** 新周期重置走的是整表 UPDATE，完成时间必须跟着清零。 */
    @Test
    fun periodReset_goesThroughTheSingleClearingQuery() = runTest {
        repo.resetTodoDone("s1", 1_700_000_000_000L)

        coVerify(exactly = 1) { todoItemDao.resetDoneBySubject("s1", any()) }
    }

    /** 编辑正文/改提醒都不该碰完成时间——它们走的是另外两条 UPDATE。 */
    @Test
    fun editContentAndReminder_leaveCompletedAtUntouched() = runTest {
        coEvery { todoItemDao.getByIdOnce("t1") } returns entity("t1", isDone = true, completedAt = OLD_MOMENT)

        repo.updateTodoItem("t1", "买牛奶和面包", true, 480, 0L)
        repo.updateTodoItemReminder("t1", true, 480, 0L)
        repo.updateTodoItemContent("t1", "买牛奶")

        coVerify(exactly = 1) {
            todoItemDao.updateContentAndReminder("t1", "买牛奶和面包", true, 480, 0L, any())
        }
        coVerify(exactly = 0) { todoItemDao.updateDone(any(), any(), any(), any()) }
    }

    // ── 双向映射 ──

    @Test
    fun entityToDomain_keepsCompletedAt() = runTest {
        coEvery { subjectDao.getSubjectById("s1") } returns subjectEntity()
        coEvery { todoItemDao.getTodoItemsBySubjectOnce("s1") } returns listOf(
            entity("t1", isDone = true, completedAt = OLD_MOMENT)
        )

        val subject = repo.getSubjectByIdOnce("s1")

        assertEquals(OLD_MOMENT, subject?.todoItems?.single()?.completedAt)
    }

    @Test
    fun domainToEntity_keepsCompletedAt() = runTest {
        val subject = Subject(
            id = "s1",
            title = "每日委托",
            type = SubjectType.TODO,
            todoItems = listOf(TodoItem(id = "t1", content = "买牛奶", isDone = true, completedAt = OLD_MOMENT))
        )
        val written = slot<List<TodoItemEntity>>()

        repo.insert(subject)

        coVerify(exactly = 1) { todoItemDao.insertAll(capture(written)) }
        assertEquals(OLD_MOMENT, written.captured.single().completedAt)
    }

    /** 新建的待办没有完成时刻，落库就是 0，不能拿创建时间冒充。 */
    @Test
    fun newTodo_startsAtZero() = runTest {
        coEvery { subjectDao.getSubjectById("s1") } returns subjectEntity(todoAutoSortDone = false)
        coEvery { todoItemDao.maxSortOrder("s1") } returns 0
        val inserted = slot<TodoItemEntity>()

        repo.addTodoItem("s1", "买牛奶")

        coVerify(exactly = 1) { todoItemDao.insert(capture(inserted)) }
        assertEquals(0L, inserted.captured.completedAt)
    }

    private fun subjectEntity(todoAutoSortDone: Boolean = false) = SubjectEntity(
        id = "s1",
        title = "每日委托",
        type = "todo",
        aggregatedNote = "",
        prevAggregatedNote = null,
        studyPlan = "",
        createdAt = 0L,
        todoAutoSortDone = todoAutoSortDone
    )

    private fun entity(id: String, isDone: Boolean = false, completedAt: Long = 0L) = TodoItemEntity(
        id = id,
        subjectId = "s1",
        content = id,
        isDone = isDone,
        completedAt = completedAt
    )

    private companion object {
        /** 2026-12-06 21:14 左右的一个时刻，用来验证「旧值会不会被带过去」。 */
        const val OLD_MOMENT = 1_764_940_440_000L
    }
}
