package com.lingji.core.sync

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Base64

/** 服务端当前持有的主动执行租约；桌面端只读取用于展示。 */
data class AgentInfo(
    val owner: String = "",
    val label: String = "",
    val preferred: String = "",
    val active: Boolean = false,
    val until: Long = 0,
    val serverTime: Long = 0
) {
    /** 以服务端时钟计算的剩余租期，客户端时钟偏差不影响判断。 */
    val remainingMs: Long get() = (until - serverTime).coerceAtLeast(0)
}

/** 一轮同步的结果。 */
sealed interface SyncResult {
    /** 未启用或配置不完整，本轮未执行。 */
    data object Disabled : SyncResult

    data class Success(
        val pushed: Int,
        val pulled: Int,
        val deleted: Int,
        /** 服务端协议版本（正常同步时必然 >= 本端版本）。 */
        val serverSchemaVersion: Int = SyncProtocol.SCHEMA_VERSION,
        val agentOwner: String? = null,
        val agentInfo: AgentInfo? = null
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
 *  - 各类 Room DAO 收敛为 [SyncLocalStore]；
 *  - `android.util.Log` → [SyncLogger]；
 *  - 待办闹钟重排 / UI 刷新 → [PostSyncHook]；
 *  - GitHub/Gitee 令牌读写 → [SyncTokenStore]；
 *  - 同步 HTTP → [SyncTransport]，工作流图片分片 → [SyncAssetTransport]。
 *
 * 协议与合并规则见 server/lingji_sync_server.py 头部注释。
 * 可靠性约定：
 *  - 仅在服务器返回成功后推进 watermark / lastRev，失败则下轮全量重发，不丢数据；
 *  - watermark 取「本轮推送 + 应用」的最大时间戳，避免把刚拉取的远端数据再次推回造成回声；
 *  - 任何单条记录应用失败仅跳过该条，不影响整轮结果；
 *  - v6 资产二进制走分片接口，元数据先落库、哈希校验通过才替换正式文件。
 */
class SyncRepository(
    private val configStore: SyncConfigStore,
    private val api: SyncTransport,
    private val store: SyncLocalStore,
    private val tokenStore: SyncTokenStore = EmptySyncTokenStore,
    private val logger: SyncLogger = NoopSyncLogger,
    private val postSyncHook: PostSyncHook = PostSyncHook {},
    /** 工作流图片目录；为 null 时工作流仍同步元数据，但不传二进制。 */
    private val assetFiles: WorkflowAssetFiles? = null,
    private val assetApi: SyncAssetTransport? = api as? SyncAssetTransport,
) {
    private val gson = Gson()
    private val syncMutex = Mutex()

    /** 本轮需要上行的资产：文件 + 已计算的 sha256（元数据与分片共用同一个哈希）。 */
    private data class AssetPush(
        val asset: WorkflowAssetFiles.AssetFile,
        val sha256: String
    )

    /** 远端登记但本地缺失 / 过旧的资产，等 JSON 同步结束后再分片下载。 */
    private data class AssetDownload(
        val workflowId: String,
        val name: String,
        val sha256: String,
        val updatedAt: Long,
        val size: Long
    ) {
        val key: String get() = "$workflowId/$name"
    }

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
            if (config.syncWorkflows) configStore.watermarkWorkflows = -1
            if (config.syncChat) configStore.watermarkChat = -1
            if (config.syncModels) configStore.watermarkModels = -1
            if (config.syncTokens) configStore.watermarkTokens = -1
            if (config.syncWorkflows) configStore.clearKnownWorkflowState()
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
            val assetDownloads = mutableListOf<AssetDownload>()
            if (config.syncNotes) {
                pulled += applyTable(changes, TBL_FOLDERS, mergeLocal)
                pulled += applyTable(changes, TBL_SUBJECTS, mergeLocal)
                pulled += applyTable(changes, TBL_DIARY, mergeLocal)
                AGENT_TABLES.forEach { pulled += applyTable(changes, it, mergeLocal) }
                pulled += applyTable(changes, TBL_FRAGMENTS, mergeLocal)
                pulled += applyTable(changes, TBL_PAGES, mergeLocal)
                pulled += applyTable(changes, TBL_SUMMARIES, mergeLocal)
                pulled += applyTable(changes, TBL_TODOS, mergeLocal)
            }
            if (config.syncChat) {
                pulled += applyTable(changes, TBL_CONVERSATIONS, mergeLocal)
                pulled += applyTable(changes, TBL_MESSAGES, mergeLocal)
            }
            if (config.syncWorkflows) {
                pulled += applyTable(changes, TBL_WORKFLOWS, mergeLocal)
                pulled += applyWorkflowNodes(changes, mergeLocal)
                pulled += applyWorkflowAssets(changes, mergeLocal, assetDownloads)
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
                if (!isCategoryOn(tbl, config)) continue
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
                        pulled += applyTable(pushedChanges, TBL_DIARY, onlyIfNewer = true)
                        AGENT_TABLES.forEach { pulled += applyTable(pushedChanges, it, onlyIfNewer = true) }
                        pulled += applyTable(pushedChanges, TBL_FRAGMENTS, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_PAGES, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_SUMMARIES, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_TODOS, onlyIfNewer = true)
                    }
                    if (config.syncChat) {
                        pulled += applyTable(pushedChanges, TBL_CONVERSATIONS, onlyIfNewer = true)
                        pulled += applyTable(pushedChanges, TBL_MESSAGES, onlyIfNewer = true)
                    }
                    if (config.syncWorkflows) {
                        pulled += applyTable(pushedChanges, TBL_WORKFLOWS, onlyIfNewer = true)
                        pulled += applyWorkflowNodes(pushedChanges, onlyIfNewer = true)
                        pulled += applyWorkflowAssets(pushedChanges, true, assetDownloads)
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

            // ── 4.5 合并模式下本机较新的资产也要传二进制 ──
            if (mergeLocal && config.syncWorkflows && assetFiles != null) {
                val cloudAssetVersions = remoteVersionMap(changes, TBL_WORKFLOW_ASSETS)
                val localPushes = buildAssetPushes(
                    assetFiles.listAll(store.allRows(TBL_WORKFLOWS).map { it.id })
                ).filter { it.asset.updatedAt > (cloudAssetVersions[it.asset.key] ?: 0L) }
                uploadWorkflowAssets(config, localPushes)
            }

            // 快照与墓碑都应用完，再补拉缺失 / 过旧的资产
            if (config.syncWorkflows) downloadWorkflowAssets(config, assetDownloads)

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
            if (config.syncChat) {
                configStore.watermarkChat = maxOf(
                    configStore.watermarkChat,
                    snapshotMaxTimestamp(changes, snapshotTombstones, CHAT_TABLES),
                    localRows.filter { it.table in CHAT_TABLES }.maxOfOrNull { it.updatedAt } ?: 0L,
                    pendingTombstones.maxTimestamp(CHAT_TABLES)
                )
            }
            if (config.syncWorkflows) {
                configStore.watermarkWorkflows = maxOf(
                    configStore.watermarkWorkflows,
                    snapshotMaxTimestamp(changes, snapshotTombstones, WORKFLOW_TABLES),
                    localRows.filter { it.table in WORKFLOW_TABLES }.maxOfOrNull { it.updatedAt } ?: 0L,
                    pendingTombstones.maxTimestamp(WORKFLOW_TABLES)
                )
                rememberWorkflowState()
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
            val wmWorkflows = configStore.watermarkWorkflows
            val wmChat = configStore.watermarkChat
            var maxWorkflows = wmWorkflows
            var maxChat = wmChat
            val notesOn = config.syncNotes
            val workflowsOn = config.syncWorkflows
            val chatOn = config.syncChat

            // ── 0.5 工作流基线：升级到 v5/v6 后首次同步补一次「仅工作流」全量拉取 ──
            // 旧客户端（v4 及以前）不认识工作流表，却会推进全局 lastRev；
            // 不补基线的话，它们在线期间别处新建/修改的工作流在升级后会被永久跳过。
            if (workflowsOn && !configStore.workflowBaselineDone) {
                runCatching {
                    val snapshot = api.sync(config.baseUrl, config.token, buildPullPayload())
                    val snapChanges = snapshot.getAsJsonObject("changes") ?: JsonObject()
                    val snapTombstones = snapshot.getAsJsonArray("tombstones") ?: JsonArray()
                    applyTable(snapChanges, TBL_WORKFLOWS, onlyIfNewer = true)
                    applyWorkflowNodes(snapChanges, onlyIfNewer = true)
                    val baselineDownloads = mutableListOf<AssetDownload>()
                    applyWorkflowAssets(snapChanges, onlyIfNewer = true, baselineDownloads)
                    downloadWorkflowAssets(config, baselineDownloads)
                    for (element in snapTombstones) {
                        val ts = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val tbl = ts.get("tbl")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                        if (tbl !in WORKFLOW_TABLES) continue
                        val id = ts.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                        val deletedAt = ts.get("deletedAt")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
                        applyTombstone(tbl, id, deletedAt, onlyIfNewer = true)
                    }
                    maxWorkflows = maxOf(
                        maxWorkflows,
                        maxUpdatedAtFor(snapChanges, WORKFLOW_TABLES),
                        snapTombstones.maxTimestamp(WORKFLOW_TABLES)
                    )
                    configStore.workflowBaselineDone = true
                }.onFailure {
                    // 基线失败不阻断本轮普通同步；下一轮会重试
                    logger.w(TAG, "workflow baseline pull failed: ${it.message}")
                }
            }

            // ── 1. 收集本地变更（按开关过滤，各类用自己的水位线）──
            val allWorkflows = if (workflowsOn) store.allRows(TBL_WORKFLOWS) else emptyList()
            val workflowIds = allWorkflows.map { it.id }.toSet()
            val allWorkflowNodes = if (workflowsOn) {
                store.allRows(TBL_WORKFLOW_NODES).filter {
                    val wid = jsonField(it.json, "workflowId")
                    wid != null && wid in workflowIds
                }
            } else emptyList()
            val allWorkflowAssets = if (workflowsOn && assetFiles != null) {
                assetFiles.listAll(allWorkflows.map { it.id })
            } else emptyList()
            val workflows = allWorkflows.filter { it.updatedAt > wmWorkflows }
            val workflowNodes = allWorkflowNodes.filter { it.updatedAt > wmWorkflows }
            val workflowAssets = allWorkflowAssets.filter { it.updatedAt > wmWorkflows }
            val workflowAssetPushes = buildAssetPushes(workflowAssets)

            val noteRows: Map<String, List<SyncRow>> = if (notesOn) {
                NOTES_TABLES.associateWith { store.rowsUpdatedSince(it, wmNotes) }
            } else emptyMap()
            val conversations =
                if (chatOn) store.rowsUpdatedSince(TBL_CONVERSATIONS, wmChat) else emptyList()
            // read_at 是设备级状态，不参与云同步：推送前一并归零
            val messages = if (chatOn) {
                store.rowsUpdatedSince(TBL_MESSAGES, wmChat).map { it.copy(json = zeroReadAt(it.json)) }
            } else emptyList()
            val modelConfigs =
                if (config.syncModels) store.rowsUpdatedSince(TBL_MODEL_CONFIGS, wmModels) else emptyList()

            // 墓碑按类别过滤；取各类水位中更早的一个作为查询下界，避免刚开启的那一类漏推墓碑。
            val tombstones = store.tombstonesSince(
                minOf(wmNotes, wmModels, wmWorkflows, wmChat, wmTokens)
            ).filter { isCategoryOn(it.table, config) }
            val noteTombstones = tombstones.filter { it.table in NOTES_TABLES }
            val chatTombstones = tombstones.filter { it.table in CHAT_TABLES }
            val modelTombstones = tombstones.filter { it.table == TBL_MODEL_CONFIGS }

            // 工作流删除入口分散在 UI 与 agent 工具中，统一用「与本机上次成功同步的快照做差集」推导墓碑
            val existingTombstoneKeys = tombstones.map { it.table to it.id }.toSet()
            val derivedWorkflowTombstones = if (workflowsOn) {
                deriveWorkflowDeletions(allWorkflows, allWorkflowNodes, allWorkflowAssets)
                    .filter { (it.table to it.id) !in existingTombstoneKeys }
            } else emptyList()

            // 更新源令牌：单行记录（id=singleton），按 updatedAt 做 LWW
            val tokens = tokenStore.snapshot()
            val pushTokens = config.syncTokens && tokens.updatedAt > wmTokens

            val payload = JsonObject().apply {
                addProperty("deviceId", configStore.deviceId)
                addProperty("schemaVersion", SyncProtocol.SCHEMA_VERSION)
                addProperty("lastRev", configStore.lastRev)
                // 桌面没有 Dream 调度器，只读取执行者，不申请也不续期。
                if (notesOn || chatOn || workflowsOn) add("agent", JsonObject().apply {
                    addProperty("instance", "desktop-observer")
                    addProperty("op", "observe")
                })
                add("changes", JsonObject().apply {
                    noteRows.forEach { (table, rows) -> addRowArray(table, rows) }
                    addRowArray(TBL_CONVERSATIONS, conversations)
                    addRowArray(TBL_MESSAGES, messages)
                    addRowArray(TBL_MODEL_CONFIGS, modelConfigs)
                    addRowArray(TBL_WORKFLOWS, workflows)
                    addRowArray(TBL_WORKFLOW_NODES, workflowNodes)
                    addWorkflowAssetArray(workflowAssetPushes)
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
                    tombstones.forEach { ts -> add(tombstoneJson(ts)) }
                    derivedWorkflowTombstones.forEach { ts -> add(tombstoneJson(ts)) }
                })
            }

            // ── 2. 推送并拉取 ──
            val response = api.sync(config.baseUrl, config.token, payload)

            // ── 2.5 上传资产二进制（元数据行已随 JSON 落库）──
            if (workflowsOn && workflowAssetPushes.isNotEmpty()) {
                uploadWorkflowAssets(config, workflowAssetPushes)
            }

            // ── 3. 应用远端变更（按外键安全顺序，且只处理已开启的类别）──
            var pulled = 0
            var deleted = 0
            var maxNotes = wmNotes
            var maxModels = wmModels
            var maxTokens = wmTokens
            val assetDownloads = mutableListOf<AssetDownload>()

            // 本地本轮推送的记录时间戳计入各自水位线
            if (notesOn) {
                maxNotes = maxOf(
                    maxNotes,
                    noteRows.values.flatten().maxOfOrNull { it.updatedAt } ?: 0L,
                    noteTombstones.maxOfOrNull { it.deletedAt } ?: 0L
                )
            }
            if (chatOn) {
                maxChat = maxOf(
                    maxChat,
                    conversations.maxOfOrNull { it.updatedAt } ?: 0L,
                    messages.maxOfOrNull { it.updatedAt } ?: 0L,
                    chatTombstones.maxOfOrNull { it.deletedAt } ?: 0L
                )
            }
            if (workflowsOn) {
                maxWorkflows = maxOf(
                    maxWorkflows,
                    workflows.maxOfOrNull { it.updatedAt } ?: 0L,
                    workflowNodes.maxOfOrNull { it.updatedAt } ?: 0L,
                    workflowAssets.maxOfOrNull { it.updatedAt } ?: 0L,
                    tombstones.filter { it.table in WORKFLOW_TABLES }.maxOfOrNull { it.deletedAt } ?: 0L,
                    derivedWorkflowTombstones.maxOfOrNull { it.deletedAt } ?: 0L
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
                pulled += applyTable(changes, TBL_DIARY)
                AGENT_TABLES.forEach { pulled += applyTable(changes, it) }
                pulled += applyTable(changes, TBL_FRAGMENTS)
                pulled += applyTable(changes, TBL_PAGES)
                pulled += applyTable(changes, TBL_SUMMARIES)
                pulled += applyTable(changes, TBL_TODOS)
            }
            if (chatOn) {
                maxChat = maxOf(maxChat, maxUpdatedAtFor(changes, CHAT_TABLES))
                pulled += applyTable(changes, TBL_CONVERSATIONS)
                pulled += applyTable(changes, TBL_MESSAGES)
            }
            if (workflowsOn) {
                maxWorkflows = maxOf(maxWorkflows, maxUpdatedAtFor(changes, WORKFLOW_TABLES))
                // 工作流先于节点/资产落库，避免节点指向不存在的工作流
                pulled += applyTable(changes, TBL_WORKFLOWS)
                pulled += applyWorkflowNodes(changes)
                pulled += applyWorkflowAssets(changes, downloads = assetDownloads)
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
                val ts = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val tbl = ts.get("tbl")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                val id = ts.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                val deletedAt = ts.get("deletedAt")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
                if (!isCategoryOn(tbl, config)) continue
                if (applyTombstone(tbl, id, deletedAt)) deleted++
                when (tbl) {
                    in MODEL_TABLES -> maxModels = maxOf(maxModels, deletedAt)
                    in WORKFLOW_TABLES -> maxWorkflows = maxOf(maxWorkflows, deletedAt)
                    in CHAT_TABLES -> maxChat = maxOf(maxChat, deletedAt)
                    else -> maxNotes = maxOf(maxNotes, deletedAt)
                }
            }

            // 墓碑应用完，再补拉本轮新增 / 更新的资产；失败会抛异常阻止水位线推进
            if (workflowsOn) downloadWorkflowAssets(config, assetDownloads)

            // ── 4. 推进游标（仅在整轮成功后）──
            configStore.lastRev = response.get("rev")?.asLong ?: configStore.lastRev
            configStore.watermarkNotes = maxNotes
            configStore.watermarkModels = maxModels
            configStore.watermarkTokens = maxTokens
            configStore.watermarkWorkflows = maxWorkflows
            configStore.watermarkChat = maxChat
            if (workflowsOn) rememberWorkflowState()
            configStore.lastSyncAt = System.currentTimeMillis()
            store.deleteTombstonesOlderThan(System.currentTimeMillis() - TOMBSTONE_RETENTION_MS)
            if (notesOn) postSyncHook.afterApply()

            val pushed = noteRows.values.sumOf { it.size } + conversations.size + messages.size +
                modelConfigs.size + workflows.size + workflowNodes.size + workflowAssets.size +
                tombstones.size + derivedWorkflowTombstones.size + if (pushTokens) 1 else 0
            val agentJson = response.getAsJsonObject("agent")
            return SyncResult.Success(
                pushed = pushed,
                pulled = pulled,
                deleted = deleted,
                serverSchemaVersion = serverInfo.schemaVersion,
                agentOwner = agentJson?.let {
                    val id = it["owner"]?.asString.orEmpty()
                    (it["label"]?.asString.orEmpty() + " " + id.take(6)).trim()
                },
                agentInfo = agentJson?.let {
                    AgentInfo(
                        owner = it["owner"]?.takeIf { v -> v.isJsonPrimitive }?.asString.orEmpty(),
                        label = it["label"]?.takeIf { v -> v.isJsonPrimitive }?.asString.orEmpty(),
                        preferred = it["preferred"]?.takeIf { v -> v.isJsonPrimitive }?.asString.orEmpty(),
                        active = it["active"]?.takeIf { v -> v.isJsonPrimitive }?.asBoolean == true,
                        until = it["until"]?.takeIf { v -> v.isJsonPrimitive }?.asLong ?: 0L,
                        serverTime = it["serverTime"]?.takeIf { v -> v.isJsonPrimitive }?.asLong ?: 0L
                    )
                }
            )
        } catch (e: SyncApiException) {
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
                val ts = updatedAtOf(obj)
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

    private fun jsonField(json: String, field: String): String? =
        runCatching { JsonParser.parseString(json).asJsonObject }
            .getOrNull()?.get(field)?.takeIf { it.isJsonPrimitive }?.asString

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

    /** 节点必须能找到所属工作流才落库，避免墓碑先到留下孤儿节点。 */
    private suspend fun applyWorkflowNodes(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_WORKFLOW_NODES)) {
            val id = idOf(TBL_WORKFLOW_NODES, json) ?: continue
            val workflowId = json.get("workflowId")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            if (store.localUpdatedAt(TBL_WORKFLOWS, workflowId) == null) continue
            val row = SyncRow(TBL_WORKFLOW_NODES, id, updatedAtOf(json), json.toString())
            if (store.applyRow(TBL_WORKFLOW_NODES, row, onlyIfNewer)) count++
        }
        return count
    }

    /**
     * 应用远端资产元数据。
     *
     * - v6 行（带 sha256，无 base64）：登记到 [downloads]，等 JSON 全部落库后分片下载，
     *   校验整张哈希一致才原子替换本地文件。
     * - v5 旧行（带 base64）：保留原路径，直接解码落盘，老数据与旧客户端仍可用。
     */
    private suspend fun applyWorkflowAssets(
        changes: JsonObject,
        onlyIfNewer: Boolean = false,
        downloads: MutableList<AssetDownload>? = null
    ): Int {
        val files = assetFiles ?: return 0
        var count = 0
        for (json in entityRows(changes, TBL_WORKFLOW_ASSETS)) {
            runCatching {
                val updatedAt = updatedAtOf(json)
                if (updatedAt <= 0L) return@runCatching
                val key = idOf(TBL_WORKFLOW_ASSETS, json) ?: return@runCatching
                val (workflowId, name) = WorkflowAssetFiles.splitKey(key) ?: return@runCatching
                if (store.localUpdatedAt(TBL_WORKFLOWS, workflowId) == null) return@runCatching
                val local = files.updatedAt(workflowId, name)
                if (local != null && local >= updatedAt) return@runCatching

                val sha = json.get("sha256")?.takeIf { it.isJsonPrimitive }?.asString
                if (!sha.isNullOrBlank()) {
                    val size = json.get("size")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                    if (size > 0 && downloads != null) {
                        downloads += AssetDownload(workflowId, name, sha, updatedAt, size)
                        count++
                    }
                    return@runCatching
                }

                // v5 旧格式：base64 内嵌
                val encoded = json.get("base64")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: return@runCatching
                val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
                    ?: return@runCatching
                if (files.put(workflowId, name, bytes, updatedAt)) count++
            }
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
        val applied = runCatching {
            store.applyTombstone(tbl, SyncTombstone(tbl, id, deletedAt), onlyIfNewer)
        }.getOrDefault(false)
        if (!applied) return false
        // 二进制资产与实体同生命周期
        when (tbl) {
            TBL_WORKFLOWS -> assetFiles?.deleteWorkflow(id)
            TBL_WORKFLOW_ASSETS -> WorkflowAssetFiles.splitKey(id)?.let { (workflowId, name) ->
                assetFiles?.delete(workflowId, name)
            }
        }
        return true
    }

    private fun JsonObject.addRowArray(name: String, rows: List<SyncRow>) {
        if (rows.isEmpty()) return
        add(name, JsonArray().apply { rows.forEach { add(JsonParser.parseString(it.json)) } })
    }

    private fun tombstoneJson(ts: SyncTombstone): JsonObject = JsonObject().apply {
        addProperty("tbl", ts.table)
        addProperty("id", ts.id)
        addProperty("deletedAt", ts.deletedAt)
    }

    /** `read_at` 是设备级已读状态，推送前归零，避免把本机已读状态带到其他设备。 */
    private fun zeroReadAt(json: String): String = runCatching {
        val obj = JsonParser.parseString(json).asJsonObject
        if (obj.has("read_at")) {
            obj.addProperty("read_at", 0)
            obj.toString()
        } else json
    }.getOrDefault(json)

    // ── 工作流资产二进制 ──

    private fun buildAssetPushes(assets: List<WorkflowAssetFiles.AssetFile>): List<AssetPush> {
        val files = assetFiles ?: return emptyList()
        return assets.mapNotNull { asset ->
            val file = files.file(asset.workflowId, asset.name) ?: return@mapNotNull null
            if (file.length() <= 0L) return@mapNotNull null
            val sha = WorkflowAssetFiles.sha256(file) ?: return@mapNotNull null
            AssetPush(asset.copy(size = file.length()), sha)
        }
    }

    private fun assetJson(push: AssetPush): JsonObject = JsonObject().apply {
        addProperty("id", push.asset.key)
        addProperty("workflowId", push.asset.workflowId)
        addProperty("name", push.asset.name)
        addProperty("updatedAt", push.asset.updatedAt)
        addProperty("size", push.asset.size)
        addProperty("sha256", push.sha256)
        addProperty("storage", "chunked")
    }

    private fun JsonObject.addWorkflowAssetArray(pushes: List<AssetPush>) {
        if (pushes.isEmpty()) return
        add(TBL_WORKFLOW_ASSETS, JsonArray().apply { pushes.forEach { add(assetJson(it)) } })
    }

    /**
     * 分片上传一组资产（顺序执行，避免多条 4 MB 请求同时占用内存）。
     * 任一资产失败立即抛出，整轮不推进水位线，下一轮按 uploadId（内容哈希）只补缺失分片。
     */
    private suspend fun uploadWorkflowAssets(config: SyncConfig, pushes: List<AssetPush>) {
        val files = assetFiles ?: return
        val transport = assetApi ?: return
        for (push in pushes) {
            val file = files.file(push.asset.workflowId, push.asset.name) ?: continue
            val size = file.length()
            if (size <= 0L) continue
            var sha = push.sha256
            var attempt = 0
            while (true) {
                val plan = transport.initAssetUpload(
                    config.baseUrl, config.token, push.asset.key, sha, size
                )
                for (index in plan.missing) {
                    val offset = index.toLong() * plan.chunkSize
                    val length = minOf(plan.chunkSize.toLong(), size - offset).toInt()
                    if (length <= 0) continue
                    transport.uploadAssetChunk(
                        config.baseUrl, config.token, plan.uploadId, index, file, offset, length
                    )
                }
                try {
                    transport.completeAssetUpload(config.baseUrl, config.token, plan.uploadId)
                    break
                } catch (e: AssetIntegrityException) {
                    // 服务端整张哈希不符：本机文件可能在传输期间被改写，重算一次后整张重传。
                    attempt++
                    val fresh = WorkflowAssetFiles.sha256(file)
                    if (attempt >= 2 || fresh == null || fresh == sha) throw e
                    logger.w(TAG, "asset ${push.asset.key} hash mismatch, retransmitting")
                    sha = fresh
                }
            }
        }
    }

    /** 分片下载缺失 / 过旧的资产：校验整张 sha256 通过后才替换正式文件。 */
    private suspend fun downloadWorkflowAssets(config: SyncConfig, downloads: List<AssetDownload>) {
        val files = assetFiles ?: return
        val transport = assetApi ?: return
        for (item in downloads.distinctBy { it.key }) {
            if (store.localUpdatedAt(TBL_WORKFLOWS, item.workflowId) == null) continue
            val local = files.updatedAt(item.workflowId, item.name)
            if (local != null && local >= item.updatedAt) continue
            val tmp = File.createTempFile("lingji-asset-", ".part")
            try {
                transport.downloadAsset(
                    config.baseUrl, config.token, item.key, item.sha256, item.size, tmp
                )
                if (!files.putFromFile(item.workflowId, item.name, tmp, item.updatedAt)) {
                    throw IllegalStateException("写入资产失败：${item.key}")
                }
            } finally {
                tmp.delete()
            }
        }
    }

    // ── 工作流删除推导 ──

    private fun deriveWorkflowDeletions(
        workflows: List<SyncRow>,
        nodes: List<SyncRow>,
        assets: List<WorkflowAssetFiles.AssetFile>
    ): List<SyncTombstone> {
        val now = System.currentTimeMillis()
        val workflowIds = workflows.map { it.id }.toSet()
        val nodeIds = nodes.map { it.id }.toSet()
        val assetKeys = assets.map { it.key }.toSet()
        val removed = mutableListOf<SyncTombstone>()
        configStore.knownWorkflowIds.filterNot { it in workflowIds }
            .forEach { removed += SyncTombstone(TBL_WORKFLOWS, it, now) }
        configStore.knownWorkflowNodeIds.filterNot { it in nodeIds }
            .forEach { removed += SyncTombstone(TBL_WORKFLOW_NODES, it, now) }
        configStore.knownWorkflowAssetKeys.filterNot { it in assetKeys }
            .forEach { removed += SyncTombstone(TBL_WORKFLOW_ASSETS, it, now) }
        return removed
    }

    private suspend fun rememberWorkflowState() {
        val workflows = store.allRows(TBL_WORKFLOWS)
        configStore.knownWorkflowIds = workflows.map { it.id }.toSet()
        configStore.knownWorkflowNodeIds = store.allRows(TBL_WORKFLOW_NODES).map { it.id }.toSet()
        configStore.knownWorkflowAssetKeys = assetFiles
            ?.listAll(workflows.map { it.id })
            ?.map { it.key }
            ?.toSet()
            ?: emptySet()
    }

    // ── 覆盖云端 / 从云端恢复的辅助逻辑 ──

    /** 当前启用的类别对应的云端表；「覆盖云端」只清空这些表。 */
    private fun enabledCloudTables(config: SyncConfig): List<String> = buildList {
        if (config.syncNotes) addAll(NOTES_TABLES)
        if (config.syncWorkflows) addAll(WORKFLOW_TABLES)
        if (config.syncChat) addAll(CHAT_TABLES)
        if (config.syncModels) add(TBL_MODEL_CONFIGS)
        if (config.syncTokens) add(TBL_APP_SETTINGS)
    }

    /** 某张同步表当前是否随其所属开关启用。 */
    private fun isCategoryOn(tbl: String, config: SyncConfig): Boolean = when (tbl) {
        in MODEL_TABLES -> config.syncModels
        in WORKFLOW_TABLES -> config.syncWorkflows
        in CHAT_TABLES -> config.syncChat
        TBL_APP_SETTINGS -> config.syncTokens
        else -> config.syncNotes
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
        if (config.syncChat) {
            store.wipe(CHAT_TABLES.toList())
            store.deleteTombstonesFor(CHAT_TABLES.toList())
        }
        if (config.syncWorkflows) {
            val workflowIds = store.allRows(TBL_WORKFLOWS).map { it.id }
            store.wipe(WORKFLOW_TABLES.toList())
            store.deleteTombstonesFor(WORKFLOW_TABLES.toList())
            workflowIds.forEach { assetFiles?.deleteWorkflow(it) }
            configStore.clearKnownWorkflowState()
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
        if (config.syncChat) {
            rows += store.allRows(TBL_CONVERSATIONS)
            rows += store.allRows(TBL_MESSAGES).map { it.copy(json = zeroReadAt(it.json)) }
        }
        if (config.syncWorkflows) {
            val workflows = store.allRows(TBL_WORKFLOWS)
            rows += workflows
            val ids = workflows.map { it.id }.toSet()
            rows += store.allRows(TBL_WORKFLOW_NODES).filter {
                jsonField(it.json, "workflowId") in ids
            }
            assetFiles?.listAll(ids)?.let { assets ->
                buildAssetPushes(assets).forEach { push ->
                    rows += SyncRow(TBL_WORKFLOW_ASSETS, push.asset.key, push.asset.updatedAt,
                        assetJson(push).toString())
                }
            }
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
            if (!isCategoryOn(ts.table, config)) continue
            out.add(tombstoneJson(ts))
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
        const val TBL_WORKFLOWS = "agent_workflows"
        const val TBL_WORKFLOW_NODES = "workflow_nodes"
        const val TBL_WORKFLOW_ASSETS = "workflow_assets"

        /** 更新源令牌：不落在本地表里，只作为同步载荷中的一条单行记录。 */
        const val TBL_APP_SETTINGS = "app_settings"
        const val APP_SETTINGS_ID = "singleton"

        /** 笔记类表集合：用于按类别汇总水位线与最大时间戳。 */
        val AGENT_TABLES = setOf("agent_memories", "habits", "impressions", "profile_clues")
        val NOTES_TABLES = AGENT_TABLES + setOf(
            TBL_SUBJECTS, TBL_FRAGMENTS, TBL_PAGES, TBL_FOLDERS,
            TBL_DIARY, TBL_SUMMARIES, TBL_TODOS
        )
        val MODEL_TABLES = setOf(TBL_MODEL_CONFIGS)
        val TOKEN_TABLES = setOf(TBL_APP_SETTINGS)
        val WORKFLOW_TABLES = setOf(TBL_WORKFLOWS, TBL_WORKFLOW_NODES, TBL_WORKFLOW_ASSETS)
        val CHAT_TABLES = setOf(TBL_CONVERSATIONS, TBL_MESSAGES)
        val ALL_TABLES = NOTES_TABLES + MODEL_TABLES + WORKFLOW_TABLES + CHAT_TABLES

        /** 主键字段：摘要表用 subjectId，其余用 id（与 Room 实体一致）。 */
        fun idFieldFor(table: String): String =
            when (table) {
                TBL_SUMMARIES -> "subjectId"
                "habits" -> "key"
                else -> "id"
            }
    }
}
