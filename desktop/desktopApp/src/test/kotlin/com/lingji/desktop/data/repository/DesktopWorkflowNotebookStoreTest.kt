package com.lingji.desktop.data.repository

import com.lingji.agent.model.WorkflowNotebookEntry
import com.lingji.agent.model.WorkflowRun
import com.lingji.desktop.data.db.LingjiDesktopDb
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 桌面端记事本落 SQLite 的行为：跨连接可读、覆盖写保留首次时间、
 * 清理只动终态超期与孤立条目、删运行连带清记事本。
 */
class DesktopWorkflowNotebookStoreTest {
    @TempDir lateinit var directory: File
    private lateinit var db: LingjiDesktopDb
    private lateinit var runs: DesktopWorkflowRunStore
    private lateinit var notebooks: DesktopWorkflowNotebookStore
    private val file get() = File(directory, "notebook.db")
    private val now get() = System.currentTimeMillis()

    @BeforeEach
    fun setUp() {
        db = LingjiDesktopDb(file)
        runs = DesktopWorkflowRunStore(db)
        notebooks = DesktopWorkflowNotebookStore(db)
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    private fun run(id: String, status: String, updatedAt: Long = now) = WorkflowRun(
        id = id, workflowId = "w", currentNodeIndex = 0, currentNodeName = "记录",
        status = status, handoff = "", pendingQuestion = null, pendingImage = null,
        input = "", inputImagesJson = "[]", visitCount = 1, createdAt = updatedAt, updatedAt = updatedAt
    )

    private fun entry(runId: String, key: String, value: String, updatedAt: Long = now) = WorkflowNotebookEntry(
        runId = runId, workflowId = "w", key = key, value = value,
        nodeName = "记录", createdAt = updatedAt, updatedAt = updatedAt
    )

    @Test
    fun `entries persist across store instances and keep newest first`() = runBlocking<Unit> {
        runs.insert(run("r1", "running"))
        notebooks.put(entry("r1", "order.tracking", "SF123456"))
        notebooks.put(entry("r1", "target.account", "user@example.com", updatedAt = now + 5))

        // 另起一个库连接（相当于应用重启）仍要读到同一次运行的记事本
        val reopenedDb = LingjiDesktopDb(file)
        try {
            val reopened = DesktopWorkflowNotebookStore(reopenedDb)
            assertEquals(listOf("target.account", "order.tracking"), reopened.entries("r1").map { it.key })
            assertEquals("SF123456", reopened.entry("r1", "order.tracking")?.value)
            assertNull(reopened.entry("r1", "missing"))
        } finally {
            reopenedDb.close()
        }
        assertTrue(notebooks.entries("other-run").isEmpty(), "记事本按运行隔离")
    }

    @Test
    fun `overwrite keeps first write time and only one row per key`() = runBlocking<Unit> {
        runs.insert(run("r1", "running"))
        val first = entry("r1", "form.mobile", "13800000000", updatedAt = now - 10_000)
        notebooks.put(first)
        notebooks.put(first.copy(value = "13900000000", createdAt = now, updatedAt = now + 1_000))

        val saved = notebooks.entries("r1")
        assertEquals(1, saved.size, "同 key 覆盖不应新增条目")
        assertEquals("13900000000", saved.single().value)
        assertEquals(first.createdAt, saved.single().createdAt, "首次写入时间要留住")
    }

    @Test
    fun `prune keeps active runs and drops stale terminal or orphan entries`() = runBlocking<Unit> {
        val cutoff = now - 30L * 86_400_000L
        runs.insert(run("running", "running", updatedAt = now - 90L * 86_400_000L))
        runs.insert(run("paused", "paused", updatedAt = now - 90L * 86_400_000L))
        runs.insert(run("done", "done", updatedAt = now - 90L * 86_400_000L))
        notebooks.put(entry("running", "keep.me", "运行中", updatedAt = now - 60L * 86_400_000L))
        notebooks.put(entry("paused", "keep.me", "暂停中", updatedAt = now - 60L * 86_400_000L))
        notebooks.put(entry("done", "drop.me", "已结束超期", updatedAt = now - 60L * 86_400_000L))
        notebooks.put(entry("done", "keep.recent", "刚写过", updatedAt = now))
        notebooks.put(entry("gone", "orphan.me", "运行记录已删", updatedAt = now))

        notebooks.prune(cutoff)

        assertEquals(listOf("keep.me"), notebooks.entries("running").map { it.key })
        assertEquals(listOf("keep.me"), notebooks.entries("paused").map { it.key })
        assertEquals(listOf("keep.recent"), notebooks.entries("done").map { it.key })
        assertTrue(notebooks.entries("gone").isEmpty(), "孤立条目应随清理消失")
    }

    @Test
    fun `deleting a run removes its notebook entries`() = runBlocking<Unit> {
        runs.insert(run("r1", "done"))
        notebooks.put(entry("r1", "order.tracking", "SF123456"))
        assertEquals(1, notebooks.entries("r1").size)

        runs.delete("r1")

        assertTrue(notebooks.entries("r1").isEmpty(), "删除运行要连带清掉记事本")
    }
}
