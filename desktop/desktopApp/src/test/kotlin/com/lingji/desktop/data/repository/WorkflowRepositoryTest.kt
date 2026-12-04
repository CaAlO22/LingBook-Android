package com.lingji.desktop.data.repository

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowNode
import com.lingji.agent.model.WorkflowRun
import com.lingji.agent.model.WorkflowRunMessage
import com.lingji.core.sync.SyncRow
import com.lingji.core.sync.SyncTombstone
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.sync.DesktopSyncConfigStore
import com.lingji.desktop.data.sync.DesktopSyncLocalStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 工作流持久化预研；不是 P0.2 / UI 验收。 */
class WorkflowRepositoryTest {
    @TempDir lateinit var directory: File
    private lateinit var db: LingjiDesktopDb
    private lateinit var repo: WorkflowRepository
    private lateinit var runs: DesktopWorkflowRunStore
    private val file get() = File(directory, "workflows.db")
    private val tables = listOf("agent_workflows", "workflow_nodes")
    private val gson = Gson()

    @BeforeEach
    fun setUp() {
        db = LingjiDesktopDb(file)
        repo = WorkflowRepository(db)
        runs = DesktopWorkflowRunStore(db)
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    @Test
    fun `save normalizes editor order and persists definitions across restart`() = runBlocking<Unit> {
        val saved = repo.save(workflow(name = "  示例  "), listOf(
            node("second", order = 99, name = "  第二  "),
            node("first", order = -5, name = " 第一 ").copy(markdown = "  ${markdown("第二")}  "),
        ))
        assertEquals("示例", saved.name)
        assertEquals("说明", saved.description)
        assertEquals(12L, saved.createdAt)
        assertTrue(saved.updatedAt > 20)
        assertEquals(saved, repo.byName(" 示例 "))
        val nodes = repo.nodes("w")
        assertEquals(listOf("second", "first"), nodes.map { it.id })
        assertEquals(listOf(0, 1), nodes.map { it.orderIndex })
        assertEquals(listOf("第二", "第一"), nodes.map { it.name })
        assertEquals(markdown("第二"), nodes.last().markdown)
        assertTrue(nodes.all { it.updatedAt == saved.updatedAt })
        val other = repo.save(workflow("other", "Other"), listOf(node("other-node", "other")))
        assertEquals(listOf(other, saved), repo.all())
        restart()
        assertEquals(saved, repo.byId("w"))
        assertEquals(nodes, repo.nodes("w"))
        assertEquals(nodes.first(), repo.nodeById("second"))
        assertNull(repo.byId("missing"))
        assertNull(repo.byName("missing"))
        assertNull(repo.nodeById("missing"))
        assertTrue(repo.nodes("missing").isEmpty())
    }

    @Test
    fun `save and incremental updates preserve unknown JSON and original creation times`() = runBlocking<Unit> {
        val unknown = JsonParser.parseString("""{"nested":[1,null,{"key":"未来字段"}],"enabled":true}""")
        val root = gson.toJsonTree(workflow()).asJsonObject.apply { add("future", unknown); addProperty("flag", true) }
        val child = gson.toJsonTree(node()).asJsonObject.apply { add("futureNode", unknown); add("nullable", com.google.gson.JsonNull.INSTANCE) }
        seed("agent_workflows", "w", 20, root)
        seed("workflow_nodes", "n", 20, child)
        repo.save(workflow().copy(name = "改名", createdAt = 999), listOf(node().copy(createdAt = 999, name = "新节点")))
        repo.update("w", "再改", "新说明", 0)
        repo.updateNode(assertNotNull(repo.nodeById("n")).copy(createdAt = 1000, orderIndex = 7))
        repo.insert(assertNotNull(repo.byId("w")).copy(createdAt = 2000))
        repo.insertNode(assertNotNull(repo.nodeById("n")).copy(createdAt = 2000))
        restart()
        assertEquals(12L, repo.byId("w")!!.createdAt)
        assertEquals(13L, repo.nodeById("n")!!.createdAt)
        assertEquals(unknown, json("agent_workflows", "w")["future"])
        assertTrue(json("agent_workflows", "w")["flag"].asBoolean)
        assertEquals(unknown, json("workflow_nodes", "n")["futureNode"])
        assertTrue(json("workflow_nodes", "n")["nullable"].isJsonNull)
        assertEquals(7, repo.nodeById("n")!!.orderIndex)
        for (table in tables) {
            val row = DesktopSyncLocalStore(db).allRows(table).single()
            assertEquals(row.updatedAt, JsonParser.parseString(row.json).asJsonObject["updatedAt"].asLong)
        }
        assertTrue(tombstones().isEmpty())
    }

    @Test
    fun `save rejects blank names duplicate ids invalid ownership and invalid Markdown without writes`() = runBlocking<Unit> {
        repo.save(workflow(), listOf(node()))
        val before = snapshot()
        val invalid = listOf(
            workflow(name = " ") to listOf(node()),
            workflow("") to listOf(node(workflowId = "")),
            workflow() to emptyList(),
            workflow() to listOf(node("")),
            workflow() to listOf(node(name = " ")),
            workflow() to listOf(node(), node()),
            workflow() to listOf(node(workflowId = "foreign")),
            workflow() to listOf(node().copy(markdown = "#描述\n没有其它字段")),
            workflow() to listOf(node().copy(markdown = markdown("不存在"))),
            workflow() to listOf(node().copy(markdown = markdown(agent = "未知代理"))),
            workflow() to listOf(node(), node("duplicate-name")),
        )
        for ((workflow, nodes) in invalid) {
            assertFailsWith<IllegalArgumentException> { repo.save(workflow, nodes) }
            assertEquals(before, snapshot())
        }
        assertFailsWith<IllegalArgumentException> {
            repo.save(workflow(), listOf(node().copy(markdown = markdown(agent = "Windows 操作"))))
        }
        assertEquals(before, snapshot())
    }

    @Test
    fun `names use Android NOCASE and conflicts cannot overwrite another workflow nodes`() = runBlocking<Unit> {
        repo.save(workflow(name = "Alpha"), listOf(node()))
        repo.save(workflow("other", "Beta"), listOf(node("foreign", "other")))
        val before = snapshot()
        assertEquals("w", repo.byName(" aLPHa ")!!.id)
        assertFailsWith<IllegalArgumentException> { repo.save(workflow("new", "alpha"), listOf(node("new-node", "new"))) }
        assertFailsWith<IllegalArgumentException> { repo.insert(workflow("new", "ALPHA")) }
        assertFailsWith<IllegalArgumentException> { repo.update("other", " ALPHA ", "", 0) }
        assertFailsWith<IllegalArgumentException> { repo.save(workflow(), listOf(node("foreign"))) }
        assertFailsWith<IllegalArgumentException> { repo.insertNode(node("foreign")) }
        assertFailsWith<IllegalArgumentException> { repo.updateNode(node("foreign")) }
        assertFailsWith<IllegalArgumentException> { repo.insertNode(node("orphan", "missing")) }
        assertEquals(before, snapshot())
        repo.update("w", "alpha", "允许原工作流变大小写", 0)
        assertEquals("alpha", repo.byId("w")!!.name)
        // 即使同步导入了重名行，也不能因查询先命中自身而漏掉冲突。
        seed("agent_workflows", "collision", 1, gson.toJsonTree(workflow("collision", "ALPHA")).asJsonObject)
        assertFailsWith<IllegalArgumentException> { repo.update("w", "Alpha", "", 0) }
    }

    @Test
    fun `concurrent creates serialize duplicate name validation and insertion`() = runBlocking<Unit> {
        val results = (1..8).map { index ->
            async {
                runCatching { repo.save(workflow("w$index", "Concurrent"), listOf(node("n$index", "w$index"))) }
            }
        }.awaitAll()
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(1, repo.all().size)
        assertEquals(1, DesktopSyncLocalStore(db).allRows("workflow_nodes").size)
        assertTrue(results.filter { it.isFailure }.all { it.exceptionOrNull() is IllegalArgumentException })
    }

    @Test
    fun `running and paused workflows reject every definition mutation even after restart`() = runBlocking<Unit> {
        val saved = repo.save(workflow(), listOf(node()))
        for (status in listOf("running", "paused")) {
            runs.insert(run(status = status))
            restart()
            val before = snapshot()
            assertFailsWith<IllegalStateException> { repo.save(saved.copy(name = "禁止"), listOf(node())) }
            assertFailsWith<IllegalStateException> { repo.insert(saved.copy(name = "禁止")) }
            assertFailsWith<IllegalStateException> { repo.update("w", "禁止", "", 0) }
            assertFailsWith<IllegalStateException> { repo.delete("w") }
            assertFailsWith<IllegalStateException> { repo.insertNode(node("new")) }
            assertFailsWith<IllegalStateException> { repo.updateNode(node()) }
            assertFailsWith<IllegalStateException> { repo.deleteNodes("w") }
            assertEquals(before, snapshot())
        }
        // 活动运行只锁定自己的工作流；完成后立即解除。
        repo.save(workflow("other", "其它"), listOf(node("other-node", "other")))
        runs.finish("run", "done", 100)
        repo.save(saved.copy(name = "可编辑"), listOf(node()))
        repo.delete("w")
        assertNull(repo.byId("w"))
        assertNotNull(runs.run("run")) // 保留本地历史
    }

    @Test
    fun `failed save rolls back workflow partial nodes removals and tombstones`() = runBlocking<Unit> {
        repo.save(workflow(), listOf(node("keep"), node("remove", name = "移除")))
        val before = snapshot()
        sql("CREATE TEMP TRIGGER fail_node BEFORE INSERT ON workflow_nodes WHEN NEW.id = 'fail' BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        assertFailsWith<SQLException> {
            repo.save(workflow().copy(name = "不得落盘"), listOf(node("keep"), node("new", name = "已写入"), node("fail", name = "失败")))
        }
        assertEquals(before, snapshot())
        assertFailsWith<SQLException> {
            repo.save(workflow("new-workflow", "新工作流"), listOf(node("first", "new-workflow"), node("fail", "new-workflow", name = "失败")))
        }
        assertEquals(before, snapshot())
        restart()
        assertEquals(before, snapshot())
    }

    @Test
    fun `failed delete rolls back children and tombstones and retained nodes are never deleted`() = runBlocking<Unit> {
        repo.save(workflow(), listOf(node("keep"), node("remove", name = "删除")))
        sql("CREATE TEMP TRIGGER never_delete_kept BEFORE DELETE ON workflow_nodes WHEN OLD.id = 'keep' BEGIN SELECT RAISE(ABORT, 'kept node deleted'); END")
        repo.save(workflow(), listOf(node("keep").copy(name = "保留"), node("add", name = "新增")))
        assertEquals(listOf("remove"), tombstones().map { it.id })
        sql("DROP TRIGGER never_delete_kept")
        val before = snapshot()
        sql("CREATE TEMP TRIGGER fail_parent_delete BEFORE DELETE ON agent_workflows BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        assertFailsWith<SQLException> { repo.delete("w") }
        assertEquals(before, snapshot())
        sql("DROP TRIGGER fail_parent_delete")
        repo.delete("w")
        assertEquals(setOf("w", "keep", "remove", "add"), tombstones().map { it.id }.toSet())
        assertTrue(repo.nodes("w").isEmpty())
        assertNull(repo.byId("w"))
        val deleted = snapshot()
        repo.delete("w")
        repo.deleteNodes("w")
        assertEquals(deleted, snapshot())
    }

    @Test
    fun `incremental WorkflowStore calls preserve forward references and advance sync timestamps`() = runBlocking<Unit> {
        repo.insert(workflow())
        val first = repo.byId("w")!!
        repo.insertNode(node().copy(markdown = markdown("稍后节点")))
        val second = repo.byId("w")!!
        assertTrue(second.updatedAt > first.updatedAt)
        assertEquals(second.updatedAt, repo.nodeById("n")!!.updatedAt)
        repo.insertNode(node("later", name = "稍后节点"))
        val third = repo.byId("w")!!
        repo.updateNode(repo.nodeById("n")!!.copy(orderIndex = 5, createdAt = 999))
        assertTrue(repo.byId("w")!!.updatedAt > third.updatedAt)
        assertEquals(13L, repo.nodeById("n")!!.createdAt)
        assertEquals(listOf("later", "n"), repo.nodes("w").map { it.id })
        val beforeDelete = repo.byId("w")!!.updatedAt
        repo.deleteNodes("w")
        assertTrue(repo.byId("w")!!.updatedAt > beforeDelete)
        assertTrue(tombstones().all { it.deletedAt > beforeDelete })
        assertEquals(setOf("n", "later"), tombstones().map { it.id }.toSet())
        val before = snapshot()
        repo.update("missing", "不存在", "", 0)
        repo.updateNode(node("missing"))
        repo.deleteNodes("w")
        assertEquals(before, snapshot())
    }

    @Test
    fun `timestamps exceed workflow node tombstone and actual sync watermark across restarts`() = runBlocking<Unit> {
        val future = System.currentTimeMillis() + 60_000
        val config = DesktopSyncConfigStore(db)
        config.watermarkWorkflows = future
        val saved = repo.save(workflow(), listOf(node()))
        assertTrue(saved.updatedAt > future)
        val nodeFuture = future + 1000
        seed("workflow_nodes", "n", nodeFuture, gson.toJsonTree(node().copy(updatedAt = nodeFuture)).asJsonObject)
        repo.update("w", "节点未来时间", "", 0)
        assertTrue(repo.byId("w")!!.updatedAt > nodeFuture)
        val rootFuture = future + 2000
        seed("agent_workflows", "remote", rootFuture, gson.toJsonTree(workflow("remote", "远端").copy(updatedAt = rootFuture)).asJsonObject)
        repo.insertNode(node("new", name = "新"))
        assertTrue(repo.nodeById("new")!!.updatedAt > rootFuture)
        val tombstoneFuture = future + 3000
        sql("INSERT INTO sync_tombstones(tbl, id, deletedAt) VALUES('workflow_nodes', 'old', $tombstoneFuture)")
        restart()
        repo.save(workflow(), listOf(node()))
        assertTrue(repo.byId("w")!!.updatedAt > tombstoneFuture)
        assertTrue(tombstones().single { it.id == "new" }.deletedAt > tombstoneFuture)
        var previous = repo.byId("w")!!.updatedAt
        repeat(20) {
            repo.update("w", "递增 $it", "", 0)
            val time = repo.byId("w")!!.updatedAt
            assertTrue(time > previous)
            previous = time
        }
        DesktopSyncConfigStore(db).watermarkWorkflows = future + 4000
        repo.delete("w")
        val deletedAt = tombstones().maxOf { it.deletedAt }
        assertTrue(deletedAt > future + 4000)
        assertEquals(setOf("w", "n"), DesktopSyncLocalStore(db).tombstonesSince(future + 4000).map { it.id }.toSet())
        restart()
        val recreated = repo.save(workflow(), listOf(node()))
        assertTrue(recreated.updatedAt > deletedAt)
        for (table in tables) {
            val row = DesktopSyncLocalStore(db).rowsUpdatedSince(table, deletedAt).single()
            assertEquals(recreated.updatedAt, row.updatedAt)
        }
        DesktopSyncConfigStore(db).watermarkWorkflows = Long.MAX_VALUE
        val before = snapshot()
        assertFailsWith<ArithmeticException> { repo.save(workflow(), listOf(node())) }
        assertEquals(before, snapshot())
    }

    @Test
    fun `deletion uses indexed ownership even for malformed JSON without touching other workflows`() = runBlocking<Unit> {
        repo.save(workflow(), listOf(node()))
        repo.save(workflow("other", "其它"), listOf(node("other-node", "other")))
        sql("UPDATE workflow_nodes SET data = 'not json' WHERE id = 'n'")
        sql("UPDATE agent_workflows SET data = 'not json' WHERE id = 'w'")
        repo.delete("w")
        assertEquals(setOf("w", "n"), tombstones().map { it.id }.toSet())
        assertEquals(listOf("other-node"), repo.nodes("other").map { it.id })
        assertEquals(listOf("other"), repo.all().map { it.id })
    }

    @Test
    fun `run schema is lazy idempotent independent and strictly local`() = runBlocking<Unit> {
        assertEquals(1L, scalar("SELECT CAST(value AS INTEGER) FROM meta WHERE key = 'schema_version'"))
        assertNull(runs.run("missing")) // 无需先初始化 WorkflowRepository
        assertTrue(runs.active().isEmpty())
        assertTrue(runs.recent(10).isEmpty())
        assertTrue(runs.messages("missing").isEmpty())
        runs.insert(run())
        runs.insertMessage(message())
        repeat(3) { assertEquals(run(), DesktopWorkflowRunStore(db).run("run")) }
        assertEquals(1L, scalar("SELECT CAST(value AS INTEGER) FROM meta WHERE key = 'schema_version'"))
        val sync = DesktopSyncLocalStore(db)
        for (table in listOf("workflow_runs", "workflow_run_messages")) {
            assertTrue(sync.allRows(table).isEmpty())
            assertTrue(sync.rowsUpdatedSince(table, -1).isEmpty())
            assertFalse(sync.applyRow(table, SyncRow(table, "injected", 100, "{\"id\":\"injected\"}"), false))
        }
        assertTrue(sync.tombstonesSince(-1).isEmpty())
        assertEquals(0L, scalar("SELECT COUNT(*) FROM meta WHERE key LIKE 'sync_%'"))
        restart()
        assertEquals(run(), runs.run("run"))
        assertEquals(listOf(message()), runs.messages("run"))
    }

    @Test
    fun `run progress pause visit count and finish match Android and persist every field`() = runBlocking<Unit> {
        val original = run().copy(input = "外部输入", inputImagesJson = "[\"data:image/png;base64,aW1n\"]")
        runs.insert(original)
        runs.updateProgress("run", 2, "第二节点", "交接摘要", "running", 40)
        runs.updateVisitCount("run", 7, 41)
        runs.setPaused("run", "请确认", "lingji://img/question.png", 42)
        var expected = original.copy(currentNodeIndex = 2, currentNodeName = "第二节点", handoff = "交接摘要",
            visitCount = 7, status = "paused", pendingQuestion = "请确认", pendingImage = "lingji://img/question.png", updatedAt = 42)
        restart()
        assertEquals(expected, runs.run("run"))
        assertEquals(listOf(expected), runs.active())
        runs.updateProgress("run", 3, "第三节点", "继续", "running", 43)
        expected = expected.copy(currentNodeIndex = 3, currentNodeName = "第三节点", handoff = "继续", status = "running", updatedAt = 43)
        assertEquals(expected, runs.run("run")) // Android updateProgress 不清 pending
        for (status in listOf("done", "failed", "aborted")) {
            runs.setPaused("run", "待回答", null, 44)
            runs.finish("run", status, 45)
            val finished = expected.copy(status = status, pendingQuestion = null, pendingImage = null, updatedAt = 45)
            assertEquals(finished, runs.run("run"))
            assertTrue(runs.active().isEmpty())
            restart()
            assertEquals(finished, runs.run("run"))
            val json = json("workflow_runs", "run")
            assertTrue(json["pendingQuestion"].isJsonNull)
            assertTrue(json["pendingImage"].isJsonNull)
        }
    }

    @Test
    fun `runs and messages replace by id order scope limit and delete atomically`() = runBlocking<Unit> {
        runs.insert(run("old", status = "done", at = 10))
        runs.insert(run("running", at = 20))
        runs.insert(run("paused", status = "paused", at = 30))
        assertEquals(listOf("paused", "running"), runs.active().map { it.id })
        assertEquals(listOf("paused", "running"), runs.recent(2).map { it.id })
        assertEquals(3, runs.recent(-1).size)
        assertTrue(runs.recent(0).isEmpty())
        val replace = run("old", workflowId = "another", status = "failed", at = 40)
        runs.insert(replace)
        assertEquals(replace, runs.run("old"))
        assertEquals("old", runs.recent(1).single().id)
        val first = message("first", "old", 10)
        val second = message("second", "old", 20).copy(imageUri = "data:image/png;base64,aW1n")
        val other = message("other", "running", 1)
        runs.insertMessage(second)
        runs.insertMessage(first)
        runs.insertMessage(other)
        assertEquals(listOf(first, second), runs.messages("old"))
        val replacement = first.copy(runId = "running", content = "改写", timestamp = 30)
        runs.insertMessage(replacement)
        assertEquals(listOf(second), runs.messages("old"))
        assertEquals(listOf(other, replacement), runs.messages("running"))
        runs.updateProgress("missing", 1, "", "", "running", 100)
        runs.setPaused("missing", "", null, 100)
        runs.updateVisitCount("missing", 1, 100)
        runs.finish("missing", "done", 100)
        assertNull(runs.run("missing"))
        sql("CREATE TEMP TRIGGER fail_run_delete BEFORE DELETE ON workflow_runs WHEN OLD.id = 'old' BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        assertFailsWith<SQLException> { runs.delete("old") }
        assertEquals(replace, runs.run("old"))
        assertEquals(listOf(second), runs.messages("old"))
        sql("DROP TRIGGER fail_run_delete")
        runs.delete("old")
        restart()
        assertNull(runs.run("old"))
        assertTrue(runs.messages("old").isEmpty())
        assertEquals(listOf(other, replacement), runs.messages("running"))
        assertTrue(tombstones().isEmpty())
    }

    @Test
    fun `messages in the same millisecond retain insertion order across restart`() = runBlocking<Unit> {
        val first = message("z-complete", at = 100)
        val second = message("a-finish", at = 100)
        runs.insertMessage(first)
        runs.insertMessage(second)
        restart()
        assertEquals(listOf(first, second), runs.messages("run"))
    }

    @Test
    fun `definitions unknown fields images and deletion round trip through unchanged sync store`() = runBlocking<Unit> {
        val peerDb = LingjiDesktopDb(File(directory, "simulated-peer.db"))
        try {
            val local = DesktopSyncLocalStore(db)
            val peer = DesktopSyncLocalStore(peerDb)
            val peerRepo = WorkflowRepository(peerDb)
            val rootJson = gson.toJsonTree(workflow()).asJsonObject.apply {
                add("future", JsonParser.parseString("""{"source":"simulated-peer","array":[1,null]}"""))
            }
            val imageMarkdown = markdown() + "\n![资产](lingji://img/hash.png)\n![内嵌](data:image/png;base64,aW1n)"
            val childJson = gson.toJsonTree(node().copy(markdown = imageMarkdown)).asJsonObject.apply {
                add("futureNode", JsonParser.parseString("""{"flag":true}"""))
            }
            peer.applyRow("agent_workflows", SyncRow("agent_workflows", "w", 20, rootJson.toString()), false)
            peer.applyRow("workflow_nodes", SyncRow("workflow_nodes", "n", 20, childJson.toString()), false)
            peerRepo.insertNode(node("remove", name = "删除"))
            for (table in tables) peer.allRows(table).forEach { assertTrue(local.applyRow(table, it, true)) }
            val watermark = peerRepo.byId("w")!!.updatedAt
            DesktopSyncConfigStore(db).watermarkWorkflows = watermark
            val saved = repo.save(repo.byId("w")!!.copy(name = "桌面修改"), listOf(repo.nodeById("n")!!, node("added", name = "新增")))
            for (table in tables) local.rowsUpdatedSince(table, watermark).forEach { assertTrue(peer.applyRow(table, it, true)) }
            local.tombstonesSince(watermark).forEach { peer.applyTombstone(it.table, it, true) }
            assertEquals(saved, peerRepo.byId("w"))
            assertEquals(repo.nodes("w"), peerRepo.nodes("w"))
            assertEquals(setOf("n", "added"), peerRepo.nodes("w").map { it.id }.toSet())
            for (table in tables) assertEquals(local.allRows(table).sortedBy { it.id }, peer.allRows(table).sortedBy { it.id })
            assertEquals(rootJson["future"], json("agent_workflows", "w")["future"])
            assertEquals(childJson["futureNode"], json("workflow_nodes", "n")["futureNode"])
            assertEquals(imageMarkdown, peerRepo.nodeById("n")!!.markdown)
            peerRepo.update("w", "对端回传", "回程", 0)
            peer.rowsUpdatedSince("agent_workflows", saved.updatedAt).forEach { local.applyRow(it.table, it, true) }
            assertEquals(peerRepo.byId("w"), repo.byId("w"))
            assertEquals(rootJson["future"], json("agent_workflows", "w")["future"])
            // 旧墓碑不能覆盖以更高时间复建的节点。
            val oldTombstone = local.tombstonesSince(watermark).single()
            repo.insertNode(node("remove", name = "复建"))
            local.rowsUpdatedSince("workflow_nodes", saved.updatedAt).forEach { peer.applyRow(it.table, it, true) }
            assertFalse(peer.applyTombstone(oldTombstone.table, oldTombstone, true))
            val beforeDelete = repo.byId("w")!!.updatedAt
            repo.delete("w")
            local.tombstonesSince(beforeDelete).forEach { peer.applyTombstone(it.table, it, true) }
            assertNull(peerRepo.byId("w"))
            assertTrue(peerRepo.nodes("w").isEmpty())
            assertEquals(setOf("w", "n", "added", "remove"), local.tombstonesSince(beforeDelete).map { it.id }.toSet())
        } finally {
            peerDb.close()
        }
    }

    private fun workflow(id: String = "w", name: String = "示例") = Workflow(id, name, "  说明  ", 12, 20)
    private fun node(id: String = "n", workflowId: String = "w", order: Int = 0, name: String = "节点") =
        WorkflowNode(id, workflowId, order, name, markdown(), 13, 20)
    private fun markdown(next: String = "结束", agent: String = "手机操作") =
        "#描述\n节点说明\n#代理者\n$agent\n#操作与结束条件\n执行完成\n#下个节点名称\n$next"
    private fun run(id: String = "run", workflowId: String = "w", status: String = "running", at: Long = 20) =
        WorkflowRun(id, workflowId, 0, "节点", status, "", null, null, "", "[]", 0, 12, at)
    private fun message(id: String = "message", runId: String = "run", at: Long = 20) =
        WorkflowRunMessage(id, runId, 0, "agent", "留言", null, at)

    private fun restart() {
        db.close()
        db = LingjiDesktopDb(file)
        repo = WorkflowRepository(db)
        runs = DesktopWorkflowRunStore(db)
    }

    private suspend fun seed(table: String, id: String, at: Long, json: JsonObject) {
        assertTrue(DesktopSyncLocalStore(db).applyRow(table, SyncRow(table, id, at, json.toString()), false))
    }

    private suspend fun snapshot(): Pair<List<SyncRow>, List<SyncTombstone>> {
        val sync = DesktopSyncLocalStore(db)
        return tables.flatMap { sync.allRows(it).sortedBy { row -> row.id } } to tombstones()
    }

    private suspend fun tombstones(): List<SyncTombstone> = DesktopSyncLocalStore(db).tombstonesSince(-1)
        .sortedWith(compareBy<SyncTombstone> { it.table }.thenBy { it.id })

    private fun json(table: String, id: String): JsonObject = db.read { c ->
        c.prepareStatement("SELECT data FROM $table WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> assertTrue(rs.next()); JsonParser.parseString(rs.getString(1)).asJsonObject }
        }
    }

    private fun sql(statement: String) = db.write { c -> c.createStatement().use { it.execute(statement) }; Unit }
    private fun scalar(statement: String): Long = db.read { c ->
        c.createStatement().use { st -> st.executeQuery(statement).use { rs -> rs.next(); rs.getLong(1) } }
    }
}
