package com.lingji.desktop.data.repository

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowNode
import com.lingji.agent.model.WorkflowNotebookEntry
import com.lingji.agent.model.WorkflowRun
import com.lingji.agent.model.WorkflowRunMessage
import com.lingji.agent.port.WorkflowNotebookStore
import com.lingji.agent.port.WorkflowRunStore
import com.lingji.agent.port.WorkflowStore
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.desktop.data.db.LingjiDesktopDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection

/** 工作流定义复用 v6 JSON 表；只补丁已知字段，不处理图片文件。 */
class WorkflowRepository(private val db: LingjiDesktopDb) : WorkflowStore {
    override suspend fun all(): List<Workflow> = withContext(Dispatchers.IO) {
        db.read { c -> workflowRows(c).map { it.value() } }
    }

    override suspend fun byId(id: String): Workflow? = withContext(Dispatchers.IO) {
        db.read { c -> workflowRow(c, id)?.value() }
    }

    override suspend fun byName(name: String): Workflow? = withContext(Dispatchers.IO) {
        db.read { c -> workflowByName(c, name.trim())?.value() }
    }

    override suspend fun nodes(workflowId: String): List<WorkflowNode> = withContext(Dispatchers.IO) {
        db.read { c -> nodeRows(c, workflowId).map { it.value() } }
    }

    override suspend fun nodeById(nodeId: String): WorkflowNode? = withContext(Dispatchers.IO) {
        db.read { c -> nodeRow(c, nodeId)?.value() }
    }

    /**
     * 编辑器的原子入口：列表顺序成为 orderIndex；名称、描述与 Markdown 去首尾空白。
     * 保留旧 createdAt / 未知字段，只为真正移除的节点写墓碑，返回实际保存的工作流。
     * WorkflowStore 的逐项接口用于共享工具的分步写入，完整图校验仅在此入口执行。
     */
    suspend fun save(workflow: Workflow, nodes: List<WorkflowNode>): Workflow = write { c ->
        requireEditable(c, workflow.id)
        validateWorkflow(c, workflow)
        require(nodes.map { it.id }.distinct().size == nodes.size) { "节点 ID 重复" }
        nodes.forEach { node ->
            require(node.workflowId == workflow.id) { "节点不属于该工作流：${node.id}" }
            validateNodeOwner(c, node)
        }
        val errors = WorkflowMarkdown.validate(nodes.map { it.name to it.markdown })
        require(errors.isEmpty()) { errors.joinToString("；") }
        val old = workflowRow(c, workflow.id)
        val oldNodes = nodeRows(c, workflow.id).associateBy { it.id }
        val now = nextTimestamp(c, maxOf(workflow.updatedAt, nodes.maxOfOrNull { it.updatedAt } ?: 0L))
        val saved = putWorkflow(c, workflow, old, now)
        val keptIds = nodes.map { it.id }.toSet()
        oldNodes.keys.filterNot { it in keptIds }.forEach { removeNode(c, it, now) }
        nodes.forEachIndexed { index, node ->
            putNode(c, node.copy(orderIndex = index), oldNodes[node.id], now)
        }
        saved
    }

    override suspend fun insert(workflow: Workflow) = write { c ->
        requireEditable(c, workflow.id)
        validateWorkflow(c, workflow)
        putWorkflow(c, workflow, workflowRow(c, workflow.id), nextTimestamp(c, workflow.updatedAt))
        Unit
    }

    override suspend fun update(id: String, name: String, description: String, updatedAt: Long) = write { c ->
        requireEditable(c, id)
        val old = workflowRow(c, id) ?: return@write
        val value = old.value().copy(name = name, description = description)
        validateWorkflow(c, value)
        putWorkflow(c, value, old, nextTimestamp(c, updatedAt))
        Unit
    }

