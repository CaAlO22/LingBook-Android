package com.lingji.app.data.agent

import com.lingji.agent.model.WorkflowNotebookEntry
import com.lingji.app.data.db.dao.WorkflowNotebookDao
import com.lingji.app.data.db.entities.WorkflowNotebookEntryEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 记事本 Room 适配层：模型与实体字段映射、覆盖写保留首次 createdAt、清理参数透传。
 *
 * SQL 本身（主键覆盖、按运行排序、终态超期清理）与桌面端走同一份共享契约，
 * 由 desktop 的 DesktopWorkflowNotebookStoreTest 在真实 SQLite 上覆盖；
 * 这里只锁住没有仪器化测试也容易写错的映射部分。
 */
class RoomWorkflowNotebookStoreTest {

    private val dao = mockk<WorkflowNotebookDao>(relaxed = true)
    private val store = RoomWorkflowNotebookStore(dao)

    private fun model(value: String, createdAt: Long, updatedAt: Long) = WorkflowNotebookEntry(
        runId = "r1", workflowId = "w1", key = "order.tracking", value = value,
        nodeName = "记录", createdAt = createdAt, updatedAt = updatedAt
    )

    private fun entity(value: String, createdAt: Long, updatedAt: Long) = WorkflowNotebookEntryEntity(
        runId = "r1", entryKey = "order.tracking", value = value, workflowId = "w1",
        nodeName = "记录", createdAt = createdAt, updatedAt = updatedAt
    )

    @Test
    fun readsMapEntityFieldsBackToModel() = runBlocking {
        coEvery { dao.entriesForRun("r1") } returns listOf(entity("SF123456", 10L, 20L))
        coEvery { dao.find("r1", "order.tracking") } returns entity("SF123456", 10L, 20L)
        coEvery { dao.find("r1", "missing") } returns null

        val entry = store.entries("r1").single()
        assertEquals("order.tracking", entry.key)
        assertEquals("SF123456", entry.value)
        assertEquals("记录", entry.nodeName)
        assertEquals(10L, entry.createdAt.toLong())
        assertEquals(entry, store.entry("r1", "order.tracking"))
        assertNull(store.entry("r1", "missing"))
    }

    @Test
    fun overwriteKeepsFirstWriteTimeAndUpdatesTheRest() = runBlocking {
        coEvery { dao.find("r1", "order.tracking") } returns entity("旧值", createdAt = 10L, updatedAt = 20L)
        val captured = slot<WorkflowNotebookEntryEntity>()

        store.put(model("新值", createdAt = 999L, updatedAt = 1_000L))

        coVerify { dao.insert(capture(captured)) }
        // 时间戳一律转成 Long 再比：实体字段用 Int 还是 Long 都不影响断言语义。
        assertEquals("覆盖写不得改掉首次写入时间", 10L, captured.captured.createdAt.toLong())
        assertEquals("覆盖写要推进更新时间", 1_000L, captured.captured.updatedAt.toLong())
        assertEquals("新值", captured.captured.value)
        assertEquals("order.tracking", captured.captured.entryKey)
        assertEquals("r1", captured.captured.runId)
    }

    @Test
    fun newEntryWritesProvidedTimestampsAndPrunePassesCutoff() = runBlocking {
        coEvery { dao.find("r1", "order.tracking") } returns null

        store.put(model("首值", createdAt = 30L, updatedAt = 30L))
        coVerify { dao.insert(match { it.createdAt.toLong() == 30L && it.updatedAt.toLong() == 30L && it.value == "首值" }) }

        store.prune(12_345L)
        coVerify { dao.prune(12_345L) }
    }
}
