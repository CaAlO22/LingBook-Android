package com.lingji.core.sync

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 一轮同步的结果。 */
sealed interface SyncResult {
    /** 未启用或配置不完整，本轮未执行。 */
    data object Disabled : SyncResult

    data class Success(
        val pushed: Int,
        val pulled: Int,
        val deleted: Int,
        /** 服务端协议版本（正常同步时必然 >= 本端版本）。 */
        val serverSchemaVersion: Int = SyncProtocol.SCHEMA_VERSION
    ) : SyncResult

    /**
     * 服务端协议版本低于本端，本轮**未推送任何数据**。
     *
     * 旧服务器不认识新增的同步表 / 字段，继续同步会把新数据静默丢在服务端，
     * 所以宁可停下并提示升级服务器。
     */
    data class ServerOutdated(
        val serverVersion: Int,
        val clientVersion: Int = SyncProtocol.SCHEMA_VERSION
    ) : SyncResult

    data class Error(val message: String) : SyncResult
}

/**
 * 云同步核心：收集本地变更 → 推送 → 拉取远端变更 → 应用。
 *
 * 本类是 Android `data/sync/SyncRepository.kt` 的平台无关移植：
 *  - 11 个 Room DAO 收敛为 [SyncLocalStore]；
 *  - `android.util.Log` → [SyncLogger]；
 *  - 待办闹钟重排 / UI 刷新 → [PostSyncHook]；
 *  - GitHub/Gitee 令牌读写 → [SyncTokenStore]；
 *  - 同步 HTTP → [SyncTransport]。
 *
 * 协议与合并规则见 server/lingji_sync_server.py 头部注释。
 * 可靠性约定：
 *  - 仅在服务器返回成功后推进 watermark / lastRev，失败则下轮全量重发，不丢数据；
 *  - watermark 取「本轮推送 + 应用」的最大时间戳，避免把刚拉取的远端数据再次推回造成回声；
 *  - 任何单条记录应用失败仅跳过该条，不影响整轮结果。
 */