    override suspend fun delete(id: String) = write { c ->
        requireEditable(c, id)
        // 删除只用索引列，即使同步来的 JSON 不可解析也能完整生成墓碑。
        val nodeIds = nodeIds(c, id)
        val exists = c.prepareStatement("SELECT 1 FROM agent_workflows WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { it.next() }
        }
        if (!exists && nodeIds.isEmpty()) return@write
        val now = nextTimestamp(c)
        nodeIds.forEach { removeNode(c, it, now) }
        if (exists) {
            tombstone(c, "agent_workflows", id, now)
            c.prepareStatement("DELETE FROM agent_workflows WHERE id = ?").use { ps ->
                ps.setString(1, id)
                ps.executeUpdate()
            }
        }
        Unit
    }

    override suspend fun insertNode(node: WorkflowNode) = writeNode(node, mustExist = false)

    override suspend fun updateNode(node: WorkflowNode) = writeNode(node, mustExist = true)

    private suspend fun writeNode(node: WorkflowNode, mustExist: Boolean) = write { c ->
        requireEditable(c, node.workflowId)
        validateNodeOwner(c, node)
        val old = nodeRow(c, node.id)
        if (mustExist && old == null) return@write
        val parent = requireNotNull(workflowRow(c, node.workflowId)) { "工作流不存在：${node.workflowId}" }
        val now = nextTimestamp(c, node.updatedAt)
        putNode(c, node, old, now)
        putWorkflow(c, parent.value(), parent, now)
        Unit
    }

    override suspend fun deleteNodes(workflowId: String) = write { c ->
        requireEditable(c, workflowId)
        val ids = nodeIds(c, workflowId)
        if (ids.isEmpty()) return@write
        val now = nextTimestamp(c)
        ids.forEach { removeNode(c, it, now) }
        workflowRow(c, workflowId)?.let { putWorkflow(c, it.value(), it, now) }
        Unit
    }

    private suspend fun <T> write(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        db.write { c ->
            createRunSchema(c)
            block(c)
        }
    }

