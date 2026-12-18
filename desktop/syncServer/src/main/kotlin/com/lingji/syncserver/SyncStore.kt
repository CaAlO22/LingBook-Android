package com.lingji.syncserver

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/** 资产接口的可预期错误：HTTP 状态码 + 机器可读错误码 + 附加字段。 */
class ApiError(
    val status: Int,
    val code: String,
    message: String,
    val extra: Map<String, Any?> = emptyMap(),
) : Exception(message)

/**
 * SQLite 存储，语义逐条对齐 Python 版 `SyncStore`。
 *
 * 合并规则与 Python 完全一致：
 *  - 实体按 updatedAt 做 Last-Write-Wins；
 *  - 墓碑 deletedAt >= 实体 updatedAt 时删除胜出；
 *  - 响应只返回 (lastRev, 本轮开始前的 baseRev] 的变更，避免把本轮自己推送的数据回声；
 *  - 资产二进制走 staging -> 校验整张 sha256 -> 原子落位，工作流删除时级联清理。
 */
class SyncStore(
    val dbFile: File,
    val assetDir: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    private val gson = Gson()
    private val lock = Any()

    private val conn: Connection by lazy {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath.replace('\\', '/')}").also { c ->
            c.createStatement().use { st ->
                st.execute("PRAGMA journal_mode=WAL")
                st.execute("PRAGMA synchronous=NORMAL")
            }
            c.createStatement().use { st ->
                SCHEMA_STATEMENTS.forEach { st.executeUpdate(it) }
            }
        }
    }

    init {
        dbFile.parentFile?.mkdirs()
        filesRoot.mkdirs()
        stagingRoot.mkdirs()
        conn // 触发建表与种子
        seedCatalogIfEmpty()
        normalizeCatalogTimestamp()
        cleanupOrphans()
    }

    /** 早期版本把 catalog_updated_at 截断成 Int；毫秒时间戳必然 >= 1e12，小于即修正。 */
    private fun normalizeCatalogTimestamp() = writeTx { c ->
        val current = c.metaLong("catalog_updated_at")
        if (current in 1..999_999_999_999L) c.setMetaLong("catalog_updated_at", clock())
    }

    fun close() = synchronized(lock) { runCatching { conn.close() } }

    // ── 基础工具 ──

    private fun <T> read(block: (Connection) -> T): T = synchronized(lock) { block(conn) }

    private fun <T> writeTx(block: (Connection) -> T): T = synchronized(lock) {
        val c = conn
        c.autoCommit = false
        try {
            val result = block(c)
            c.commit()
            result
        } catch (t: Throwable) {
            runCatching { c.rollback() }
            throw t
        } finally {
            c.autoCommit = true
        }
    }

    private fun PreparedStatement.queryRows(block: (ResultSet) -> Unit) {
        executeQuery().use { rs -> block(rs) }
    }

    private fun Connection.metaInt(key: String, default: Int = 0): Int =
        prepareStatement("SELECT value FROM meta WHERE key=?").use { ps ->
            ps.setString(1, key)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else default }
        }

    private fun Connection.setMetaInt(key: String, value: Int) {
        prepareStatement(
            "INSERT INTO meta(key, value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value"
        ).use { ps ->
            ps.setString(1, key)
            ps.setInt(2, value)
            ps.executeUpdate()
        }
    }

    private fun Connection.metaLong(key: String, default: Long = 0L): Long =
        prepareStatement("SELECT value FROM meta WHERE key=?").use { ps ->
            ps.setString(1, key)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else default }
        }

    private fun Connection.setMetaLong(key: String, value: Long) {
        prepareStatement(
            "INSERT INTO meta(key, value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value"
        ).use { ps ->
            ps.setString(1, key)
            ps.setLong(2, value)
            ps.executeUpdate()
        }
    }

    private fun Connection.nextRev(): Int {
        createStatement().use { st ->
            st.executeUpdate("INSERT INTO meta(key, value) VALUES('rev', 0) ON CONFLICT(key) DO NOTHING")
            st.executeUpdate("UPDATE meta SET value = value + 1 WHERE key = 'rev'")
        }
        return prep("SELECT value FROM meta WHERE key='rev'") { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }

    private fun <T> Connection.prep(sql: String, block: (ResultSet) -> T): T =
        prepareStatement(sql).use { ps -> ps.executeQuery().use(block) }

    private fun Connection.logChange(
        rev: Int, tbl: String, id: String, action: String, device: String, label: String = "",
    ) {
        prepareStatement(
            "INSERT INTO change_log(rev, tbl, id, action, device, at, label) VALUES(?,?,?,?,?,?,?)"
        ).use { ps ->
            ps.setInt(1, rev)
            ps.setString(2, tbl)
            ps.setString(3, id)
            ps.setString(4, action)
            ps.setString(5, device)
            ps.setLong(6, clock())
            ps.setString(7, label)
            ps.executeUpdate()
        }
        createStatement().use { st ->
            st.executeUpdate("DELETE FROM change_log WHERE seq <= (SELECT MAX(seq) FROM change_log) - 5000")
        }
    }

    /** 与管理台一致的实体可读描述（Python `_entity_label`）。 */
    private fun Connection.entityLabel(tbl: String, data: JsonObject?): String {
        if (data == null) return ""
        fun text(key: String) = data.get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        return when (tbl) {
            "folders" -> {
                val path = folderPath(text("parentId"))
                "文件夹「${text("name")}」" + if (path.isNotEmpty()) "（位于 $path）" else "（顶层）"
            }
            "subjects" -> {
                val path = folderPath(text("folderId"))
                "笔记「${text("title")}」" + if (path.isNotEmpty()) "（位于 $path）" else ""
            }
            "fragments" -> "碎片「${text("content").replace("\n", " ").trim().take(30)}」"
            "notebook_pages" -> "页面「${text("title")}」"
            "todo_items" -> "待办「${text("content")}」"
            "subject_summaries" -> "摘要（笔记 ${text("subjectId")}）"
            else -> ""
        }
    }

    private fun Connection.folderPath(startId: String): String {
        var fid = startId
        val names = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var depth = 0
        while (fid.isNotEmpty() && seen.add(fid) && depth < 32) {
            depth++
            val data = prepareStatement("SELECT data FROM entities WHERE tbl='folders' AND id=?").use { ps ->
                ps.setString(1, fid)
                ps.executeQuery().use { rs ->
                    if (rs.next()) runCatching { JsonParser.parseString(rs.getString(1)).asJsonObject }.getOrNull()
                    else null
                }
            } ?: break
            names += data.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            fid = data.get("parentId")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        }
        return names.asReversed().joinToString(" / ")
    }

    // ── 模型目录 ──

    private fun seedCatalogIfEmpty() = synchronized(lock) {
        writeTx { c ->
            val count = c.prep("SELECT COUNT(*) FROM model_catalog") { rs -> if (rs.next()) rs.getInt(1) else 0 }
            if (count > 0) return@writeTx
            c.prepareStatement(
                "INSERT INTO model_catalog(provider, model_id, name, description, " +
                    "supports_vision, thinking_levels, sort_order) VALUES(?,?,?,?,?,?,?)"
            ).use { ps ->
                DefaultModelCatalog.PROVIDERS.forEach { (provider, models) ->
                    models.forEachIndexed { order, model ->
                        ps.setString(1, provider)
                        ps.setString(2, model.id)
                        ps.setString(3, model.name)
                        ps.setString(4, model.description)
                        ps.setInt(5, if (model.supportsVision) 1 else 0)
                        if (model.thinkingLevels == null) ps.setNull(6, java.sql.Types.NULL)
                        else ps.setString(6, model.thinkingLevels.joinToString(","))
                        ps.setInt(7, order)
                        ps.addBatch()
                    }
                }
                ps.executeBatch()
            }
            c.setMetaInt("catalog_version", 1)
            c.setMetaLong("catalog_updated_at", clock())
        }
    }

    fun catalog(knownVersion: Int?): JsonObject = read { c ->
        val version = c.metaInt("catalog_version")
        if (knownVersion != null && knownVersion == version) {
            return@read JsonObject().apply {
                addProperty("ok", true)
                addProperty("unchanged", true)
                addProperty("catalogVersion", version)
            }
        }
        val providers = JsonObject()
        c.prepareStatement(
            "SELECT provider, model_id, name, description, supports_vision, thinking_levels " +
                "FROM model_catalog ORDER BY provider, sort_order, model_id"
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val provider = rs.getString(1)
                    val item = JsonObject().apply {
                        addProperty("id", rs.getString(2))
                        addProperty("name", rs.getString(3))
                        addProperty("description", rs.getString(4) ?: "")
                        addProperty("supportsVision", rs.getInt(5) != 0)
                        val levels = rs.getString(6)
                        if (levels != null) {
                            add("thinkingLevels", JsonArray().apply {
                                levels.split(",").filter { it.isNotEmpty() }.forEach { add(it) }
                            })
                        }
                    }
                    val array = providers.getAsJsonArray(provider) ?: JsonArray().also { providers.add(provider, it) }
                    array.add(item)
                }
            }
        }
        JsonObject().apply {
            addProperty("ok", true)
            addProperty("catalogVersion", version)
            addProperty("updatedAt", c.metaLong("catalog_updated_at"))
            add("providers", providers)
        }
    }

    // ── 同步 ──

    fun sync(
        deviceId: String,
        lastRev: Long,
        changes: JsonObject?,
        tombstones: JsonArray?,
        clientSchema: Int,
        agent: JsonObject? = null,
    ): JsonObject = writeTx { c ->
        if (agent != null && clientSchema < 7) throw ApiError(400, "invalid_agent", "v7 required")
        val baseRev = c.prep("SELECT value FROM meta WHERE key='rev'") { rs ->
            if (rs.next()) rs.getInt(1) else 0
        }

        val committing = agent?.get("op")?.asString == "commit"
        if (committing) AgentLease.apply(c, agent, baseRev, clock())
        // 1. 合并客户端推送的实体（LWW）
        changes?.entrySet()?.forEach { (tbl, value) ->
            val conf = SyncContract.TABLES[tbl] ?: return@forEach
            if (!value.isJsonArray) return@forEach
            for (element in value.asJsonArray) {
                if (!element.isJsonObject) continue
                val row = element.asJsonObject
                val ridRaw = row.get(conf.idField)
                val updatedRaw = row.get(conf.updatedField)
                if (ridRaw == null || !ridRaw.isJsonPrimitive) continue
                if (updatedRaw == null || !updatedRaw.isJsonPrimitive || !updatedRaw.asJsonPrimitive.isNumber) continue
                val rid = runCatching { ridRaw.asString }.getOrNull() ?: continue
                if (rid.isEmpty()) continue
                val updatedAt = runCatching { updatedRaw.asLong }.getOrNull() ?: continue

                // 墓碑优先：已存在较新的删除记录则忽略该实体
                val tombDeletedAt = c.prepareStatement(
                    "SELECT deleted_at FROM tombstones WHERE tbl=? AND id=?"
                ).use { ps ->
                    ps.setString(1, tbl); ps.setString(2, rid)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                }
                if (tombDeletedAt != null && tombDeletedAt >= updatedAt) continue

                val existing = c.prepareStatement(
                    "SELECT updated_at, data FROM entities WHERE tbl=? AND id=?"
                ).use { ps ->
                    ps.setString(1, tbl); ps.setString(2, rid)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) rs.getLong(1) to rs.getString(2) else null
                    }
                }
                if (existing != null && existing.first > updatedAt) continue

                val outRow = row.deepCopy()
                if (clientSchema < 2 && tbl == "folders" && existing != null) {
                    // v1 客户端不认识 parentId：沿用云端已存的归属
                    val prev = runCatching { JsonParser.parseString(existing.second).asJsonObject }.getOrNull()
                    val prevParent = prev?.get("parentId")
                    if (prevParent != null && prevParent.isJsonPrimitive && prevParent.asString.isNotEmpty()) {
                        outRow.add("parentId", prevParent)
                    }
                }

                // 同一版本重放不产生新的 Dream 素材。
                if (existing?.first == updatedAt && JsonParser.parseString(existing.second) == outRow) continue
                val rev = c.nextRev()
                c.prepareStatement(
                    "INSERT INTO entities(tbl, id, updated_at, device, rev, data) VALUES(?,?,?,?,?,?) " +
                        "ON CONFLICT(tbl, id) DO UPDATE SET updated_at=excluded.updated_at, " +
                        "device=excluded.device, rev=excluded.rev, data=excluded.data"
                ).use { ps ->
                    ps.setString(1, tbl)
                    ps.setString(2, rid)
                    ps.setLong(3, updatedAt)
                    ps.setString(4, deviceId)
                    ps.setInt(5, rev)
                    ps.setString(6, gson.toJson(outRow))
                    ps.executeUpdate()
                }
                c.logChange(rev, tbl, rid, if (existing == null) "add" else "update", deviceId,
                    c.entityLabel(tbl, outRow))
            }
        }

        // 2. 合并客户端推送的墓碑
        tombstones?.forEach { element ->
            if (!element.isJsonObject) return@forEach
            val ts = element.asJsonObject
            val tbl = ts.get("tbl")?.takeIf { it.isJsonPrimitive }?.asString
            val rid = ts.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            val deletedRaw = ts.get("deletedAt")
            if (tbl == null || !SyncContract.TABLES.containsKey(tbl)) return@forEach
            if (rid.isNullOrEmpty() || deletedRaw == null || !deletedRaw.isJsonPrimitive) return@forEach
            if (!deletedRaw.asJsonPrimitive.isNumber) return@forEach
            val deletedAt = deletedRaw.asLong

            // 实体更新于删除之后 -> 实体胜出，忽略墓碑
            val existingEntity = c.prepareStatement(
                "SELECT updated_at, data FROM entities WHERE tbl=? AND id=?"
            ).use { ps ->
                ps.setString(1, tbl); ps.setString(2, rid)
                ps.executeQuery().use { rs ->
                    if (rs.next()) rs.getLong(1) to rs.getString(2) else null
                }
            }
            if (existingEntity != null && existingEntity.first > deletedAt) return@forEach
            val label = existingEntity
                ?.let { runCatching { JsonParser.parseString(it.second).asJsonObject }.getOrNull() }
                ?.let { c.entityLabel(tbl, it) }.orEmpty()

            val rev = c.nextRev()
            c.prepareStatement(
                "INSERT INTO tombstones(tbl, id, deleted_at, device, rev) VALUES(?,?,?,?,?) " +
                    "ON CONFLICT(tbl, id) DO UPDATE SET " +
                    "deleted_at=MAX(tombstones.deleted_at, excluded.deleted_at), " +
                    "device=excluded.device, rev=excluded.rev"
            ).use { ps ->
                ps.setString(1, tbl)
                ps.setString(2, rid)
                ps.setLong(3, deletedAt)
                ps.setString(4, deviceId)
                ps.setInt(5, rev)
                ps.executeUpdate()
            }
            c.prepareStatement("DELETE FROM entities WHERE tbl=? AND id=?").use { ps ->
                ps.setString(1, tbl); ps.setString(2, rid); ps.executeUpdate()
            }
            when (tbl) {
                "agent_workflows" -> deleteWorkflowAssetsLocked(rid)
                "workflow_assets" -> deleteAssetFilesLocked(rid)
            }
            c.logChange(rev, tbl, rid, "delete", deviceId, label)
        }

        // 3. 取出 lastRev 之后、本轮推送之前的变更
        val outChanges = JsonObject()
        c.prepareStatement(
            "SELECT tbl, data FROM entities WHERE rev > ? AND rev <= ? ORDER BY rev"
        ).use { ps ->
            ps.setLong(1, lastRev)
            ps.setInt(2, baseRev)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val tbl = rs.getString(1)
                    val obj = runCatching { JsonParser.parseString(rs.getString(2)).asJsonObject }.getOrNull() ?: continue
                    if (clientSchema < 2 && tbl == "folders") obj.remove("parentId")
                    val array = outChanges.getAsJsonArray(tbl) ?: JsonArray().also { outChanges.add(tbl, it) }
                    array.add(obj)
                }
            }
        }
        val outTombstones = JsonArray()
        c.prepareStatement(
            "SELECT tbl, id, deleted_at FROM tombstones WHERE rev > ? AND rev <= ? ORDER BY rev"
        ).use { ps ->
            ps.setLong(1, lastRev)
            ps.setInt(2, baseRev)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    outTombstones.add(JsonObject().apply {
                        addProperty("tbl", rs.getString(1))
                        addProperty("id", rs.getString(2))
                        addProperty("deletedAt", rs.getLong(3))
                    })
                }
            }
        }
        val currentRev = c.prep("SELECT value FROM meta WHERE key='rev'") { rs -> if (rs.next()) rs.getInt(1) else 0 }
        JsonObject().apply {
            if (agent != null) add("agent", if (committing) JsonObject().apply {
                addProperty("committed", true)
            } else AgentLease.apply(c, agent, currentRev, clock()))
            addProperty("rev", currentRev)
            add("changes", outChanges)
            add("tombstones", outTombstones)
        }
    }

    /** 清空指定同步表（空表 = 全部），推进一次 rev；语义与 Python reset 一致。 */
    fun reset(tables: List<String>, device: String): JsonObject = writeTx { c ->
        val allowed = if (tables.isEmpty()) {
            SyncContract.TABLES.keys.toList()
        } else {
            tables.filter { SyncContract.TABLES.containsKey(it) }.also {
                if (it.isEmpty()) throw IllegalStateException("no known tables to reset")
            }
        }
        val rev = c.nextRev()
        if ("agent_memories" in allowed) c.createStatement().use {
            it.executeUpdate("UPDATE agent_control SET data=json_object('epoch',json_extract(data,'$.epoch')+1,'owner','','until',0,'seq',0,'preferred','','preferUntil',0)")
        }
        allowed.forEach { tbl ->
            c.prepareStatement("SELECT id, data FROM entities WHERE tbl=?").use { ps ->
                ps.setString(1, tbl)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val data = runCatching { JsonParser.parseString(rs.getString(2)).asJsonObject }.getOrNull()
                        c.logChange(rev, tbl, rs.getString(1), "delete", device,
                            c.entityLabel(tbl, data))
                    }
                }
            }
            c.prepareStatement("DELETE FROM entities WHERE tbl=?").use { ps ->
                ps.setString(1, tbl); ps.executeUpdate()
            }
            c.prepareStatement("DELETE FROM tombstones WHERE tbl=?").use { ps ->
                ps.setString(1, tbl); ps.executeUpdate()
            }
        }
        cleanupOrphansLocked()
        JsonObject().apply {
            addProperty("rev", rev)
            add("tables", JsonArray().apply { allowed.forEach { add(it) } })
        }
    }

    // ── 管理台 ──

    fun adminOverview(): JsonObject = read { c ->
        val entities = linkedMapOf<String, Int>()
        c.createStatement().use { st ->
            st.executeQuery("SELECT tbl, COUNT(*) FROM entities GROUP BY tbl").use { rs ->
                while (rs.next()) entities[rs.getString(1)] = rs.getInt(2)
            }
        }
        val tombs = linkedMapOf<String, Int>()
        c.createStatement().use { st ->
            st.executeQuery("SELECT tbl, COUNT(*) FROM tombstones GROUP BY tbl").use { rs ->
                while (rs.next()) tombs[rs.getString(1)] = rs.getInt(2)
            }
        }
        val tables = JsonArray()
        SyncContract.TABLES.keys.forEach { tbl ->
            tables.add(JsonObject().apply {
                addProperty("tbl", tbl)
                addProperty("entities", entities[tbl] ?: 0)
                addProperty("tombstones", tombs[tbl] ?: 0)
            })
        }
        JsonObject().apply {
            addProperty("ok", true)
            addProperty("rev", c.metaInt("rev"))
            addProperty("schemaVersion", SyncContract.SCHEMA_VERSION)
            addProperty("catalogVersion", c.metaInt("catalog_version"))
            addProperty("entities", entities.values.sum())
            addProperty("tombstones", tombs.values.sum())
            addProperty("dbBytes", if (dbFile.isFile) dbFile.length() else 0L)
            add("tables", tables)
        }
    }

    fun adminEntities(tbl: String?, q: String, limit: Int, offset: Int): JsonObject = read { c ->
        val safeLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()
        if (!tbl.isNullOrEmpty()) {
            if (!SyncContract.TABLES.containsKey(tbl)) throw IllegalArgumentException("unknown table")
            where += "tbl=?"; args += tbl
        }
        if (q.isNotEmpty()) {
            where += "(id LIKE ? OR data LIKE ?)"; args += "%$q%"; args += "%$q%"
        }
        val clause = if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")
        val total = c.prepareStatement("SELECT COUNT(*) FROM entities $clause").use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
        val collected = mutableListOf<Array<Any?>>()
        c.prepareStatement(
            "SELECT tbl, id, updated_at, device, rev, data FROM entities $clause ORDER BY rev DESC LIMIT ? OFFSET ?"
        ).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.setInt(args.size + 1, safeLimit)
            ps.setInt(args.size + 2, safeOffset)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    collected += arrayOf(
                        rs.getString(1), rs.getString(2), rs.getLong(3),
                        rs.getString(4), rs.getInt(5), rs.getString(6),
                    )
                }
            }
        }
        val rows = JsonArray()
        collected.forEach { row ->
            val tblName = row[0] as String
            val data = runCatching { JsonParser.parseString(row[5] as String).asJsonObject }.getOrNull()
            rows.add(JsonObject().apply {
                addProperty("tbl", tblName)
                addProperty("id", row[1] as String)
                addProperty("updatedAt", row[2] as Long)
                addProperty("device", row[3] as String)
                addProperty("rev", row[4] as Int)
                addProperty("label", c.entityLabel(tblName, data))
                add("data", data ?: JsonObject())
            })
        }
        JsonObject().apply {
            addProperty("ok", true)
            addProperty("total", total)
            addProperty("limit", safeLimit)
            addProperty("offset", safeOffset)
            add("rows", rows)
        }
    }

    fun adminTombstones(tbl: String?, q: String, limit: Int, offset: Int): JsonObject = read { c ->
        val safeLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()
        if (!tbl.isNullOrEmpty()) {
            if (!SyncContract.TABLES.containsKey(tbl)) throw IllegalArgumentException("unknown table")
            where += "tbl=?"; args += tbl
        }
        if (q.isNotEmpty()) {
            where += "id LIKE ?"; args += "%$q%"
        }
        val clause = if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")
        val total = c.prepareStatement("SELECT COUNT(*) FROM tombstones $clause").use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
        val rows = JsonArray()
        c.prepareStatement(
            "SELECT tbl, id, deleted_at, device, rev FROM tombstones $clause ORDER BY rev DESC LIMIT ? OFFSET ?"
        ).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.setInt(args.size + 1, safeLimit)
            ps.setInt(args.size + 2, safeOffset)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    rows.add(JsonObject().apply {
                        addProperty("tbl", rs.getString(1))
                        addProperty("id", rs.getString(2))
                        addProperty("deletedAt", rs.getLong(3))
                        addProperty("device", rs.getString(4))
                        addProperty("rev", rs.getInt(5))
                    })
                }
            }
        }
        JsonObject().apply {
            addProperty("ok", true)
            addProperty("total", total)
            addProperty("limit", safeLimit)
            addProperty("offset", safeOffset)
            add("rows", rows)
        }
    }

    fun adminChanges(tbl: String?, action: String, q: String, limit: Int, offset: Int): JsonObject = read { c ->
        val safeLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()
        if (!tbl.isNullOrEmpty()) {
            if (!SyncContract.TABLES.containsKey(tbl)) throw IllegalArgumentException("unknown table")
            where += "tbl=?"; args += tbl
        }
        if (action.isNotEmpty()) { where += "action=?"; args += action }
        if (q.isNotEmpty()) { where += "(label LIKE ? OR id LIKE ?)"; args += "%$q%"; args += "%$q%" }
        val clause = if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")
        val total = c.prepareStatement("SELECT COUNT(*) FROM change_log $clause").use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
        val rows = JsonArray()
        c.prepareStatement(
            "SELECT seq, rev, tbl, id, action, device, at, label FROM change_log $clause " +
                "ORDER BY seq DESC LIMIT ? OFFSET ?"
        ).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.setInt(args.size + 1, safeLimit)
            ps.setInt(args.size + 2, safeOffset)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    rows.add(JsonObject().apply {
                        addProperty("seq", rs.getLong(1))
                        addProperty("rev", rs.getInt(2))
                        addProperty("tbl", rs.getString(3))
                        addProperty("id", rs.getString(4))
                        addProperty("action", rs.getString(5))
                        addProperty("device", rs.getString(6))
                        addProperty("at", rs.getLong(7))
                        addProperty("label", rs.getString(8))
                    })
                }
            }
        }
        JsonObject().apply {
            addProperty("ok", true)
            addProperty("total", total)
            addProperty("limit", safeLimit)
            addProperty("offset", safeOffset)
            add("rows", rows)
        }
    }

    fun adminDeleteEntity(tbl: String, rid: String): JsonObject = writeTx { c ->
        if (!SyncContract.TABLES.containsKey(tbl)) throw IllegalArgumentException("unknown table")
        if (rid.isEmpty()) throw IllegalArgumentException("id required")
        val rev = c.nextRev()
        val deletedAt = clock()
        val existingData = c.prepareStatement("SELECT data FROM entities WHERE tbl=? AND id=?").use { ps ->
            ps.setString(1, tbl); ps.setString(2, rid)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
        c.prepareStatement(
            "INSERT INTO tombstones(tbl, id, deleted_at, device, rev) VALUES(?,?,?,?,?) " +
                "ON CONFLICT(tbl, id) DO UPDATE SET deleted_at=excluded.deleted_at, " +
                "device=excluded.device, rev=excluded.rev"
        ).use { ps ->
            ps.setString(1, tbl); ps.setString(2, rid); ps.setLong(3, deletedAt)
            ps.setString(4, "admin"); ps.setInt(5, rev); ps.executeUpdate()
        }
        c.prepareStatement("DELETE FROM entities WHERE tbl=? AND id=?").use { ps ->
            ps.setString(1, tbl); ps.setString(2, rid); ps.executeUpdate()
        }
        c.logChange(rev, tbl, rid, "delete", "admin",
            runCatching { existingData?.let { JsonParser.parseString(it).asJsonObject } }.getOrNull()
                ?.let { c.entityLabel(tbl, it) }.orEmpty())
        when (tbl) {
            "agent_workflows" -> deleteWorkflowAssetsLocked(rid)
            "workflow_assets" -> deleteAssetFilesLocked(rid)
        }
        JsonObject().apply {
            addProperty("ok", true)
            addProperty("rev", rev)
            addProperty("tbl", tbl)
            addProperty("id", rid)
        }
    }

    fun adminClearTable(tbl: String): JsonObject = writeTx { c ->
        if (!SyncContract.TABLES.containsKey(tbl)) throw IllegalArgumentException("unknown table")
        val rev = c.nextRev()
        val rows = mutableListOf<Pair<String, String?>>()
        c.prepareStatement("SELECT id, data FROM entities WHERE tbl=?").use { ps ->
            ps.setString(1, tbl)
            ps.executeQuery().use { rs ->
                while (rs.next()) rows += rs.getString(1) to rs.getString(2)
            }
        }
        rows.forEach { (rid, data) ->
            val parsed = runCatching { data?.let { JsonParser.parseString(it).asJsonObject } }.getOrNull()
            c.logChange(rev, tbl, rid, "delete", "admin", c.entityLabel(tbl, parsed) + " · 清空表")
        }
        val deletedEntities = c.prepareStatement("DELETE FROM entities WHERE tbl=?").use { ps ->
            ps.setString(1, tbl); ps.executeUpdate()
        }
        val deletedTombstones = c.prepareStatement("DELETE FROM tombstones WHERE tbl=?").use { ps ->
            ps.setString(1, tbl); ps.executeUpdate()
        }
        if (tbl == "agent_workflows" || tbl == "workflow_assets") cleanupOrphansLocked()
        JsonObject().apply {
            addProperty("ok", true)
            addProperty("rev", rev)
            addProperty("tbl", tbl)
            addProperty("deletedEntities", deletedEntities)
            addProperty("deletedTombstones", deletedTombstones)
        }
    }

    // ── 资产分片 ──
    // 目录：<assetDir>/files/<workflowId>/<fileName>、<assetDir>/staging/<sha256>/{meta.json,<n>.chunk}

    private val filesRoot: File get() = File(assetDir, "files")
    private val stagingRoot: File get() = File(assetDir, "staging")

    private fun assetPath(assetId: String?): File? {
        val (workflowId, name) = SyncContract.splitAssetId(assetId) ?: return null
        return File(File(filesRoot, workflowId), name)
    }

    fun readiness(assetId: String?): File? {
        val path = assetPath(assetId) ?: return null
        return if (path.isFile) path else null
    }

    fun assetInit(assetId: String, sha256: String, size: Long?): JsonObject {
        if (SyncContract.splitAssetId(assetId) == null) {
            throw ApiError(400, "invalid_asset_id", "assetId 必须形如 <workflowId>/<fileName>")
        }
        if (!SyncContract.SHA256_RE.matches(sha256)) {
            throw ApiError(400, "invalid_sha256", "sha256 必须是 64 位小写十六进制")
        }
        if (size == null || size < 0 || size > SyncContract.ASSET_MAX_SIZE) {
            throw ApiError(400, "invalid_size", "size 超出允许范围")
        }
        val uploadId = sha256
        val stage = File(stagingRoot, uploadId)
        val chunkCount = ((size + SyncContract.ASSET_CHUNK_SIZE - 1) / SyncContract.ASSET_CHUNK_SIZE).toInt()
        synchronized(lock) {
            stage.mkdirs()
            val meta = JsonObject().apply {
                addProperty("assetId", assetId)
                addProperty("sha256", sha256)
                addProperty("size", size)
                addProperty("chunkSize", SyncContract.ASSET_CHUNK_SIZE)
                addProperty("chunks", chunkCount)
                addProperty("createdAt", clock())
            }
            File(stage, "meta.json").writeText(gson.toJson(meta), Charsets.UTF_8)
            val missing = JsonArray()
            for (index in 0 until chunkCount) {
                val expected = minOf(
                    SyncContract.ASSET_CHUNK_SIZE.toLong(),
                    size - index.toLong() * SyncContract.ASSET_CHUNK_SIZE
                )
                val part = File(stage, "$index.chunk")
                if (!(part.isFile && part.length() == expected)) missing.add(index)
            }
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("uploadId", uploadId)
                addProperty("chunkSize", SyncContract.ASSET_CHUNK_SIZE)
                addProperty("size", size)
                add("missing", missing)
            }
        }
    }

    private data class UploadMeta(val stage: File, val json: JsonObject)

    private fun readUploadMeta(uploadId: String): UploadMeta {
        if (!SyncContract.SHA256_RE.matches(uploadId)) {
            throw ApiError(400, "invalid_upload", "uploadId 非法")
        }
        val stage = File(stagingRoot, uploadId)
        val metaFile = File(stage, "meta.json")
        if (!metaFile.isFile) throw ApiError(404, "upload_not_found", "上传会话不存在或已过期")
        val json = runCatching { JsonParser.parseString(metaFile.readText(Charsets.UTF_8)).asJsonObject }
            .getOrElse { throw ApiError(404, "upload_not_found", "上传会话元数据损坏") }
        return UploadMeta(stage, json)
    }

    fun assetPutChunk(uploadId: String, index: Int, body: ByteArray, chunkSha: String?): JsonObject =
        synchronized(lock) {
            val (stage, meta) = readUploadMeta(uploadId)
            val size = meta.get("size").asLong
            val count = meta.get("chunks").asInt
            if (index < 0 || index >= count) throw ApiError(400, "invalid_index", "分片索引超出范围")
            val expected = minOf(
                SyncContract.ASSET_CHUNK_SIZE.toLong(),
                size - index.toLong() * SyncContract.ASSET_CHUNK_SIZE
            )
            if (body.size.toLong() != expected) {
                throw ApiError(
                    400, "chunk_size_mismatch", "分片长度不符",
                    mapOf("expected" to expected, "actual" to body.size)
                )
            }
            if (!chunkSha.isNullOrEmpty()) {
                val actual = sha256Hex(body)
                if (chunkSha != actual) {
                    throw ApiError(
                        422, "chunk_hash_mismatch", "分片哈希不符",
                        mapOf("expected" to chunkSha, "actual" to actual)
                    )
                }
            }
            val tmp = File(stage, ".$index.part")
            tmp.writeBytes(body)
            moveAtomic(tmp, File(stage, "$index.chunk"))
            JsonObject().apply {
                addProperty("ok", true)
                addProperty("index", index)
                addProperty("received", index + 1)
            }
        }

    fun assetComplete(uploadId: String): JsonObject = synchronized(lock) {
        val (stage, meta) = readUploadMeta(uploadId)
        val size = meta.get("size").asLong
        val count = meta.get("chunks").asInt
        val missing = (0 until count).filter { !File(stage, "$it.chunk").isFile }
        if (missing.isNotEmpty()) {
            throw ApiError(400, "incomplete", "分片未收齐", mapOf("missing" to missing))
        }
        val assembled = File(stage, "assembled.part")
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        try {
            FileOutputStream(assembled).use { out ->
                for (index in 0 until count) {
                    File(stage, "$index.chunk").inputStream().use { input ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            digest.update(buffer, 0, read)
                            out.write(buffer, 0, read)
                            written += read
                        }
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            val expectedSha = meta.get("sha256").asString
            if (actual != expectedSha || written != size) {
                stage.deleteRecursively()
                throw ApiError(
                    422, "hash_mismatch", "整张资产 sha256 校验失败",
                    mapOf("expected" to expectedSha, "actual" to actual, "size" to written)
                )
            }
            val target = assetPath(meta.get("assetId").asString)
                ?: throw ApiError(400, "invalid_asset_id", "assetId 非法")
            target.parentFile?.mkdirs()
            moveAtomic(assembled, target)
        } finally {
            if (assembled.isFile) runCatching { assembled.delete() }
        }
        stage.deleteRecursively()
        JsonObject().apply {
            addProperty("ok", true)
            addProperty("assetId", meta.get("assetId").asString)
            addProperty("sha256", meta.get("sha256").asString)
            addProperty("size", size)
        }
    }

    private fun moveAtomic(source: File, target: File) {
        try {
            Files.move(
                source.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun deleteAssetFilesLocked(assetId: String) {
        val path = assetPath(assetId) ?: return
        if (path.isFile) runCatching { path.delete() }
        path.parentFile?.let { dir ->
            if (dir.listFiles().isNullOrEmpty()) runCatching { dir.delete() }
        }
        purgeStagingFor(assetId)
    }

    private fun deleteWorkflowAssetsLocked(workflowId: String) {
        if (!SyncContract.SAFE_ASSET_PART.matches(workflowId) || workflowId == "." || workflowId == "..") return
        File(filesRoot, workflowId).deleteRecursively()
        purgeStagingFor("$workflowId/")
    }

    private fun purgeStagingFor(assetIdOrPrefix: String) {
        val dirs = stagingRoot.listFiles() ?: return
        for (dir in dirs) {
            val assetId = runCatching {
                JsonParser.parseString(File(dir, "meta.json").readText(Charsets.UTF_8)).asJsonObject
                    .get("assetId")?.asString.orEmpty()
            }.getOrNull() ?: continue
            if (assetId == assetIdOrPrefix.trimEnd('/') || assetId.startsWith(assetIdOrPrefix)) {
                dir.deleteRecursively()
            }
        }
    }

    fun cleanupOrphans() = synchronized(lock) {
        runCatching { cleanupOrphansLocked() }
        Unit
    }

    private fun cleanupOrphansLocked() {
        val workflowIds = mutableSetOf<String>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT id FROM entities WHERE tbl='agent_workflows'").use { rs ->
                while (rs.next()) workflowIds += rs.getString(1)
            }
        }
        val keep = mutableSetOf<String>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT id FROM entities WHERE tbl='workflow_assets'").use { rs ->
                while (rs.next()) {
                    val id = rs.getString(1) ?: continue
                    if (id.substringBefore('/', "").isNotEmpty() && id.substringBefore('/') in workflowIds) keep += id
                }
            }
        }
        filesRoot.listFiles()?.forEach { wfDir ->
            if (!wfDir.isDirectory) return@forEach
            wfDir.listFiles()?.forEach { file ->
                if ("${wfDir.name}/${file.name}" !in keep) runCatching { file.delete() }
            }
            runCatching { wfDir.delete() }
        }
        val cutoff = clock() - SyncContract.ASSET_STAGING_TTL_MS
        stagingRoot.listFiles()?.forEach { stage ->
            val created = runCatching {
                JsonParser.parseString(File(stage, "meta.json").readText(Charsets.UTF_8))
                    .asJsonObject.get("createdAt")?.asLong ?: 0L
            }.getOrDefault(0L)
            if (created < cutoff) stage.deleteRecursively()
        }
    }

    fun now(): Long = clock()

    companion object {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private val SCHEMA_STATEMENTS = listOf(
            "CREATE TABLE IF NOT EXISTS agent_control (id INTEGER PRIMARY KEY, data TEXT NOT NULL)",
            """
            CREATE TABLE IF NOT EXISTS entities (
                tbl        TEXT NOT NULL,
                id         TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                device     TEXT NOT NULL DEFAULT '',
                rev        INTEGER NOT NULL,
                data       TEXT NOT NULL,
                PRIMARY KEY (tbl, id)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS tombstones (
                tbl        TEXT NOT NULL,
                id         TEXT NOT NULL,
                deleted_at INTEGER NOT NULL,
                device     TEXT NOT NULL DEFAULT '',
                rev        INTEGER NOT NULL,
                PRIMARY KEY (tbl, id)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS meta (
                key   TEXT PRIMARY KEY,
                value INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS change_log (
                seq    INTEGER PRIMARY KEY AUTOINCREMENT,
                rev    INTEGER NOT NULL,
                tbl    TEXT NOT NULL,
                id     TEXT NOT NULL,
                action TEXT NOT NULL,
                device TEXT NOT NULL DEFAULT '',
                at     INTEGER NOT NULL,
                label  TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_entities_rev ON entities(rev)",
            "CREATE INDEX IF NOT EXISTS idx_change_log_rev ON change_log(rev)",
            """
            CREATE TABLE IF NOT EXISTS model_catalog (
                provider        TEXT NOT NULL,
                model_id        TEXT NOT NULL,
                name            TEXT NOT NULL,
                description     TEXT NOT NULL DEFAULT '',
                supports_vision INTEGER NOT NULL DEFAULT 0,
                thinking_levels TEXT,
                sort_order      INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (provider, model_id)
            )
            """.trimIndent(),
        )
    }
}
