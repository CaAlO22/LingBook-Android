package com.lingji.desktop.data.sync

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.core.sync.SyncLocalStore
import com.lingji.core.sync.SyncRow
import com.lingji.core.sync.SyncTombstone
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.repository.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * 桌面端 [SyncLocalStore]：把 core 同步算法落到 SQLite。
 *
 * - 笔记类表（学科 / 碎片 / 页面 / 文件夹 / 待办）与 Android Room 实体逐列对齐；
 * - 对话、模型与工作流表按「整行 JSON」保存，字段原样透传，
 *   Android 端新增的列不会因桌面端不认识而丢失；
 * - 工作流图片本体不建表：分片下载后落在 [com.lingji.core.sync.WorkflowAssetFiles] 目录，
 *   同步元数据行由 SyncRepository 直接处理，这里只负责实体行。
 */
class DesktopSyncLocalStore(private val db: LingjiDesktopDb) : SyncLocalStore {

    override suspend fun rowsUpdatedSince(table: String, since: Long): List<SyncRow> =
        withContext(Dispatchers.IO) {
            val meta = metaOf(table) ?: return@withContext emptyList()
            db.read { c ->
                c.prepareStatement(
                    "SELECT ${meta.selectColumns()} FROM ${meta.name} WHERE updatedAt > ? ORDER BY updatedAt"
                ).use { ps ->
                    ps.setLong(1, since)
                    ps.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(meta.toRow(rs)) }
                    }
                }
            }
        }

    override suspend fun allRows(table: String): List<SyncRow> = withContext(Dispatchers.IO) {
        val meta = metaOf(table) ?: return@withContext emptyList()
        db.read { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT ${meta.selectColumns()} FROM ${meta.name}").use { rs ->
                    buildList { while (rs.next()) add(meta.toRow(rs)) }
                }
            }
        }
    }

    override suspend fun applyRow(table: String, row: SyncRow, onlyIfNewer: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val meta = metaOf(table) ?: return@withContext false
            val json = runCatching { JsonParser.parseString(row.json).asJsonObject }.getOrNull()
                ?: return@withContext false
            val id = json.get(meta.idField)?.takeIf { it.isJsonPrimitive }?.asString
                ?: row.id.takeIf { it.isNotBlank() }
                ?: return@withContext false
            db.write { c ->
                if (onlyIfNewer) {
                    val local = localUpdatedAtLocked(c, meta, id)
                    if (local != null && local > row.updatedAt) return@write false
                    if (table == TABLE_MODELS) {
                        val deletedAt = c.prepareStatement(
                            "SELECT deletedAt FROM sync_tombstones WHERE tbl = 'model_configs' AND id = ?"
                        ).use { ps ->
                            ps.setString(1, id)
                            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                        }
                        if (deletedAt != null && deletedAt >= row.updatedAt) return@write false
                    }
                }
                if (meta.jsonColumn != null) {
                    upsertJsonRow(c, meta, id, row, json)
                } else {
                    val sql = "INSERT OR REPLACE INTO ${meta.name}(${meta.columns.joinToString(", ")}) " +
                        "VALUES(${meta.columns.joinToString(", ") { "?" }})"
                    c.prepareStatement(sql).use { ps ->
                        meta.columns.forEachIndexed { index, column ->
                            if (column == meta.idField) {
                                ps.setString(index + 1, id)
                            } else {
                                meta.bind(ps, index + 1, column, json)
                            }
                        }
                        ps.executeUpdate()
                    }
                }
                if (table == TABLE_MODELS) {
                    // 接受更新的远端行或显式覆盖恢复后，旧墓碑不应阻止编辑恢复的模型。
                    c.prepareStatement("DELETE FROM sync_tombstones WHERE tbl = 'model_configs' AND id = ?").use { ps ->
                        ps.setString(1, id)
                        ps.executeUpdate()
                    }
                }
                true
            }
        }

    /** 整行 JSON 表：id / 附带索引列 / updatedAt / data 四类列。 */
    private fun upsertJsonRow(
        c: Connection,
        meta: TableMeta,
        id: String,
        row: SyncRow,
        json: JsonObject
    ) {
        val insertColumns = buildList {
            add(meta.idField)
            addAll(meta.indexColumns.keys)
            add("updatedAt")
            add(meta.jsonColumn!!)
        }
        c.prepareStatement(
            "INSERT OR REPLACE INTO ${meta.name}(${insertColumns.joinToString(", ")}) " +
                "VALUES(${insertColumns.joinToString(", ") { "?" }})"
        ).use { ps ->
            var index = 1
            ps.setString(index++, id)
            meta.indexColumns.forEach { (_, field) ->
                ps.setString(index++, json.get(field)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
            }
            ps.setLong(index++, row.updatedAt)
            ps.setString(index, row.json)
            ps.executeUpdate()
        }
    }

    override suspend fun localUpdatedAt(table: String, id: String): Long? = withContext(Dispatchers.IO) {
        val meta = metaOf(table) ?: return@withContext null
        db.read { c -> localUpdatedAtLocked(c, meta, id) }
    }

    private fun localUpdatedAtLocked(c: Connection, meta: TableMeta, id: String): Long? =
        c.prepareStatement("SELECT updatedAt FROM ${meta.name} WHERE ${meta.idField} = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }

    override suspend fun applyTombstone(
        table: String,
        tombstone: SyncTombstone,
        onlyIfNewer: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val meta = metaOf(table) ?: return@withContext false
        db.write { c ->
            val local = localUpdatedAtLocked(c, meta, tombstone.id)
            if (onlyIfNewer && local != null && local > tombstone.deletedAt) return@write false
            when (table) {
                TABLE_MODELS -> {
                    // 保留远端删除证据，防止迟到的本地 CRUD 复用该 ID；不制造新的同步时间。
                    c.prepareStatement(
                        "INSERT INTO sync_tombstones(tbl, id, deletedAt) VALUES('model_configs', ?, ?) " +
                            "ON CONFLICT(tbl, id) DO UPDATE SET deletedAt = MAX(deletedAt, excluded.deletedAt)"
                    ).use { ps ->
                        ps.setString(1, tombstone.id)
                        ps.setLong(2, tombstone.deletedAt)
                        ps.executeUpdate()
                    }
                    SettingsRepository.clearModelReferences(c, setOf(tombstone.id))
                }

                TABLE_SUBJECTS -> {
                    // 学科删除级联清理子表，与 Android 端删除行为一致
                    for (child in listOf(TABLE_FRAGMENTS, TABLE_PAGES, TABLE_TODOS)) {
                        c.prepareStatement("DELETE FROM $child WHERE subjectId = ?").use { ps ->
                            ps.setString(1, tombstone.id)
                            ps.executeUpdate()
                        }
                    }
                }

                TABLE_FOLDERS -> {
                    c.prepareStatement("SELECT parentId FROM folders WHERE id = ?").use { ps ->
                        ps.setString(1, tombstone.id)
                        ps.executeQuery().use { rs ->
                            val parent = if (rs.next()) rs.getString(1) else null
                            c.prepareStatement("UPDATE subjects SET folderId = ? WHERE folderId = ?").use { up ->
                                up.setString(1, parent)
                                up.setString(2, tombstone.id)
                                up.executeUpdate()
                            }
                            c.prepareStatement("UPDATE folders SET parentId = ? WHERE parentId = ?").use { up ->
                                up.setString(1, parent)
                                up.setString(2, tombstone.id)
                                up.executeUpdate()
                            }
                        }
                    }
                }

                TABLE_CONVERSATIONS -> {
                    c.prepareStatement("DELETE FROM $TABLE_MESSAGES WHERE conversation_id = ?").use { ps ->
                        ps.setString(1, tombstone.id)
                        ps.executeUpdate()
                    }
                }

                TABLE_WORKFLOWS -> {
                    c.prepareStatement("DELETE FROM $TABLE_WORKFLOW_NODES WHERE workflowId = ?").use { ps ->
                        ps.setString(1, tombstone.id)
                        ps.executeUpdate()
                    }
                }
            }
            var deleted = 0
            c.prepareStatement("DELETE FROM ${meta.name} WHERE ${meta.idField} = ?").use { ps ->
                ps.setString(1, tombstone.id)
                deleted = ps.executeUpdate()
            }
            deleted > 0
        }
    }

    override suspend fun tombstonesSince(since: Long): List<SyncTombstone> = withContext(Dispatchers.IO) {
        db.read { c ->
            c.prepareStatement(
                "SELECT tbl, id, deletedAt FROM sync_tombstones WHERE deletedAt > ? ORDER BY deletedAt"
            ).use { ps ->
                ps.setLong(1, since)
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(SyncTombstone(rs.getString(1), rs.getString(2), rs.getLong(3)))
                        }
                    }
                }
            }
        }
    }

    override suspend fun deleteTombstonesOlderThan(cutoff: Long) = withContext(Dispatchers.IO) {
        db.write { c ->
            c.prepareStatement("DELETE FROM sync_tombstones WHERE deletedAt < ?").use { ps ->
                ps.setLong(1, cutoff)
                ps.executeUpdate()
            }
        }
        Unit
    }

    override suspend fun clearModelReferences(removedIds: Set<String>) = withContext(Dispatchers.IO) {
        db.write { c -> SettingsRepository.clearModelReferences(c, removedIds) }
    }

    // core 会在 wipe 后仅清理 localIds - cloudIds；此处不能清掉云端仍有的本机选择。
    override suspend fun wipe(tables: List<String>) = withContext(Dispatchers.IO) {
        db.write { c ->
            tables.forEach { table ->
                metaOf(table)?.let { meta -> c.createStatement().use { it.executeUpdate("DELETE FROM ${meta.name}") } }
            }
        }
        Unit
    }

    override suspend fun deleteTombstonesFor(tables: List<String>) = withContext(Dispatchers.IO) {
        val supported = tables.filter { metaOf(it) != null }
        if (supported.isEmpty()) return@withContext
        db.write { c ->
            val placeholders = supported.joinToString(", ") { "?" }
            c.prepareStatement("DELETE FROM sync_tombstones WHERE tbl IN ($placeholders)").use { ps ->
                supported.forEachIndexed { index, table -> ps.setString(index + 1, table) }
                ps.executeUpdate()
            }
        }
        Unit
    }

    private class TableMeta(
        val name: String,
        val idField: String,
        val columns: List<String>,
        val textColumns: Set<String>,
        val booleanColumns: Set<String>,
        /** 非空时该表按整行 JSON 存储（columns 仅 id 字段有效）。 */
        val jsonColumn: String? = null,
        /** JSON 表额外单独建列的字段：列名 -> JSON 字段名。 */
        val indexColumns: Map<String, String> = emptyMap(),
    ) {
        fun selectColumns(): String = if (jsonColumn != null) {
            (listOf(idField) + indexColumns.keys + listOf("updatedAt", jsonColumn)).joinToString(", ")
        } else {
            columns.joinToString(", ")
        }

        fun toRow(rs: ResultSet): SyncRow {
            if (jsonColumn != null) {
                val id = rs.getString(idField) ?: ""
                return SyncRow(name, id, rs.getLong("updatedAt"), rs.getString(jsonColumn))
            }
            val json = JsonObject()
            var updatedAt = 0L
            columns.forEach { column ->
                if (column in booleanColumns) {
                    json.addProperty(column, rs.getInt(column) != 0)
                } else if (column in textColumns) {
                    val value = rs.getString(column)
                    if (value != null) json.addProperty(column, value)
                } else {
                    val value = rs.getLong(column)
                    json.addProperty(column, value)
                    if (column == "updatedAt") updatedAt = value
                }
            }
            val id = json.get(idField)?.asString ?: ""
            return SyncRow(name, id, updatedAt, json.toString())
        }

        fun bind(ps: PreparedStatement, index: Int, column: String, json: JsonObject) {
            val value = json.get(column)?.takeIf { !it.isJsonNull }
            when {
                value == null -> {
                    if (column in nullableColumns) ps.setNull(index, java.sql.Types.NULL)
                    else if (column in booleanColumns) ps.setInt(index, 0)
                    else if (column in textColumns) ps.setString(index, defaults[column] ?: "")
                    else ps.setLong(index, 0L)
                }

                column in booleanColumns -> {
                    // Android Gson 输出 true/false；兼容旧数据里的 0/1
                    val bool = runCatching { value.asBoolean }.getOrElse {
                        runCatching { value.asInt != 0 }.getOrDefault(false)
                    }
                    ps.setInt(index, if (bool) 1 else 0)
                }

                column in textColumns -> ps.setString(index, value.asString)

                else -> ps.setLong(index, runCatching { value.asLong }.getOrDefault(0L))
            }
        }
    }

    companion object {
        private const val TABLE_SUBJECTS = "subjects"
        private const val TABLE_FRAGMENTS = "fragments"
        private const val TABLE_PAGES = "notebook_pages"
        private const val TABLE_FOLDERS = "folders"
        private const val TABLE_TODOS = "todo_items"
        private const val TABLE_MODELS = "model_configs"
        private const val TABLE_CONVERSATIONS = "home_conversations"
        private const val TABLE_MESSAGES = "home_messages"
        private const val TABLE_WORKFLOWS = "agent_workflows"
        private const val TABLE_WORKFLOW_NODES = "workflow_nodes"

        private val nullableColumns = setOf("prevAggregatedNote", "lastOpenedPageId", "folderId", "parentId")

        private val defaults = mapOf("todoRepeatType" to "ONCE")

        private val subjectMeta = TableMeta(
            name = TABLE_SUBJECTS,
            idField = "id",
            columns = listOf(
                "id", "title", "type", "aggregatedNote", "prevAggregatedNote", "studyPlan", "createdAt",
                "orderIndex", "pageIndexJson", "lastOpenedPageId", "folderId", "todoRepeatType",
                "todoRepeatDays", "todoIntervalDays", "todoRepeatAnchorAt", "todoLastResetAt",
                "todoReminderEnabled", "todoReminderMinutes", "todoReminderAt", "todoAutoSortDone", "updatedAt",
            ),
            textColumns = setOf(
                "id", "title", "type", "aggregatedNote", "prevAggregatedNote", "studyPlan", "pageIndexJson",
                "lastOpenedPageId", "folderId", "todoRepeatType", "todoRepeatDays",
            ),
            booleanColumns = setOf("todoReminderEnabled", "todoAutoSortDone"),
        )

        private val fragmentMeta = TableMeta(
            name = TABLE_FRAGMENTS,
            idField = "id",
            columns = listOf("id", "subjectId", "content", "timestamp", "isUnmerged", "updatedAt"),
            textColumns = setOf("id", "subjectId", "content"),
            booleanColumns = setOf("isUnmerged"),
        )

        private val pageMeta = TableMeta(
            name = TABLE_PAGES,
            idField = "id",
            columns = listOf(
                "id", "subjectId", "title", "content", "orderIndex", "createdAt", "updatedAt", "indexedAt",
            ),
            textColumns = setOf("id", "subjectId", "title", "content"),
            booleanColumns = emptySet(),
        )

        private val folderMeta = TableMeta(
            name = TABLE_FOLDERS,
            idField = "id",
            columns = listOf("id", "name", "orderIndex", "createdAt", "updatedAt", "parentId"),
            textColumns = setOf("id", "name", "parentId"),
            booleanColumns = emptySet(),
        )

        private val todoMeta = TableMeta(
            name = TABLE_TODOS,
            idField = "id",
            columns = listOf(
                "id", "subjectId", "content", "isDone", "sortOrder", "createdAt", "updatedAt",
                "reminderEnabled", "reminderMinutes", "reminderAt", "completedAt",
            ),
            textColumns = setOf("id", "subjectId", "content"),
            booleanColumns = setOf("isDone", "reminderEnabled"),
        )

        private val modelMeta = TableMeta(
            name = TABLE_MODELS,
            idField = "id",
            columns = listOf("id"),
            textColumns = emptySet(),
            booleanColumns = emptySet(),
            jsonColumn = "data",
        )

        private val conversationMeta = TableMeta(
            name = TABLE_CONVERSATIONS,
            idField = "id",
            columns = listOf("id"),
            textColumns = emptySet(),
            booleanColumns = emptySet(),
            jsonColumn = "data",
        )

        private val messageMeta = TableMeta(
            name = TABLE_MESSAGES,
            idField = "id",
            columns = listOf("id"),
            textColumns = emptySet(),
            booleanColumns = emptySet(),
            jsonColumn = "data",
            indexColumns = mapOf("conversation_id" to "conversation_id"),
        )

        private val workflowMeta = TableMeta(
            name = TABLE_WORKFLOWS,
            idField = "id",
            columns = listOf("id"),
            textColumns = emptySet(),
            booleanColumns = emptySet(),
            jsonColumn = "data",
        )

        private val workflowNodeMeta = TableMeta(
            name = TABLE_WORKFLOW_NODES,
            idField = "id",
            columns = listOf("id"),
            textColumns = emptySet(),
            booleanColumns = emptySet(),
            jsonColumn = "data",
            indexColumns = mapOf("workflowId" to "workflowId"),
        )

        private val extras = listOf("diary", "habits", "impressions", "profile_clues").map { name ->
            val id = if (name == "habits") "key" else "id"
            TableMeta(name, id, listOf(id), emptySet(), emptySet(), jsonColumn = "data")
        }
        private val metas = extras + listOf(
            TableMeta("agent_memories", "id", listOf("id", "content", "category", "createdAt", "updatedAt"),
                setOf("id", "content", "category"), emptySet()),
            subjectMeta, fragmentMeta, pageMeta, folderMeta, todoMeta, modelMeta,
            conversationMeta, messageMeta, workflowMeta, workflowNodeMeta,
        )

        private fun metaOf(table: String): TableMeta? = metas.firstOrNull { it.name == table }
    }
}