    private fun requireEditable(c: Connection, id: String) {
        c.prepareStatement(
            "SELECT 1 FROM workflow_runs WHERE workflowId = ? AND status IN ('running', 'paused') LIMIT 1"
        ).use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs ->
                check(!rs.next()) { "该工作流有正在执行/暂停的运行，请先终止" }
            }
        }
    }

    private fun validateWorkflow(c: Connection, workflow: Workflow) {
        require(workflow.id.isNotBlank()) { "工作流 ID 不能为空" }
        require(workflow.name.isNotBlank()) { "请填写工作流名称" }
        require(workflowByName(c, workflow.name.trim(), workflow.id) == null) { "已存在同名工作流" }
    }

    private fun validateNodeOwner(c: Connection, node: WorkflowNode) {
        require(node.id.isNotBlank()) { "节点 ID 不能为空" }
        require(node.name.isNotBlank()) { "请填写节点名称" }
        val owner = c.prepareStatement("SELECT workflowId FROM workflow_nodes WHERE id = ?").use { ps ->
            ps.setString(1, node.id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
        require(owner == null || owner == node.workflowId) { "节点 ID 已被其它工作流占用：${node.id}" }
    }

    private data class WorkflowRow(val id: String, val updatedAt: Long, val json: JsonObject) {
        fun value() = Workflow(id, json.text("name").orEmpty(), json.text("description").orEmpty(),
            json.number("createdAt") ?: 0L, updatedAt)
    }

    private data class NodeRow(val id: String, val workflowId: String, val updatedAt: Long, val json: JsonObject) {
        fun value() = WorkflowNode(id, workflowId, (json.number("orderIndex") ?: 0L).toInt(),
            json.text("name").orEmpty(), json.text("markdown").orEmpty(), json.number("createdAt") ?: 0L, updatedAt)
    }

    private fun workflowRows(c: Connection): List<WorkflowRow> = c.createStatement().use { st ->
        st.executeQuery("SELECT id, updatedAt, data FROM agent_workflows ORDER BY updatedAt DESC, id").use { rs ->
            buildList { while (rs.next()) add(WorkflowRow(rs.getString(1), rs.getLong(2), parse(rs.getString(3)))) }
        }
    }

    private fun workflowRow(c: Connection, id: String): WorkflowRow? =
        c.prepareStatement("SELECT updatedAt, data FROM agent_workflows WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) WorkflowRow(id, rs.getLong(1), parse(rs.getString(2))) else null }
        }

    // 与 Room 的 COLLATE NOCASE 一致（SQLite ASCII 大小写规则）。排除自身后仍检查全部同名行。
    private fun workflowByName(c: Connection, name: String, excluding: String? = null): WorkflowRow? =
        c.prepareStatement(
            "SELECT id, updatedAt, data FROM agent_workflows " +
                "WHERE trim(json_extract(data, '$.name')) = ? COLLATE NOCASE AND (? IS NULL OR id <> ?) " +
                "ORDER BY updatedAt DESC, id LIMIT 1"
        ).use { ps ->
            ps.setString(1, name)
            ps.setString(2, excluding)
            ps.setString(3, excluding)
            ps.executeQuery().use { rs ->
                if (rs.next()) WorkflowRow(rs.getString(1), rs.getLong(2), parse(rs.getString(3))) else null
            }
        }

    private fun nodeRows(c: Connection, workflowId: String): List<NodeRow> =
        c.prepareStatement("SELECT id, updatedAt, data FROM workflow_nodes WHERE workflowId = ?").use { ps ->
            ps.setString(1, workflowId)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(NodeRow(rs.getString(1), workflowId, rs.getLong(2), parse(rs.getString(3)))) }
                    .sortedWith(compareBy<NodeRow> { it.value().orderIndex }.thenBy { it.id })
            }
        }

    private fun nodeRow(c: Connection, id: String): NodeRow? =
        c.prepareStatement("SELECT workflowId, updatedAt, data FROM workflow_nodes WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs ->
                if (rs.next()) NodeRow(id, rs.getString(1), rs.getLong(2), parse(rs.getString(3))) else null
            }
        }

    private fun nodeIds(c: Connection, workflowId: String): List<String> =
        c.prepareStatement("SELECT id FROM workflow_nodes WHERE workflowId = ?").use { ps ->
            ps.setString(1, workflowId)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    private fun putWorkflow(c: Connection, value: Workflow, old: WorkflowRow?, now: Long): Workflow {
        val saved = value.copy(name = value.name.trim(), description = value.description.trim(),
            createdAt = old?.value()?.createdAt ?: value.createdAt, updatedAt = now)
        val json = patch(old?.json, saved)
        c.prepareStatement(
            "INSERT INTO agent_workflows(id, updatedAt, data) VALUES(?, ?, ?) " +
                "ON CONFLICT(id) DO UPDATE SET updatedAt = excluded.updatedAt, data = excluded.data"
        ).use { ps ->
            ps.setString(1, saved.id)
            ps.setLong(2, now)
            ps.setString(3, json.toString())
            ps.executeUpdate()
        }
        return saved
    }

    private fun putNode(c: Connection, value: WorkflowNode, old: NodeRow?, now: Long) {
        val saved = value.copy(name = value.name.trim(), markdown = value.markdown.trim(),
            createdAt = old?.value()?.createdAt ?: value.createdAt, updatedAt = now)
        val json = patch(old?.json, saved)
        c.prepareStatement(
            "INSERT INTO workflow_nodes(id, workflowId, updatedAt, data) VALUES(?, ?, ?, ?) " +
                "ON CONFLICT(id) DO UPDATE SET updatedAt = excluded.updatedAt, data = excluded.data"
        ).use { ps ->
            ps.setString(1, saved.id)
            ps.setString(2, saved.workflowId)
            ps.setLong(3, now)
            ps.setString(4, json.toString())
            ps.executeUpdate()
        }
    }

    /** 严格越过两类定义行、墓碑及工作流同步水位；不依赖内存时钟状态。 */
    private fun nextTimestamp(c: Connection, floor: Long = 0L): Long {
        val previous = c.createStatement().use { st ->
            st.executeQuery(
                """
                SELECT MAX(t) FROM (
                    SELECT MAX(updatedAt) AS t FROM agent_workflows
                    UNION ALL SELECT MAX(updatedAt) FROM workflow_nodes
                    UNION ALL SELECT MAX(deletedAt) FROM sync_tombstones
                        WHERE tbl IN ('agent_workflows', 'workflow_nodes')
                    UNION ALL SELECT CAST(value AS INTEGER) FROM meta WHERE key = 'sync_wm_workflows'
                )
                """.trimIndent()
            ).use { rs -> rs.next(); rs.getLong(1) }
        }
        return maxOf(System.currentTimeMillis(), Math.addExact(maxOf(previous, floor), 1L))
    }

    private fun removeNode(c: Connection, id: String, now: Long) {
        tombstone(c, "workflow_nodes", id, now)
        c.prepareStatement("DELETE FROM workflow_nodes WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeUpdate()
        }
    }

    private fun tombstone(c: Connection, table: String, id: String, now: Long) {
        c.prepareStatement(
            "INSERT INTO sync_tombstones(tbl, id, deletedAt) VALUES(?, ?, ?) " +
                "ON CONFLICT(tbl, id) DO UPDATE SET deletedAt = MAX(deletedAt, excluded.deletedAt)"
        ).use { ps ->
            ps.setString(1, table)
            ps.setString(2, id)
            ps.setLong(3, now)
            ps.executeUpdate()
        }
    }
}

