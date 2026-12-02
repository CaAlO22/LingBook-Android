package com.lingji.desktop.data.sync

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.core.sync.SyncConfig
import com.lingji.core.sync.SyncConfigStore
import com.lingji.core.sync.SyncLocalStore
import com.lingji.core.sync.SyncRow
import com.lingji.core.sync.SyncTombstone
import com.lingji.desktop.data.db.LingjiDesktopDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.ResultSet

/**
 * 桌面端 [SyncLocalStore]：把 core 同步算法落到 SQLite 的 5 张笔记表。
 *
 * 表结构与 Android Room 实体对齐，行 JSON 的字段名 / 布尔类型也保持一致，
 * 因此与 Android 端互为可见；Android 独有的会话、日记、摘要、模型配置表本端暂不落地，
 * 收到这些表的数据时安静跳过（不影响笔记类同步）。
 */
class DesktopSyncLocalStore(private val db: LingjiDesktopDb) : SyncLocalStore {

    override suspend fun rowsUpdatedSince(table: String, since: Long): List<SyncRow> =
        withContext(Dispatchers.IO) {
            val meta = metaOf(table) ?: return@withContext emptyList()
            db.read { c ->
                c.prepareStatement(
                    "SELECT ${meta.columns.joinToString(", ")} FROM ${meta.name} WHERE updatedAt > ? ORDER BY updatedAt"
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
                st.executeQuery("SELECT ${meta.columns.joinToString(", ")} FROM ${meta.name}").use { rs ->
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
                }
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
                true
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
            var deleted = 0
            if (table == TABLE_SUBJECTS) {
                // 学科删除级联清理子表，与 Android 端删除行为一致
                for (child in listOf(TABLE_FRAGMENTS, TABLE_PAGES, TABLE_TODOS)) {
                    c.prepareStatement("DELETE FROM $child WHERE subjectId = ?").use { ps ->
                        ps.setString(1, tombstone.id)
                        ps.executeUpdate()
                    }
                }
            }
            if (table == TABLE_FOLDERS) {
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
    ) {
        fun toRow(rs: ResultSet): SyncRow {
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

        fun bind(ps: java.sql.PreparedStatement, index: Int, column: String, json: JsonObject) {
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
                "reminderEnabled", "reminderMinutes", "reminderAt",
            ),
            textColumns = setOf("id", "subjectId", "content"),
            booleanColumns = setOf("isDone", "reminderEnabled"),
        )

        private val metas = listOf(subjectMeta, fragmentMeta, pageMeta, folderMeta, todoMeta)

        private fun metaOf(table: String): TableMeta? = metas.firstOrNull { it.name == table }
    }
}