class SyncRepository(
    private val configStore: SyncConfigStore,
    private val api: SyncTransport,
    private val store: SyncLocalStore,
    private val tokenStore: SyncTokenStore = EmptySyncTokenStore,
    private val logger: SyncLogger = NoopSyncLogger,
    private val postSyncHook: PostSyncHook = PostSyncHook {}
) {
    private val gson = Gson()
    private val syncMutex = Mutex()

    suspend fun syncNow(): SyncResult = syncMutex.withLock { syncLocked() }

    /**
     * 用本机数据整体覆盖云端。
     *
     * 先清空云端启用的同步表（保留模型目录等非同步数据），再把本机数据全量重推；
     * 水位线归零保证「本机有的全部上传」，云端独有的记录随之消失。
     */
    suspend fun overwriteCloud(): SyncResult = syncMutex.withLock {
        val config = configStore.loadConfig()
        if (!config.enabled || !config.isValid) return@withLock SyncResult.Disabled

        try {
            val serverInfo = api.serverInfo(config.baseUrl, config.token)
            if (!SyncProtocol.isServerCompatible(serverInfo.schemaVersion)) {
                return@withLock SyncResult.ServerOutdated(serverInfo.schemaVersion)
            }
            val resetRev = api.resetCloud(
                baseUrl = config.baseUrl,
                token = config.token,
                deviceId = configStore.deviceId,
                tables = enabledCloudTables(config)
            )
            // 云端已清空：把水位线压到 -1，下一轮会把所有本机记录（含 updatedAt=0 的旧数据）重新推上去
            if (config.syncNotes) configStore.watermarkNotes = -1
            if (config.syncModels) configStore.watermarkModels = -1
            if (config.syncTokens) configStore.watermarkTokens = -1
            configStore.lastRev = resetRev
            syncLocked()
        } catch (e: SyncApiException) {
            when (e.statusCode) {
                409 -> SyncResult.ServerOutdated(
                    e.serverSchemaVersion ?: SyncProtocol.LEGACY_SCHEMA_VERSION
                )
                404 -> SyncResult.Error("服务器版本过旧，不支持覆盖云端数据，请更新服务端程序")
                else -> SyncResult.Error(e.message ?: e.javaClass.simpleName)
            }
        } catch (e: Exception) {
            logger.w(TAG, "overwrite cloud failed: ${e.message}")
            SyncResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 从云端恢复数据。
     *
     * @param mergeLocal true = 合并本地：保留本机数据，仅用云端较新的记录覆盖；
     *   false = 覆盖本地：先清空本机启用的同步数据，再整体应用云端快照。
     */
    suspend fun restoreFromCloud(mergeLocal: Boolean): SyncResult = syncMutex.withLock {
        val config = configStore.loadConfig()
        if (!config.enabled || !config.isValid) return@withLock SyncResult.Disabled

        try {
            val serverInfo = api.serverInfo(config.baseUrl, config.token)
            if (!SyncProtocol.isServerCompatible(serverInfo.schemaVersion)) {
                return@withLock SyncResult.ServerOutdated(serverInfo.schemaVersion)
            }

            // ── 1. 先拉全量快照（lastRev=0 即云端全部数据），此阶段不动本地 ──
            val snapshot = api.sync(config.baseUrl, config.token, buildPullPayload())
            val changes = snapshot.getAsJsonObject("changes") ?: JsonObject()
            val snapshotTombstones = snapshot.getAsJsonArray("tombstones") ?: JsonArray()
            val snapshotRev = snapshot.get("rev")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L

            // ── 2. 覆盖模式：清空本机对应类别（含待推送墓碑），云端快照成为唯一真相 ──
            if (!mergeLocal) wipeLocalData(config, changes)

            // ── 3. 应用快照：合并模式只让「更新」的远端记录覆盖本地 ──
            var pulled = 0
            var deleted = 0
            if (config.syncNotes) {
                pulled += applyTable(changes, TBL_FOLDERS, mergeLocal)
                pulled += applyTable(changes, TBL_SUBJECTS, mergeLocal)
                pulled += applyTable(changes, TBL_CONVERSATIONS, mergeLocal)
                pulled += applyTable(changes, TBL_MESSAGES, mergeLocal)
                pulled += applyTable(changes, TBL_DIARY, mergeLocal)
                pulled += applyTable(changes, TBL_FRAGMENTS, mergeLocal)
                pulled += applyTable(changes, TBL_PAGES, mergeLocal)
                pulled += applyTable(changes, TBL_SUMMARIES, mergeLocal)
                pulled += applyTable(changes, TBL_TODOS, mergeLocal)
            }
            if (config.syncModels) {
                pulled += applyTable(changes, TBL_MODEL_CONFIGS, mergeLocal)
            }
            if (config.syncTokens) {
                pulled += applyAppSettings(changes, force = !mergeLocal)
            }

            for (element in snapshotTombstones) {
                val ts = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val tbl = ts.get("tbl")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                val id = ts.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                val deletedAt = ts.get("deletedAt")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
                val categoryOn = if (tbl == TBL_MODEL_CONFIGS) config.syncModels else config.syncNotes
                if (!categoryOn) continue
                if (applyTombstone(tbl, id, deletedAt, onlyIfNewer = mergeLocal)) deleted++
            }

            // ── 4. 合并模式：本机独有的、或比云端更新的记录补推一次 ──
            var pushed = 0
            var finalRev = snapshotRev
            val localRows = if (mergeLocal) collectLocalRows(config) else emptyList()
            val pendingTombstones = if (mergeLocal) buildLocalTombstones(config) else JsonArray()
            if (mergeLocal) {
                val pending = buildPendingChanges(changes, localRows)
                if (pending.size() > 0 || pendingTombstones.size() > 0) {
                    val pushedResponse = api.sync(
                        config.baseUrl,
                        config.token,
                        buildPushPayload(snapshotRev, pending, pendingTombstones)
                    )
                    val pushedChanges = pushedResponse.getAsJsonObject("changes") ?: JsonObject()
                    if (config.syncNotes) {
                        pulled += applyTable(pushedChanges, TBL_FOLDERS, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_SUBJECTS, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_CONVERSATIONS, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_MESSAGES, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_DIARY, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_FRAGMENTS, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_PAGES, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_SUMMARIES, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_TODOS, onlyIfNewer = true)
                    }
                    if (config.syncModels) {
                        pulled += applyTable(pushedChanges, TBL_MODEL_CONFIGS, onlyIfNewer = true)
                    }
                    finalRev = pushedResponse.get("rev")?.takeIf { it.isJsonPrimitive }?.asLong
                        ?: snapshotRev
                }
                pendingTombstones.forEach { pushed++ }
                pushed += pending.entrySet().sumOf { it.value.asJsonArray.size() }
            }

            // ── 5. 游标与水位线：恢复到什么程度就记到什么程度 ──
            configStore.lastRev = finalRev
            if (config.syncNotes) {
                configStore.watermarkNotes = maxOf(
                    configStore.watermarkNotes,
                    snapshotMaxTimestamp(changes, snapshotTombstones, NOTES_TABLES),
                    localRows.filter { it.table in NOTES_TABLES }.maxOfOrNull { it.updatedAt } ?: 0L,
                    pendingTombstones.maxTimestamp(NOTES_TABLES)
                )
            }
            if (config.syncModels) {
                configStore.watermarkModels = maxOf(
                    configStore.watermarkModels,
                    snapshotMaxTimestamp(changes, snapshotTombstones, MODEL_TABLES),
                    localRows.filter { it.table == TBL_MODEL_CONFIGS }.maxOfOrNull { it.updatedAt } ?: 0L,
                    pendingTombstones.maxTimestamp(MODEL_TABLES)
                )
            }
            if (config.syncTokens) {
                configStore.watermarkTokens = maxOf(
                    configStore.watermarkTokens,
                    snapshotMaxTimestamp(changes, snapshotTombstones, TOKEN_TABLES)
                )
            }
            configStore.lastSyncAt = System.currentTimeMillis()
            if (config.syncNotes) postSyncHook.afterApply()

            SyncResult.Success(
                pushed = pushed,
                pulled = pulled,
                deleted = deleted,
                serverSchemaVersion = serverInfo.schemaVersion
            )
        } catch (e: SyncApiException) {
            if (e.statusCode == 409) {
                return@withLock SyncResult.ServerOutdated(
                    e.serverSchemaVersion ?: SyncProtocol.LEGACY_SCHEMA_VERSION
                )
            }
            logger.w(TAG, "restore from cloud failed: ${e.message}")
            SyncResult.Error(e.message ?: e.javaClass.simpleName)
        } catch (e: Exception) {
            logger.w(TAG, "restore from cloud failed: ${e.message}")
            SyncResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun syncLocked(): SyncResult {
        val config = configStore.loadConfig()
        if (!config.enabled || !config.isValid) return SyncResult.Disabled

        try {
            // ── 0. 协议版本前置检查（主闸门）──
            val serverInfo = api.serverInfo(config.baseUrl, config.token)
            if (!SyncProtocol.isServerCompatible(serverInfo.schemaVersion)) {
                logger.w(
                    TAG,
                    "sync refused: server schema v${serverInfo.schemaVersion} < client v${SyncProtocol.SCHEMA_VERSION}"
                )
                return SyncResult.ServerOutdated(serverInfo.schemaVersion)
            }

            val wmNotes = configStore.watermarkNotes
            val wmModels = configStore.watermarkModels
            val wmTokens = configStore.watermarkTokens
            val notesOn = config.syncNotes

            // ── 1. 收集本地变更（按开关过滤，各类用自己的水位线）──
            val noteRows: Map<String, List<SyncRow>> = if (notesOn) {
                NOTES_TABLES.associateWith { store.rowsUpdatedSince(it, wmNotes) }
            } else {
                emptyMap()
            }
            val modelConfigs =
                if (config.syncModels) store.rowsUpdatedSince(TBL_MODEL_CONFIGS, wmModels) else emptyList()

            // 墓碑按类别过滤：模型配置只随「模型配置」开关走，其余都算笔记类。
            // 取两类水位中更早的一个作为查询下界，避免刚开启的那一类漏推墓碑。
            val tombstones = store.tombstonesSince(minOf(wmNotes, wmModels)).filter { ts ->
                if (ts.table == TBL_MODEL_CONFIGS) config.syncModels else notesOn
            }
            val noteTombstones = tombstones.filter { it.table != TBL_MODEL_CONFIGS }
            val modelTombstones = tombstones.filter { it.table == TBL_MODEL_CONFIGS }

            // 更新源令牌：单行记录（id=singleton），按 updatedAt 做 LWW
            val tokens = tokenStore.snapshot()
            val pushTokens = config.syncTokens && tokens.updatedAt > wmTokens

            val payload = JsonObject().apply {
                addProperty("deviceId", configStore.deviceId)
                // 服务端据此兜底：客户端版本高于自己时返回 409
                addProperty("schemaVersion", SyncProtocol.SCHEMA_VERSION)
                addProperty("lastRev", configStore.lastRev)
                add("changes", JsonObject().apply {
                    noteRows.forEach { (table, rows) -> addRowArray(table, rows) }
                    addRowArray(TBL_MODEL_CONFIGS, modelConfigs)
                    if (pushTokens) {
                        add(TBL_APP_SETTINGS, JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("id", APP_SETTINGS_ID)
                                addProperty("githubToken", tokens.githubToken)
                                addProperty("giteeToken", tokens.giteeToken)
                                addProperty("updatedAt", tokens.updatedAt)
                            })
                        })
                    }
                })
                add("tombstones", JsonArray().apply {
                    tombstones.forEach { ts ->
                        add(JsonObject().apply {
                            addProperty("tbl", ts.table)
                            addProperty("id", ts.id)
                            addProperty("deletedAt", ts.deletedAt)
                        })
                    }
                })
            }

            // ── 2. 推送并拉取 ──
            val response = api.sync(config.baseUrl, config.token, payload)

            // ── 3. 应用远端变更（按外键安全顺序，且只处理已开启的类别）──
            var pulled = 0
            var deleted = 0
            var maxNotes = wmNotes
            var maxModels = wmModels
            var maxTokens = wmTokens

            // 本地本轮推送的记录时间戳计入各自水位线
            if (notesOn) {
                maxNotes = maxOf(
                    maxNotes,
                    noteRows.values.flatten().maxOfOrNull { it.updatedAt } ?: 0L,
                    noteTombstones.maxOfOrNull { it.deletedAt } ?: 0L
                )
            }
            if (config.syncModels) {
                maxModels = maxOf(
                    maxModels,
                    modelConfigs.maxOfOrNull { it.updatedAt } ?: 0L,
                    modelTombstones.maxOfOrNull { it.deletedAt } ?: 0L
                )
            }
            if (pushTokens) {
                maxTokens = maxOf(maxTokens, tokens.updatedAt)
            }

            val changes = response.getAsJsonObject("changes") ?: JsonObject()
            // 远端记录的时间戳也必须计入水位线，否则下一轮会把这些刚拉下来的数据再推回去（回声）
            if (notesOn) {
                maxNotes = maxOf(maxNotes, maxUpdatedAtFor(changes, NOTES_TABLES))
                pulled += applyTable(changes, TBL_FOLDERS)
                pulled += applyTable(changes, TBL_SUBJECTS)
                pulled += applyTable(changes, TBL_CONVERSATIONS)
                pulled += applyTable(changes, TBL_MESSAGES)
                pulled += applyTable(changes, TBL_DIARY)
                pulled += applyTable(changes, TBL_FRAGMENTS)
                pulled += applyTable(changes, TBL_PAGES)
                pulled += applyTable(changes, TBL_SUMMARIES)
                pulled += applyTable(changes, TBL_TODOS)
            }
            if (config.syncModels) {
                maxModels = maxOf(maxModels, maxUpdatedAtFor(changes, MODEL_TABLES))
                pulled += applyTable(changes, TBL_MODEL_CONFIGS)
            }
            if (config.syncTokens) {
                maxTokens = maxOf(maxTokens, maxUpdatedAtFor(changes, TOKEN_TABLES))
                pulled += applyAppSettings(changes, force = false)
            }

            val remoteTombstones = response.getAsJsonArray("tombstones") ?: JsonArray()
            for (element in remoteTombstones) {
                val ts = element.asJsonObject
                val tbl = ts.get("tbl")?.asString ?: continue
                val id = ts.get("id")?.asString ?: continue
                val deletedAt = ts.get("deletedAt")?.asLong ?: continue
                val categoryOn = if (tbl == TBL_MODEL_CONFIGS) config.syncModels else notesOn
                if (!categoryOn) continue
                if (applyTombstone(tbl, id, deletedAt)) deleted++
                if (tbl == TBL_MODEL_CONFIGS) {
                    maxModels = maxOf(maxModels, deletedAt)
                } else {
                    maxNotes = maxOf(maxNotes, deletedAt)
                }
            }

            // ── 4. 推进游标（仅在整轮成功后）──
            configStore.lastRev = response.get("rev")?.asLong ?: configStore.lastRev
            configStore.watermarkNotes = maxNotes
            configStore.watermarkModels = maxModels
            configStore.watermarkTokens = maxTokens
            configStore.lastSyncAt = System.currentTimeMillis()
            // 清理 30 天前的墓碑（此时所有在线设备早已收到）
            store.deleteTombstonesOlderThan(System.currentTimeMillis() - TOMBSTONE_RETENTION_MS)
            if (notesOn) postSyncHook.afterApply()

            val pushed = noteRows.values.sumOf { it.size } + modelConfigs.size +
                tombstones.size + if (pushTokens) 1 else 0
            return SyncResult.Success(
                pushed = pushed,
                pulled = pulled,
                deleted = deleted,
                serverSchemaVersion = serverInfo.schemaVersion
            )
        } catch (e: SyncApiException) {
            // 服务端兜底拦截：本端版本高于服务端（理论上已被前置检查挡住，这里覆盖竞态）
            if (e.statusCode == 409) {
                val serverVersion = e.serverSchemaVersion ?: SyncProtocol.LEGACY_SCHEMA_VERSION
                logger.w(
                    TAG,
                    "sync refused by server: server v$serverVersion < client v${SyncProtocol.SCHEMA_VERSION}"
                )
                return SyncResult.ServerOutdated(serverVersion)
            }
            logger.w(TAG, "sync failed: ${e.message}")
            return SyncResult.Error(e.message ?: e.javaClass.simpleName)
        } catch (e: Exception) {
            logger.w(TAG, "sync failed: ${e.message}")
            return SyncResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    // ── 远端变更应用 ──

    /** 取指定表在本轮拉取数据中的最大更新时间（会话/消息用 updated_at，其余用 updatedAt）。 */
    private fun maxUpdatedAtFor(changes: JsonObject, tables: Set<String>): Long {
        var max = 0L
        for (tbl in tables) {
            val array = changes.getAsJsonArray(tbl) ?: continue
            for (element in array) {
                val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val ts = obj.get("updatedAt")?.takeIf { it.isJsonPrimitive }?.asLong
                    ?: obj.get("updated_at")?.takeIf { it.isJsonPrimitive }?.asLong
                    ?: 0L
                if (ts > max) max = ts
            }
        }
        return max
    }

    private fun entityRows(changes: JsonObject, tbl: String): List<JsonObject> =
        changes.getAsJsonArray(tbl)?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
            ?: emptyList()

    private fun idOf(table: String, obj: JsonObject): String? =
        obj.get(idFieldFor(table))?.takeIf { it.isJsonPrimitive }?.asString

    private fun updatedAtOf(obj: JsonObject): Long =
        obj.get("updatedAt")?.takeIf { it.isJsonPrimitive }?.asLong
            ?: obj.get("updated_at")?.takeIf { it.isJsonPrimitive }?.asLong
            ?: 0L

    private suspend fun applyTable(
        changes: JsonObject,
        table: String,
        onlyIfNewer: Boolean = false
    ): Int {
        var count = 0
        for (json in entityRows(changes, table)) {
            val id = idOf(table, json) ?: continue
            val row = SyncRow(table = table, id = id, updatedAt = updatedAtOf(json), json = json.toString())
            if (store.applyRow(table, row, onlyIfNewer)) count++
        }
        return count
    }

    private suspend fun applyAppSettings(changes: JsonObject, force: Boolean): Int {
        for (obj in entityRows(changes, TBL_APP_SETTINGS)) {
            val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            if (id != APP_SETTINGS_ID) continue
            val updatedAt = obj.get("updatedAt")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
            val github = obj.get("githubToken")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val gitee = obj.get("giteeToken")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (tokenStore.apply(github, gitee, updatedAt, force)) return 1
        }
        return 0
    }

    private suspend fun applyTombstone(
        tbl: String,
        id: String,
        deletedAt: Long,
        onlyIfNewer: Boolean = false
    ): Boolean {
        if (tbl !in ALL_TABLES) return false
        return runCatching {
            store.applyTombstone(tbl, SyncTombstone(tbl, id, deletedAt), onlyIfNewer)
        }.getOrDefault(false)
    }

    private fun JsonObject.addRowArray(name: String, rows: List<SyncRow>) {
        if (rows.isEmpty()) return
        add(name, JsonArray().apply { rows.forEach { add(JsonParser.parseString(it.json)) } })
    }

    // ── 覆盖云端 / 从云端恢复的辅助逻辑 ──

    /** 当前启用的类别对应的云端表；「覆盖云端」只清空这些表。 */
    private fun enabledCloudTables(config: SyncConfig): List<String> = buildList {
        if (config.syncNotes) addAll(NOTES_TABLES)
        if (config.syncModels) add(TBL_MODEL_CONFIGS)
        if (config.syncTokens) add(TBL_APP_SETTINGS)
    }

    private fun buildPullPayload(): JsonObject = JsonObject().apply {
        addProperty("deviceId", configStore.deviceId)
        addProperty("schemaVersion", SyncProtocol.SCHEMA_VERSION)
        addProperty("lastRev", 0)
        add("changes", JsonObject())
        add("tombstones", JsonArray())
    }

    private fun buildPushPayload(
        lastRev: Long,
        changes: JsonObject,
        tombstones: JsonArray
    ): JsonObject = JsonObject().apply {
        addProperty("deviceId", configStore.deviceId)
        addProperty("schemaVersion", SyncProtocol.SCHEMA_VERSION)
        addProperty("lastRev", lastRev)
        add("changes", changes)
        add("tombstones", tombstones)
    }

    /** 覆盖本地前清空本机启用的同步数据。 */
    private suspend fun wipeLocalData(config: SyncConfig, cloudChanges: JsonObject) {
        if (config.syncNotes) {
            store.wipe(NOTES_TABLES.toList())
            store.deleteTombstonesFor(NOTES_TABLES.toList())
        }
        if (config.syncModels) {
            val cloudModelIds = entityRows(cloudChanges, TBL_MODEL_CONFIGS)
                .mapNotNull { idOf(TBL_MODEL_CONFIGS, it) }
                .toSet()
            val localModelIds = store.allRows(TBL_MODEL_CONFIGS).map { it.id }.toSet()
            store.wipe(listOf(TBL_MODEL_CONFIGS))
            store.clearModelReferences(localModelIds - cloudModelIds)
            store.deleteTombstonesFor(listOf(TBL_MODEL_CONFIGS))
        }
    }

    /** 收集本机全部可同步实体（不做水位线过滤），供合并恢复的补推使用。 */
    private suspend fun collectLocalRows(config: SyncConfig): List<SyncRow> {
        val rows = mutableListOf<SyncRow>()
        if (config.syncNotes) {
            NOTES_TABLES.forEach { rows += store.allRows(it) }
        }
        if (config.syncModels) {
            rows += store.allRows(TBL_MODEL_CONFIGS)
        }
        return rows
    }

    /** 本机独有的、或比云端更新的记录（合并恢复补推用）。 */
    private fun buildPendingChanges(remote: JsonObject, rows: List<SyncRow>): JsonObject {
        val out = JsonObject()
        val remoteVersions = HashMap<String, Map<String, Long>>()
        for (row in rows) {
            val versions = remoteVersions.getOrPut(row.table) { remoteVersionMap(remote, row.table) }
            val remoteUpdatedAt = versions[row.id]
            if (remoteUpdatedAt != null && remoteUpdatedAt >= row.updatedAt) continue
            val array = out.getAsJsonArray(row.table) ?: JsonArray().also { out.add(row.table, it) }
            array.add(JsonParser.parseString(row.json))
        }
        return out
    }

    private fun remoteVersionMap(changes: JsonObject, tbl: String): Map<String, Long> {
        val result = HashMap<String, Long>()
        for (json in entityRows(changes, tbl)) {
            val id = idOf(tbl, json) ?: continue
            result[id] = updatedAtOf(json)
        }
        return result
    }

    /** 合并恢复时把本地待推送的墓碑一起带上，避免云端已删除的数据被本机旧数据复活。 */
    private suspend fun buildLocalTombstones(config: SyncConfig): JsonArray {
        val out = JsonArray()
        for (ts in store.tombstonesSince(-1)) {
            val categoryOn = if (ts.table == TBL_MODEL_CONFIGS) config.syncModels else config.syncNotes
            if (!categoryOn) continue
            out.add(JsonObject().apply {
                addProperty("tbl", ts.table)
                addProperty("id", ts.id)
                addProperty("deletedAt", ts.deletedAt)
            })
        }
        return out
    }

    /** 快照中指定表的实体与墓碑的最大时间戳。 */
    private fun snapshotMaxTimestamp(
        changes: JsonObject,
        tombstones: JsonArray,
        tables: Set<String>
    ): Long = maxOf(maxUpdatedAtFor(changes, tables), tombstones.maxTimestamp(tables))

    private fun JsonArray.maxTimestamp(tables: Set<String>): Long {
        var max = 0L
        for (element in this) {
            val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val tbl = obj.get("tbl")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            if (tbl !in tables) continue
            val deletedAt = obj.get("deletedAt")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
            if (deletedAt > max) max = deletedAt
        }
        return max
    }

    companion object {
        private const val TAG = "CloudSync"
        private const val TOMBSTONE_RETENTION_MS = 30L * 24 * 60 * 60 * 1000

        const val TBL_SUBJECTS = "subjects"
        const val TBL_FRAGMENTS = "fragments"
        const val TBL_PAGES = "notebook_pages"
        const val TBL_FOLDERS = "folders"
        const val TBL_CONVERSATIONS = "home_conversations"
        const val TBL_MESSAGES = "home_messages"
        const val TBL_DIARY = "diary"
        const val TBL_SUMMARIES = "subject_summaries"
        const val TBL_TODOS = "todo_items"
        const val TBL_MODEL_CONFIGS = "model_configs"

        /** 更新源令牌：不落在 Room 里，只作为同步载荷中的一条单行记录。 */
        const val TBL_APP_SETTINGS = "app_settings"
        const val APP_SETTINGS_ID = "singleton"

        /** 笔记类表集合：用于按类别汇总水位线与最大时间戳。 */
        val NOTES_TABLES = setOf(
            TBL_SUBJECTS, TBL_FRAGMENTS, TBL_PAGES, TBL_FOLDERS,
            TBL_CONVERSATIONS, TBL_MESSAGES, TBL_DIARY, TBL_SUMMARIES, TBL_TODOS
        )
        val MODEL_TABLES = setOf(TBL_MODEL_CONFIGS)
        val TOKEN_TABLES = setOf(TBL_APP_SETTINGS)
        val ALL_TABLES = NOTES_TABLES + MODEL_TABLES

        /** 主键字段：摘要表用 subjectId，其余用 id（与 Room 实体一致）。 */
        fun idFieldFor(table: String): String =
            if (table == TBL_SUMMARIES) "subjectId" else "id"
    }
}