/** 仅本地的运行状态与留言，不注册到 v6 同步，也不推进 schema_version。 */
class DesktopWorkflowRunStore(private val db: LingjiDesktopDb) : WorkflowRunStore {
    override suspend fun run(id: String): WorkflowRun? = read { c -> runRow(c, id)?.let { runValue(it) } }

    override suspend fun active(): List<WorkflowRun> = read { c ->
        c.createStatement().use { st ->
            st.executeQuery("SELECT data FROM workflow_runs WHERE status IN ('running', 'paused') ORDER BY updatedAt DESC, id").use { rs ->
                buildList { while (rs.next()) add(runValue(parse(rs.getString(1)))) }
            }
        }
    }

    override suspend fun recent(limit: Int): List<WorkflowRun> = read { c ->
        c.prepareStatement("SELECT data FROM workflow_runs ORDER BY updatedAt DESC, id LIMIT ?").use { ps ->
            ps.setInt(1, limit)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(runValue(parse(rs.getString(1)))) } }
        }
    }

    override suspend fun insert(run: WorkflowRun) = write { c -> putRun(c, run, workflowGson.toJsonTree(run).asJsonObject) }

    override suspend fun updateProgress(id: String, nodeIndex: Int, nodeName: String, handoff: String, status: String, at: Long) =
        mutate(id) { it.copy(currentNodeIndex = nodeIndex, currentNodeName = nodeName, handoff = handoff, status = status, updatedAt = at) }

    override suspend fun setPaused(id: String, question: String, image: String?, at: Long) =
        mutate(id) { it.copy(status = "paused", pendingQuestion = question, pendingImage = image, updatedAt = at) }

    override suspend fun updateVisitCount(id: String, count: Int, at: Long) =
        mutate(id) { it.copy(visitCount = count, updatedAt = at) }

    override suspend fun finish(id: String, status: String, at: Long) =
        mutate(id) { it.copy(status = status, pendingQuestion = null, pendingImage = null, updatedAt = at) }

    override suspend fun insertMessage(message: WorkflowRunMessage) = write { c ->
        c.prepareStatement(
            "INSERT INTO workflow_run_messages(id, runId, timestamp, data) VALUES(?, ?, ?, ?) " +
                "ON CONFLICT(id) DO UPDATE SET runId = excluded.runId, timestamp = excluded.timestamp, data = excluded.data"
        ).use { ps ->
            ps.setString(1, message.id)
            ps.setString(2, message.runId)
            ps.setLong(3, message.timestamp)
            ps.setString(4, workflowGson.toJson(message))
            ps.executeUpdate()
        }
        Unit
    }

    override suspend fun messages(runId: String): List<WorkflowRunMessage> = read { c ->
        c.prepareStatement("SELECT data FROM workflow_run_messages WHERE runId = ? ORDER BY timestamp, rowid").use { ps ->
            ps.setString(1, runId)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(workflowGson.fromJson(rs.getString(1), WorkflowRunMessage::class.java)) }
            }
        }
    }

    /** 本地历史清理：运行、留言、记事本同事务删除，无同步墓碑。 */
    suspend fun delete(id: String) = write { c ->
        c.prepareStatement("DELETE FROM workflow_run_messages WHERE runId = ?").use { ps ->
            ps.setString(1, id)
            ps.executeUpdate()
        }
        c.prepareStatement("DELETE FROM workflow_notebook_entries WHERE runId = ?").use { ps ->
            ps.setString(1, id)
            ps.executeUpdate()
        }
        c.prepareStatement("DELETE FROM workflow_runs WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeUpdate()
        }
        Unit
    }

    private suspend fun mutate(id: String, transform: (WorkflowRun) -> WorkflowRun) = write { c ->
        val json = runRow(c, id) ?: return@write
        val saved = transform(runValue(json))
        putRun(c, saved, patch(json, saved))
    }

    private fun runRow(c: Connection, id: String): JsonObject? =
        c.prepareStatement("SELECT data FROM workflow_runs WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) parse(rs.getString(1)) else null }
        }

    private fun runValue(json: JsonObject): WorkflowRun = workflowGson.fromJson(json, WorkflowRun::class.java)

    private fun putRun(c: Connection, value: WorkflowRun, json: JsonObject) {
        c.prepareStatement(
            "INSERT INTO workflow_runs(id, workflowId, status, updatedAt, data) VALUES(?, ?, ?, ?, ?) " +
                "ON CONFLICT(id) DO UPDATE SET workflowId = excluded.workflowId, status = excluded.status, " +
                "updatedAt = excluded.updatedAt, data = excluded.data"
        ).use { ps ->
            ps.setString(1, value.id)
            ps.setString(2, value.workflowId)
            ps.setString(3, value.status)
            ps.setLong(4, value.updatedAt)
            ps.setString(5, json.toString())
            ps.executeUpdate()
        }
    }

    private suspend fun <T> read(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        db.read { c -> createRunSchema(c); block(c) }
    }

    private suspend fun <T> write(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        db.write { c -> createRunSchema(c); block(c) }
    }
}

/**
 * 桌面端运行记事本：与运行历史同库本地存储，不参与同步。
 *
 * 主键 (runId, entryKey)，覆盖写保留首次 createdAt；prune 只清「已进入终态且超期」
 * 的运行条目与运行记录已删除的孤立条目，正在运行/暂停等待回答的一律保留。
 */
class DesktopWorkflowNotebookStore(private val db: LingjiDesktopDb) : WorkflowNotebookStore {

    override suspend fun entries(runId: String): List<WorkflowNotebookEntry> = read { c ->
        c.prepareStatement(
            "SELECT data FROM workflow_notebook_entries WHERE runId = ? " +
                "ORDER BY updatedAt DESC, entryKey"
        ).use { ps ->
            ps.setString(1, runId)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(entryValue(parse(rs.getString(1)))) }
            }
        }
    }

    override suspend fun entry(runId: String, key: String): WorkflowNotebookEntry? = read { c ->
        c.prepareStatement("SELECT data FROM workflow_notebook_entries WHERE runId = ? AND entryKey = ?").use { ps ->
            ps.setString(1, runId)
            ps.setString(2, key)
            ps.executeQuery().use { rs -> if (rs.next()) entryValue(parse(rs.getString(1))) else null }
        }
    }

    override suspend fun put(entry: WorkflowNotebookEntry) = write { c ->
        val createdAt = c.prepareStatement(
            "SELECT data FROM workflow_notebook_entries WHERE runId = ? AND entryKey = ?"
        ).use { ps ->
            ps.setString(1, entry.runId)
            ps.setString(2, entry.key)
            ps.executeQuery().use { rs -> if (rs.next()) entryValue(parse(rs.getString(1))).createdAt else null }
        } ?: entry.createdAt
        val saved = entry.copy(createdAt = createdAt)
        c.prepareStatement(
            "INSERT INTO workflow_notebook_entries(runId, entryKey, updatedAt, data) VALUES(?, ?, ?, ?) " +
                "ON CONFLICT(runId, entryKey) DO UPDATE SET updatedAt = excluded.updatedAt, data = excluded.data"
        ).use { ps ->
            ps.setString(1, saved.runId)
            ps.setString(2, saved.key)
            ps.setLong(3, saved.updatedAt)
            ps.setString(4, workflowGson.toJson(saved))
            ps.executeUpdate()
        }
        Unit
    }

    override suspend fun prune(before: Long) = write { c ->
        c.prepareStatement(
            "DELETE FROM workflow_notebook_entries WHERE runId NOT IN (SELECT id FROM workflow_runs) " +
                "OR (updatedAt < ? AND runId NOT IN (SELECT id FROM workflow_runs WHERE status IN ('running', 'paused')))"
        ).use { ps ->
            ps.setLong(1, before)
            ps.executeUpdate()
        }
        Unit
    }

    private fun entryValue(json: JsonObject): WorkflowNotebookEntry =
        workflowGson.fromJson(json, WorkflowNotebookEntry::class.java)

    private suspend fun <T> read(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        db.read { c -> createRunSchema(c); block(c) }
    }

    private suspend fun <T> write(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        db.write { c -> createRunSchema(c); block(c) }
    }
}

// 构造器不做磁盘 IO；三类首次访问都可独立建表，且始终使用当前锁内的 connection，不嵌套事务。
private fun createRunSchema(c: Connection) {
    c.createStatement().use { st ->
        st.executeUpdate("""
            CREATE TABLE IF NOT EXISTS workflow_runs (
                id TEXT PRIMARY KEY NOT NULL,
                workflowId TEXT NOT NULL,
                status TEXT NOT NULL,
                updatedAt INTEGER NOT NULL,
                data TEXT NOT NULL
            )
        """.trimIndent())
        st.executeUpdate("""
            CREATE TABLE IF NOT EXISTS workflow_run_messages (
                id TEXT PRIMARY KEY NOT NULL,
                runId TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                data TEXT NOT NULL
            )
        """.trimIndent())
        // 运行记事本：(runId, entryKey) 唯一，值整份存 JSON，列只留排序/清理用的字段
        st.executeUpdate("""
            CREATE TABLE IF NOT EXISTS workflow_notebook_entries (
                runId TEXT NOT NULL,
                entryKey TEXT NOT NULL,
                updatedAt INTEGER NOT NULL,
                data TEXT NOT NULL,
                PRIMARY KEY (runId, entryKey)
            )
        """.trimIndent())
        st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_workflow_runs_active ON workflow_runs(workflowId, status)")
        st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_workflow_runs_recent ON workflow_runs(updatedAt DESC)")
        st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_workflow_run_messages_run ON workflow_run_messages(runId, timestamp)")
        st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_workflow_notebook_run ON workflow_notebook_entries(runId, updatedAt DESC)")
    }
}

private val workflowGson = GsonBuilder().serializeNulls().create()
private fun parse(data: String): JsonObject = JsonParser.parseString(data).asJsonObject
private fun JsonObject.text(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
private fun JsonObject.number(key: String): Long? = text(key)?.toLongOrNull()
private fun patch(old: JsonObject?, value: Any): JsonObject = (old ?: JsonObject()).apply {
    workflowGson.toJsonTree(value).asJsonObject.entrySet().forEach { (key, field) -> add(key, field) }
}
