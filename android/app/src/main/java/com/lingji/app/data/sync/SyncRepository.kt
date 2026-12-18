package com.lingji.app.data.sync

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.FragmentDao
import com.lingji.app.data.db.dao.FolderDao
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.dao.ModelConfigDao
import com.lingji.app.data.db.dao.NotebookPageDao
import com.lingji.app.data.db.dao.SettingsDao
import com.lingji.app.data.db.dao.SubjectDao
import com.lingji.app.data.db.dao.SubjectSummaryDao
import com.lingji.app.data.db.dao.SyncTombstoneDao
import com.lingji.app.data.db.dao.TodoItemDao
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.FolderEntity
import com.lingji.app.data.db.entities.FragmentEntity
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import com.lingji.app.data.db.entities.ModelConfigEntity
import com.lingji.app.data.db.entities.NotebookPageEntity
import com.lingji.app.data.db.entities.SubjectEntity
import com.lingji.app.data.db.entities.SubjectSummaryEntity
import com.lingji.app.data.db.entities.SyncTombstoneEntity
import com.lingji.app.data.db.entities.TodoItemEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity
import com.lingji.app.data.remote.UpdateChecker
import com.lingji.app.data.remote.sync.AssetIntegrityException
import com.lingji.app.data.remote.sync.SyncApi
import com.lingji.app.data.remote.sync.SyncApiException
import com.lingji.app.data.workflow.WorkflowAssetFiles
import com.lingji.app.data.workflow.WorkflowAssetSync
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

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
        val agent: JsonObject? = null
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
 * 协议与合并规则见 server/lingji_sync_server.py 头部注释。
 * 可靠性约定：
 *  - 仅在服务器返回成功后推进 watermark / lastRev，失败则下轮全量重发，不丢数据；
 *  - watermark 取「本轮推送 + 应用」的最大时间戳，避免把刚拉取的远端数据再次推回造成回声；
 *  - 任何单条记录应用失败仅跳过该条，不影响整轮结果。
 */
@Singleton
class SyncRepository @Inject constructor(
    private val configStore: SyncConfigStore,
    private val api: SyncApi,
    private val subjectDao: SubjectDao,
    private val fragmentDao: FragmentDao,
    private val pageDao: NotebookPageDao,
    private val folderDao: FolderDao,
    private val homeChatDao: HomeChatDao,
    private val diaryDao: DiaryDao,
    private val agentRows: AgentSyncRows,
    private val summaryDao: SubjectSummaryDao,
    private val tombstoneDao: SyncTombstoneDao,
    private val todoItemDao: TodoItemDao,
    private val modelConfigDao: ModelConfigDao,
    private val settingsDao: SettingsDao,
    private val workflowDao: WorkflowDao,
    @ApplicationContext private val context: Context,
    private val updateChecker: UpdateChecker,
    private val reminderScheduler: com.lingji.app.data.reminder.TodoReminderScheduler
) {
    private val gson = Gson()
    private val syncMutex = Mutex()

    /** 工作流图片资产的文件访问（与 WorkflowAssets 共用同一目录约定）。 */
    private val workflowAssetFiles = WorkflowAssetSync(
        File(context.filesDir, WorkflowAssetFiles.ROOT_FOLDER)
    )

    /** 本轮需要上行的资产：文件 + 已计算的 sha256（元数据与分片共用同一个哈希）。 */
    private data class AssetPush(
        val asset: WorkflowAssetSync.AssetFile,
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

    suspend fun syncNow(agent: JsonObject? = null): SyncResult = syncMutex.withLock { syncLocked(agent) }

    /** 防止主动结果在租约确认之前被普通同步读出。模型调用不占用同步锁。 */
    internal suspend fun <T> exclusive(block: suspend () -> T): T = syncMutex.withLock { block() }

    // 信息岛：云同步「覆盖云端数据」——清空云端启用表后全量回推本机数据
    /**
     * 用本机数据整体覆盖云端。
     *
     * 先清空云端启用的同步表（保留模型目录等非同步数据），再把本机数据全量重推；
     * 水位线归零保证「本机有的全部上传」，云端独有的记录随之消失。
     * 需要服务端支持 `/api/sync/reset`，旧服务器会回 404，此时提示升级服务端。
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
            Log.w(TAG, "overwrite cloud failed: ${e.message}")
            SyncResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    // 信息岛：云同步「从云端恢复」——先拉快照，再按「覆盖本地 / 合并本地」落地
    /**
     * 从云端恢复数据。
     *
     * @param mergeLocal true = 合并本地：保留本机数据，仅用云端较新的记录覆盖；
     *   false = 覆盖本地：先清空本机启用的同步数据，再整体应用云端快照。
     *
     * 两者都先完整拉取快照再动本地，网络失败时本机数据保持原样。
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
            // 资产二进制在快照 JSON 全部落库、墓碑应用完后再下载；失败则不推进游标
            val assetDownloads = mutableListOf<AssetDownload>()
            if (config.syncNotes) {
                pulled += applyFolders(changes, onlyIfNewer = mergeLocal)
                pulled += applySubjects(changes, onlyIfNewer = mergeLocal)
                pulled += applyDiaries(changes, onlyIfNewer = mergeLocal)
                pulled += agentRows.apply(changes)
                pulled += applyFragments(changes, onlyIfNewer = mergeLocal)
                pulled += applyPages(changes, onlyIfNewer = mergeLocal)
                pulled += applySummaries(changes, onlyIfNewer = mergeLocal)
                pulled += applyTodoItems(changes, onlyIfNewer = mergeLocal)
            }
            if (config.syncChat) {
                pulled += applyConversations(changes, onlyIfNewer = mergeLocal)
                pulled += applyMessages(changes, onlyIfNewer = mergeLocal)
            }
            if (config.syncWorkflows) {
                pulled += applyWorkflows(changes, onlyIfNewer = mergeLocal)
                pulled += applyWorkflowNodes(changes, onlyIfNewer = mergeLocal)
                pulled += applyWorkflowAssets(
                    changes, onlyIfNewer = mergeLocal, downloads = assetDownloads
                )
            }
            if (config.syncModels) {
                pulled += applyModelConfigs(changes, onlyIfNewer = mergeLocal)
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

            // ── 4. 合并模式：本机独有的、或比云端更新的记录补推一次，避免因水位线推进而漏传 ──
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
                    // 服务端串行处理，这一轮通常没有其他设备的新数据；有则按较新者合并
                    val pushedChanges = pushedResponse.getAsJsonObject("changes") ?: JsonObject()
                    if (config.syncNotes) {
                        pulled += applyFolders(pushedChanges, onlyIfNewer = true)
                        pulled += applySubjects(pushedChanges, onlyIfNewer = true)
                        pulled += applyDiaries(pushedChanges, onlyIfNewer = true)
                        pulled += agentRows.apply(pushedChanges)
                        pulled += applyFragments(pushedChanges, onlyIfNewer = true)
                        pulled += applyPages(pushedChanges, onlyIfNewer = true)
                        pulled += applySummaries(pushedChanges, onlyIfNewer = true)
                        pulled += applyTodoItems(pushedChanges, onlyIfNewer = true)
                    }
                    if (config.syncChat) {
                        pulled += applyConversations(pushedChanges, onlyIfNewer = true)
                        pulled += applyMessages(pushedChanges, onlyIfNewer = true)
                    }
                    if (config.syncWorkflows) {
                        pulled += applyWorkflows(pushedChanges, onlyIfNewer = true)
                        pulled += applyWorkflowNodes(pushedChanges, onlyIfNewer = true)
                        pulled += applyWorkflowAssets(
                            pushedChanges, onlyIfNewer = true, downloads = assetDownloads
                        )
                    }
                    if (config.syncModels) {
                        pulled += applyModelConfigs(pushedChanges, onlyIfNewer = true)
                    }
                    finalRev = pushedResponse.get("rev")?.takeIf { it.isJsonPrimitive }?.asLong
                        ?: snapshotRev
                }
                pendingTombstones.forEach { pushed++ }
                pushed += pending.entrySet().sumOf { it.value.asJsonArray.size() }

                // 合并模式下本机较新的资产同样要传二进制：元数据已随 pending 推送，
                // 这里按云端版本过滤后分片上传；失败会阻止游标推进，下一轮续传。
                if (config.syncWorkflows) {
                    val cloudAssetVersions = remoteVersionMap(changes, TBL_WORKFLOW_ASSETS)
                    val localAssetPushes = buildAssetPushes(
                        workflowAssetFiles.listAll(workflowDao.getAllOnce().map { it.id })
                    ).filter { it.asset.updatedAt > (cloudAssetVersions[it.asset.key] ?: 0L) }
                    uploadWorkflowAssets(config, localAssetPushes)
                }
            }

            // 快照与墓碑都应用完，再补拉缺失 / 过旧的资产
            if (config.syncWorkflows) downloadWorkflowAssets(config, assetDownloads)

            // ── 5. 游标与水位线：恢复到什么程度就记到什么程度，避免下一轮回声重推 ──
            configStore.lastRev = finalRev
            if (config.syncNotes) {
                configStore.watermarkNotes = maxOf(
                    configStore.watermarkNotes,
                    snapshotMaxTimestamp(changes, snapshotTombstones, NOTES_TABLES),
                    localRows.filter { it.tbl in NOTES_TABLES }.maxOfOrNull { it.updatedAt } ?: 0L,
                    pendingTombstones.maxTimestamp(NOTES_TABLES)
                )
            }
            if (config.syncChat) {
                configStore.watermarkChat = maxOf(
                    configStore.watermarkChat,
                    snapshotMaxTimestamp(changes, snapshotTombstones, CHAT_TABLES),
                    localRows.filter { it.tbl in CHAT_TABLES }.maxOfOrNull { it.updatedAt } ?: 0L,
                    pendingTombstones.maxTimestamp(CHAT_TABLES)
                )
            }
            if (config.syncWorkflows) {
                configStore.watermarkWorkflows = maxOf(
                    configStore.watermarkWorkflows,
                    snapshotMaxTimestamp(changes, snapshotTombstones, WORKFLOW_TABLES),
                    localRows.filter { it.tbl in WORKFLOW_TABLES }.maxOfOrNull { it.updatedAt } ?: 0L,
                    pendingTombstones.maxTimestamp(WORKFLOW_TABLES)
                )
                // 恢复后重建删除推导快照，避免下一轮把「刚恢复的数据」误判为本机删除
                rememberWorkflowState()
            }
            if (config.syncModels) {
                configStore.watermarkModels = maxOf(
                    configStore.watermarkModels,
                    snapshotMaxTimestamp(changes, snapshotTombstones, MODEL_TABLES),
                    localRows.filter { it.tbl == TBL_MODEL_CONFIGS }.maxOfOrNull { it.updatedAt } ?: 0L,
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
            if (config.syncNotes) reminderScheduler.refreshAll()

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
            Log.w(TAG, "restore from cloud failed: ${e.message}")
            SyncResult.Error(e.message ?: e.javaClass.simpleName)
        } catch (e: Exception) {
            Log.w(TAG, "restore from cloud failed: ${e.message}")
            SyncResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun syncLocked(agent: JsonObject? = null): SyncResult {
        val config = configStore.loadConfig()
        if (!config.enabled || !config.isValid) return SyncResult.Disabled

        try {
            // ── 0. 协议版本前置检查（主闸门）──
            // 服务端版本低于本端时直接停下：旧服务器的同步表白名单不认识本版新增的表 / 字段，
            // 推上去会被静默丢弃（同步显示成功，换设备却没有数据）。
            val serverInfo = api.serverInfo(config.baseUrl, config.token)
            if (!SyncProtocol.isServerCompatible(serverInfo.schemaVersion)) {
                Log.w(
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

            // ── 0.5 工作流基线：v5 首次同步补一次「仅工作流」全量拉取 ──
            // 旧客户端（v4 及以前）不认识工作流表，却会推进全局 lastRev；
            // 不补基线的话，它们在线期间别处新建/修改的工作流在升级后会被永久跳过。
            if (workflowsOn && !configStore.workflowBaselineDone) {
                runCatching {
                    val snapshot = api.sync(config.baseUrl, config.token, buildPullPayload())
                    val snapChanges = snapshot.getAsJsonObject("changes") ?: JsonObject()
                    val snapTombstones = snapshot.getAsJsonArray("tombstones") ?: JsonArray()
                    applyWorkflows(snapChanges, onlyIfNewer = true)
                    applyWorkflowNodes(snapChanges, onlyIfNewer = true)
                    val baselineDownloads = mutableListOf<AssetDownload>()
                    applyWorkflowAssets(snapChanges, onlyIfNewer = true, downloads = baselineDownloads)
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
                    Log.w(TAG, "workflow baseline pull failed: ${it.message}")
                }
            }

            // ── 1. 收集本地变更（按开关过滤，各类用自己的水位线）──
            // 工作流、对话记录各自独立开关、独立水位线，关闭时既不收集也不应用。
            val allWorkflows = if (workflowsOn) workflowDao.getAllOnce() else emptyList()
            val allWorkflowNodes =
                if (workflowsOn) allWorkflows.flatMap { workflowDao.getNodesOnce(it.id) } else emptyList()
            val allWorkflowAssets =
                if (workflowsOn) workflowAssetFiles.listAll(allWorkflows.map { it.id }) else emptyList()
            val workflows = allWorkflows.filter { it.updatedAt > wmWorkflows }
            val workflowNodes = allWorkflowNodes.filter { it.updatedAt > wmWorkflows }
            val workflowAssets = allWorkflowAssets.filter { it.updatedAt > wmWorkflows }
            // 元数据行与分片共用同一份 sha256：先算一次，避免上传前再次扫盘
            val workflowAssetPushes = buildAssetPushes(workflowAssets)

            val subjects = if (notesOn) subjectDao.getUpdatedSince(wmNotes) else emptyList()
            val fragments = if (notesOn) fragmentDao.getUpdatedSince(wmNotes) else emptyList()
            val pages = if (notesOn) pageDao.getUpdatedSince(wmNotes) else emptyList()
            val folders = if (notesOn) folderDao.getUpdatedSince(wmNotes) else emptyList()
            val conversations =
                if (chatOn) homeChatDao.getConversationsUpdatedSince(wmChat) else emptyList()
            val messages =
                if (chatOn) homeChatDao.getMessagesUpdatedSince(wmChat) else emptyList()
            val cognition = if (notesOn) agentRows.rows(if (configStore.agentMigrated) wmNotes else -1) else emptyList()
            val diaries = if (notesOn) diaryDao.getUpdatedSince(wmNotes) else emptyList()
            val summaries = if (notesOn) summaryDao.getUpdatedSince(wmNotes) else emptyList()
            val todoItems = if (notesOn) todoItemDao.getUpdatedSince(wmNotes) else emptyList()
            val modelConfigs =
                if (config.syncModels) modelConfigDao.getUpdatedSince(wmModels) else emptyList()

            // 墓碑按类别过滤，各类只推送自己开关对应表的墓碑。
            // 取各类水位中更早的一个作为查询下界，避免刚开启的那一类漏推墓碑。
            val tombstones = tombstoneDao
                .getSince(minOf(wmNotes, wmModels, wmWorkflows, wmChat))
                .filter { isCategoryOn(it.tbl, config) }
            val noteTombstones = tombstones.filter { it.tbl in NOTES_TABLES }
            val chatTombstones = tombstones.filter { it.tbl in CHAT_TABLES }
            val modelTombstones = tombstones.filter { it.tbl in MODEL_TABLES }

            // 工作流删除入口分散在 UI 与 agent 工具中，统一用「与本机上次成功同步的快照做差集」推导墓碑
            val existingTombstoneKeys = tombstones.map { it.tbl to it.id }.toSet()
            val derivedWorkflowTombstones = if (workflowsOn) {
                deriveWorkflowDeletions(allWorkflows, allWorkflowNodes, allWorkflowAssets)
                    .filter { (it.tbl to it.id) !in existingTombstoneKeys }
            } else {
                emptyList()
            }

            // 更新源令牌：单行记录（id=singleton），按 updatedAt 做 LWW
            val tokens = updateChecker.getTokenSnapshot()
            val pushTokens = config.syncTokens && tokens.updatedAt > wmTokens

            val payload = JsonObject().apply {
                addProperty("deviceId", configStore.deviceId)
                // 服务端据此兜底：客户端版本高于自己时返回 409，防止「检查通过后服务器被换回旧版」
                addProperty("schemaVersion", SyncProtocol.SCHEMA_VERSION)
                if (agent != null) add("agent", agent)
                addProperty("lastRev", if (notesOn && !configStore.agentMigrated) 0L else configStore.lastRev)
                add("changes", JsonObject().apply {
                    addEntityArray(TBL_SUBJECTS, subjects)
                    addEntityArray(TBL_FRAGMENTS, fragments)
                    addEntityArray(TBL_PAGES, pages)
                    addEntityArray(TBL_FOLDERS, folders)
                    addEntityArray(TBL_CONVERSATIONS, conversations)
                    addEntityArray(TBL_MESSAGES, messages.map { it.copy(read_at = 0) })
                    addEntityArray(TBL_DIARY, diaries)
                    cognition.groupBy { it.table }.forEach { (table, rows) ->
                        addEntityArray(table, rows.map { it.entity })
                    }
                    addEntityArray(TBL_SUMMARIES, summaries)
                    addEntityArray(TBL_TODOS, todoItems)
                    addEntityArray(TBL_MODEL_CONFIGS, modelConfigs)
                    addEntityArray(TBL_WORKFLOWS, workflows)
                    addEntityArray(TBL_WORKFLOW_NODES, workflowNodes)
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
                    tombstones.forEach { ts ->
                        add(JsonObject().apply {
                            addProperty("tbl", ts.tbl)
                            addProperty("id", ts.id)
                            addProperty("deletedAt", ts.deletedAt)
                        })
                    }
                    derivedWorkflowTombstones.forEach { ts ->
                        add(JsonObject().apply {
                            addProperty("tbl", ts.tbl)
                            addProperty("id", ts.id)
                            addProperty("deletedAt", ts.deletedAt)
                        })
                    }
                })
            }

            // ── 2. 推送并拉取 ──
            val response = api.sync(config.baseUrl, config.token, payload)

            // ── 2.5 上传资产二进制 ──
            // 元数据行已随上面的 JSON 落库；分片失败会抛出异常，本轮不推进任何水位线，
            // 下一轮从 missing 分片处继续（内容哈希即 uploadId），不会把半张图标记为已同步。
            if (workflowsOn && workflowAssetPushes.isNotEmpty()) {
                uploadWorkflowAssets(config, workflowAssetPushes)
            }

            // ── 3. 应用远端变更（按外键安全顺序，且只处理已开启的类别）──
            var pulled = 0
            var deleted = 0
            var maxNotes = wmNotes
            var maxModels = wmModels
            var maxTokens = wmTokens
            // 远端资产二进制等墓碑也应用完再拉取，避免为同一轮已被删除的工作流白下载
            val assetDownloads = mutableListOf<AssetDownload>()

            // 本地本轮推送的记录时间戳计入各自水位线
            if (notesOn) {
                maxNotes = maxOf(
                    maxNotes,
                    maxOfEntities(
                        subjects.maxOfOrNull { it.updatedAt },
                        fragments.maxOfOrNull { it.updatedAt },
                        pages.maxOfOrNull { it.updatedAt },
                        folders.maxOfOrNull { it.updatedAt },
                        diaries.maxOfOrNull { it.updatedAt },
                        summaries.maxOfOrNull { it.updatedAt },
                        todoItems.maxOfOrNull { it.updatedAt },
                        noteTombstones.maxOfOrNull { it.deletedAt }
                    )
                )
            }
            if (chatOn) {
                maxChat = maxOf(
                    maxChat,
                    maxOfEntities(
                        conversations.maxOfOrNull { it.updated_at },
                        messages.maxOfOrNull { it.updatedAt },
                        chatTombstones.maxOfOrNull { it.deletedAt }
                    )
                )
            }
            if (workflowsOn) {
                maxWorkflows = maxOf(
                    maxWorkflows,
                    maxOfEntities(
                        workflows.maxOfOrNull { it.updatedAt },
                        workflowNodes.maxOfOrNull { it.updatedAt },
                        workflowAssets.maxOfOrNull { it.updatedAt },
                        tombstones.filter { it.tbl in WORKFLOW_TABLES }.maxOfOrNull { it.deletedAt },
                        derivedWorkflowTombstones.maxOfOrNull { it.deletedAt }
                    )
                )
            }
            if (config.syncModels) {
                maxModels = maxOf(
                    maxModels,
                    maxOfEntities(
                        modelConfigs.maxOfOrNull { it.updatedAt },
                        modelTombstones.maxOfOrNull { it.deletedAt }
                    )
                )
            }
            if (pushTokens) {
                maxTokens = maxOf(maxTokens, tokens.updatedAt)
            }

            val changes = response.getAsJsonObject("changes") ?: JsonObject()
            // 远端记录的时间戳也必须计入水位线，否则下一轮会把这些刚拉下来的数据再推回去（回声）
            if (notesOn) {
                maxNotes = maxOf(maxNotes, maxUpdatedAtFor(changes, NOTES_TABLES),
                    cognition.maxOfOrNull { it.updatedAt } ?: 0L)
                pulled += applyFolders(changes)
                pulled += applySubjects(changes)
                pulled += applyDiaries(changes)
                pulled += agentRows.apply(changes)
                pulled += applyFragments(changes)
                pulled += applyPages(changes)
                pulled += applySummaries(changes)
                pulled += applyTodoItems(changes)
            }
            if (chatOn) {
                maxChat = maxOf(maxChat, maxUpdatedAtFor(changes, CHAT_TABLES))
                pulled += applyConversations(changes)
                pulled += applyMessages(changes)
            }
            if (workflowsOn) {
                maxWorkflows = maxOf(maxWorkflows, maxUpdatedAtFor(changes, WORKFLOW_TABLES))
                // 工作流先于节点/资产落库，避免节点指向不存在的工作流
                pulled += applyWorkflows(changes)
                pulled += applyWorkflowNodes(changes)
                pulled += applyWorkflowAssets(changes, downloads = assetDownloads)
            }
            if (config.syncModels) {
                maxModels = maxOf(maxModels, maxUpdatedAtFor(changes, MODEL_TABLES))
                pulled += applyModelConfigs(changes)
            }
            if (config.syncTokens) {
                maxTokens = maxOf(maxTokens, maxUpdatedAtFor(changes, TOKEN_TABLES))
                pulled += applyAppSettings(changes)
            }

            val remoteTombstones = response.getAsJsonArray("tombstones") ?: JsonArray()
            for (element in remoteTombstones) {
                val ts = element.asJsonObject
                val tbl = ts.get("tbl")?.asString ?: continue
                val id = ts.get("id")?.asString ?: continue
                val deletedAt = ts.get("deletedAt")?.asLong ?: continue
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
            if (notesOn) configStore.agentMigrated = true
            configStore.watermarkNotes = maxNotes
            configStore.watermarkModels = maxModels
            configStore.watermarkTokens = maxTokens
            configStore.watermarkWorkflows = maxWorkflows
            configStore.watermarkChat = maxChat
            if (workflowsOn) rememberWorkflowState()
            configStore.lastSyncAt = System.currentTimeMillis()
            // 清理 30 天前的墓碑（此时所有在线设备早已收到）
            tombstoneDao.deleteOlderThan(System.currentTimeMillis() - TOMBSTONE_RETENTION_MS)
            // 信息岛：远端可能带来新的待办提醒，同步落库后重排本机闹钟
            if (notesOn) reminderScheduler.refreshAll()

            val pushed = cognition.size + subjects.size + fragments.size + pages.size + folders.size +
                conversations.size + messages.size + diaries.size + summaries.size + todoItems.size +
                modelConfigs.size + workflows.size + workflowNodes.size + workflowAssets.size +
                tombstones.size + derivedWorkflowTombstones.size + if (pushTokens) 1 else 0
            return SyncResult.Success(
                pushed = pushed,
                pulled = pulled,
                deleted = deleted,
                agent = response.getAsJsonObject("agent"),
                serverSchemaVersion = serverInfo.schemaVersion
            )
        } catch (e: SyncApiException) {
            // 服务端兜底拦截：本端版本高于服务端（理论上已被前置检查挡住，这里覆盖竞态）
            if (e.statusCode == 409) {
                val serverVersion = e.serverSchemaVersion ?: SyncProtocol.LEGACY_SCHEMA_VERSION
                Log.w(TAG, "sync refused by server: server v$serverVersion < client v${SyncProtocol.SCHEMA_VERSION}")
                return SyncResult.ServerOutdated(serverVersion)
            }
            Log.w(TAG, "sync failed: ${e.message}")
            return SyncResult.Error(e.message ?: e.javaClass.simpleName)
        } catch (e: Exception) {
            Log.w(TAG, "sync failed: ${e.message}")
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

    /** 取多个时间戳中的最大值，null 视为不参与比较。 */
    private fun maxOfEntities(vararg values: Long?): Long =
        values.filterNotNull().maxOrNull() ?: 0L

    private fun entityRows(changes: JsonObject, tbl: String): List<JsonObject> =
        changes.getAsJsonArray(tbl)?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
            ?: emptyList()

    private suspend fun applyFolders(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_FOLDERS)) {
            runCatching {
                val entity = gson.fromJson(json, FolderEntity::class.java)
                if (onlyIfNewer && (folderDao.getFolderById(entity.id)?.updatedAt ?: -1L) >= entity.updatedAt) {
                    return@runCatching
                }
                folderDao.insert(entity)
                count++
            }
        }
        return count
    }

    private suspend fun applySubjects(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_SUBJECTS)) {
            runCatching {
                val entity = gson.fromJson(json, SubjectEntity::class.java)
                if (onlyIfNewer && (subjectDao.getSubjectById(entity.id)?.updatedAt ?: -1L) >= entity.updatedAt) {
                    return@runCatching
                }
                subjectDao.insert(normalizeSubjectEntity(entity))
                count++
            }
        }
        return count
    }

    /**
     * 兼容旧版本客户端同步上来的实体：Gson 不执行 Kotlin 默认参数，
     * 缺失的待办字段会变成 null / 0，这里补齐默认值。
     */
    @Suppress("SENSELESS_COMPARISON")
    private fun normalizeSubjectEntity(entity: SubjectEntity): SubjectEntity = entity.copy(
        todoRepeatType = entity.todoRepeatType ?: "ONCE",
        todoRepeatDays = entity.todoRepeatDays ?: "",
        todoIntervalDays = if (entity.todoIntervalDays >= 1) entity.todoIntervalDays else 2
    )

    private suspend fun applyConversations(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_CONVERSATIONS)) {
            runCatching {
                val entity = gson.fromJson(json, HomeConversationEntity::class.java)
                val local = homeChatDao.getConversationById(entity.id)
                if (onlyIfNewer && local != null && local.updated_at >= entity.updated_at) {
                    return@runCatching
                }
                // REPLACE 会先删行触发 CASCADE 清掉本地消息，故存在时走纯 UPDATE
                val updated = homeChatDao.updateConversationFull(
                    entity.id, entity.title, entity.created_at, entity.updated_at,
                    // 旧客户端 payload 没有 active_leaf_id，Gson 补不出 Kotlin 默认值。把它覆盖成本地 leaf
                    // 会让下一条后台消息写成新根，整段历史从活动路径上消失（界面与导出都只剩后半截）。
                    entity.active_leaf_id ?: local?.active_leaf_id
                )
                if (updated == 0) homeChatDao.insertConversation(entity)
                count++
            }
        }
        return count
    }

    private suspend fun applyMessages(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_MESSAGES)) {
            runCatching {
                val entity = gson.fromJson(json, HomeMessageEntity::class.java)
                // Gson 不执行 Kotlin 默认构造：旧客户端 payload 缺少新增字符串字段时会留下 null。
                @Suppress("SENSELESS_COMPARISON")
                val normalized = entity.copy(
                    proactive_type = entity.proactive_type ?: "",
                    proactive_level = entity.proactive_level ?: "",
                    read_at = 0
                )
                val localById = homeChatDao.getMessageById(normalized.id)
                val local = localById ?: normalized.event_key
                    ?.takeIf { it.isNotBlank() }
                    ?.let { homeChatDao.getMessageByEventKey(it) }
                if (onlyIfNewer && (local?.updatedAt ?: -1L) >= normalized.updatedAt) {
                    return@runCatching
                }
                // 外键约束：会话不存在（如已被删除）时跳过，避免崩溃
                if (homeChatDao.getConversationById(normalized.conversation_id) == null) return@runCatching
                // read_at 是设备级状态，不随云端覆盖；同一事件跨设备 id 不同时保留本地主键，
                // 避免 REPLACE 删除旧消息、丢失已读状态或让会话叶子指向不存在的消息。
                val merged = if (local != null) {
                    normalized.copy(
                        id = local.id,
                        read_at = local.read_at,
                        // 同理：旧 payload 缺 parent_id 时不能把本地已有的父链抹成 null，
                        // 否则这条消息变成新根，它之前的整段历史就从活动路径上消失了。
                        parent_id = normalized.parent_id ?: local.parent_id
                    )
                } else {
                    normalized
                }
                homeChatDao.insertMessage(merged)
                count++
            }
        }
        return count
    }

    private suspend fun applyDiaries(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_DIARY)) {
            runCatching {
                val entity = gson.fromJson(json, com.lingji.app.data.db.entities.DiaryEntity::class.java)
                if (onlyIfNewer && (diaryDao.getById(entity.id)?.updatedAt ?: -1L) >= entity.updatedAt) {
                    return@runCatching
                }
                diaryDao.upsert(entity)
                count++
            }
        }
        return count
    }

    private suspend fun applyFragments(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_FRAGMENTS)) {
            runCatching {
                val entity = gson.fromJson(json, FragmentEntity::class.java)
                if (onlyIfNewer && (fragmentDao.getById(entity.id)?.updatedAt ?: -1L) >= entity.updatedAt) {
                    return@runCatching
                }
                fragmentDao.insert(entity)
                count++
            }
        }
        return count
    }

    private suspend fun applyPages(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_PAGES)) {
            runCatching {
                val entity = gson.fromJson(json, NotebookPageEntity::class.java)
                // indexedAt 是本机索引状态，不随同步覆盖
                val local = pageDao.getById(entity.id)
                if (onlyIfNewer && local != null && local.updatedAt >= entity.updatedAt) {
                    return@runCatching
                }
                pageDao.insert(if (local != null) entity.copy(indexedAt = local.indexedAt) else entity)
                count++
            }
        }
        return count
    }

    private suspend fun applySummaries(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_SUMMARIES)) {
            runCatching {
                val entity = gson.fromJson(json, SubjectSummaryEntity::class.java)
                if (onlyIfNewer && (summaryDao.getBySubjectId(entity.subjectId)?.updatedAt ?: -1L) >= entity.updatedAt) {
                    return@runCatching
                }
                summaryDao.upsert(entity)
                count++
            }
        }
        return count
    }

    private suspend fun applyTodoItems(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_TODOS)) {
            runCatching {
                val entity = gson.fromJson(json, TodoItemEntity::class.java)
                if (onlyIfNewer && (todoItemDao.getByIdOnce(entity.id)?.updatedAt ?: -1L) >= entity.updatedAt) {
                    return@runCatching
                }
                todoItemDao.insert(entity)
                count++
            }
        }
        return count
    }

    private suspend fun applyModelConfigs(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_MODEL_CONFIGS)) {
            runCatching {
                val entity = gson.fromJson(json, ModelConfigEntity::class.java)
                if (onlyIfNewer && (modelConfigDao.getById(entity.id)?.updatedAt ?: -1L) >= entity.updatedAt) {
                    return@runCatching
                }
                modelConfigDao.upsert(entity)
                count++
            }
        }
        return count
    }

    /**
     * 应用远端「更新源令牌」（单行 app_settings#singleton）。
     * LWW 判定在 [UpdateChecker.applyRemoteTokens] 内完成，本机更新的修改不会被覆盖。
     */    private suspend fun applyWorkflows(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_WORKFLOWS)) {
            runCatching {
                val entity = gson.fromJson(json, AgentWorkflowEntity::class.java)
                if (entity.id.isBlank()) return@runCatching
                val local = workflowDao.getByIdOnce(entity.id)
                if (onlyIfNewer && (local?.updatedAt ?: -1L) >= entity.updatedAt) return@runCatching
                workflowDao.insert(normalizedWorkflow(entity))
                count++
            }
        }
        return count
    }

    /** Gson 不执行 Kotlin 默认值：旧/异常载荷缺失字符串字段时补空串，避免落库后崩溃。 */
    @Suppress("USELESS_ELVIS")
    private fun normalizedWorkflow(entity: AgentWorkflowEntity): AgentWorkflowEntity = entity.copy(
        name = entity.name ?: "",
        description = entity.description ?: "",
        createdAt = if (entity.createdAt > 0) entity.createdAt else entity.updatedAt
    )

    private suspend fun applyWorkflowNodes(changes: JsonObject, onlyIfNewer: Boolean = false): Int {
        var count = 0
        for (json in entityRows(changes, TBL_WORKFLOW_NODES)) {
            runCatching {
                val entity = gson.fromJson(json, WorkflowNodeEntity::class.java)
                if (entity.id.isBlank() || entity.workflowId.isBlank()) return@runCatching
                // 工作流本体不存在：可能是删除墓碑先到，跳过避免孤儿节点
                if (workflowDao.getByIdOnce(entity.workflowId) == null) return@runCatching
                val local = workflowDao.getNodeByIdOnce(entity.id)
                if (onlyIfNewer && (local?.updatedAt ?: -1L) >= entity.updatedAt) return@runCatching
                workflowDao.insertNode(normalizedNode(entity))
                count++
            }
        }
        return count
    }

    @Suppress("USELESS_ELVIS")
    private fun normalizedNode(entity: WorkflowNodeEntity): WorkflowNodeEntity = entity.copy(
        name = entity.name ?: "",
        markdown = entity.markdown ?: "",
        createdAt = if (entity.createdAt > 0) entity.createdAt else entity.updatedAt
    )

    /**
     * 应用远端资产元数据。
     *
     * - v6 行（带 sha256，无 base64）：登记到 [downloads]，等 JSON 全部落库后分片下载，
     *   校验整张哈希一致才原子替换本地文件；分片下载失败会让整轮同步失败、水位线不推进。
     * - v5 旧行（带 base64）：保留原路径，直接解码落盘，老数据与旧客户端仍可用。
     * 本地 mtime 已经 >= 远端 updatedAt 时视为已有同版本，跳过（防回声）。
     */
    private suspend fun applyWorkflowAssets(
        changes: JsonObject,
        onlyIfNewer: Boolean = false,
        downloads: MutableList<AssetDownload>? = null
    ): Int {
        var count = 0
        for (json in entityRows(changes, TBL_WORKFLOW_ASSETS)) {
            runCatching {
                val updatedAt = json.get("updatedAt")?.takeIf { it.isJsonPrimitive }?.asLong
                    ?: return@runCatching
                val key = json.get("id")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: return@runCatching
                val (workflowId, name) = WorkflowAssetSync.splitKey(key) ?: return@runCatching
                if (workflowDao.getByIdOnce(workflowId) == null) return@runCatching
                val local = workflowAssetFiles.updatedAt(workflowId, name)
                if (local != null && local >= updatedAt) return@runCatching

                val sha = json.get("sha256")?.takeIf { it.isJsonPrimitive }?.asString
                if (!sha.isNullOrBlank()) {
                    // v6：二进制走分片通道。size 由元数据行给出；缺失时无法分段，按 0 跳过。
                    val size = json.get("size")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                    if (size > 0 && downloads != null) {
                        downloads += AssetDownload(workflowId, name, sha, updatedAt, size)
                        count++
                    }
                    return@runCatching
                }

                // v5 旧格式：base64 内嵌。旧客户端写入的资产不超过 16 MB，
                // 新客户端仍能读取；超过服务端 JSON 体积上限的数据本来也无法存在。
                val encoded = json.get("base64")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: return@runCatching
                val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
                    ?: return@runCatching
                if (workflowAssetFiles.put(workflowId, name, bytes, updatedAt)) count++
            }
        }
        return count
    }

    private fun applyAppSettings(changes: JsonObject, force: Boolean = false): Int {
        for (obj in entityRows(changes, TBL_APP_SETTINGS)) {
            val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            if (id != APP_SETTINGS_ID) continue
            val updatedAt = obj.get("updatedAt")?.takeIf { it.isJsonPrimitive }?.asLong
                ?: continue
            val github = obj.get("githubToken")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val gitee = obj.get("giteeToken")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (updateChecker.applyRemoteTokens(github, gitee, updatedAt, force)) return 1
        }
        return 0
    }

    private suspend fun applyTombstone(
        tbl: String,
        id: String,
        deletedAt: Long,
        onlyIfNewer: Boolean = false
    ): Boolean = runCatching {
        // 合并恢复时，本机更新过的记录不应被云端旧墓碑删掉
        if (onlyIfNewer && (localUpdatedAt(tbl, id) ?: -1L) >= deletedAt) return@runCatching false
        when (tbl) {
            TBL_SUBJECTS -> {
                // 信息岛：远端删除待办笔记时一并取消本机闹钟
                todoItemDao.getTodoItemsBySubjectOnce(id).forEach {
                    reminderScheduler.cancelItem(it.id)
                }
                reminderScheduler.cancelSubject(id)
                subjectDao.deleteById(id)
            }
            TBL_FRAGMENTS -> fragmentDao.deleteById(id)
            TBL_PAGES -> pageDao.deleteById(id)
            TBL_FOLDERS -> folderDao.deleteById(id)
            TBL_CONVERSATIONS -> homeChatDao.deleteConversation(id) // FK 级联删消息
            TBL_MESSAGES -> homeChatDao.deleteMessageById(id)
            TBL_DIARY -> diaryDao.deleteById(id)
            in AgentSyncRows.TABLES -> {
                if ((agentRows.updatedAt(tbl, id) ?: -1) > deletedAt) return@runCatching false
                agentRows.delete(tbl, id)
            }
            TBL_SUMMARIES -> summaryDao.deleteBySubjectId(id)
            TBL_TODOS -> {
                todoItemDao.deleteById(id)
                reminderScheduler.cancelItem(id)
            }
            TBL_MODEL_CONFIGS -> {
                modelConfigDao.deleteById(id)
                settingsDao.clearModelReference(id)
            }
            TBL_WORKFLOWS -> {
                // 工作流删除时节点与图片资产一并清理（本地与远端同规则）
                workflowDao.deleteNodesByWorkflow(id)
                workflowDao.deleteById(id)
                workflowAssetFiles.deleteWorkflow(id)
            }
            TBL_WORKFLOW_NODES -> workflowDao.deleteNodeById(id)
            TBL_WORKFLOW_ASSETS -> {
                val (workflowId, name) = WorkflowAssetSync.splitKey(id) ?: return@runCatching false
                workflowAssetFiles.delete(workflowId, name)
            }
            else -> return false
        }
        true
    }.getOrDefault(false)

    private fun JsonObject.addEntityArray(name: String, entities: List<Any>) {
        if (entities.isEmpty()) return
        add(name, JsonArray().apply { entities.forEach { add(gson.toJsonTree(it)) } })
    }

    /**
     * 工作流资产以独立实体行同步元数据（id / size / sha256 / storage=chunked），
     * 二进制另走分片接口；不再把整张图 base64 塞进 JSON。
     */
    private fun JsonObject.addWorkflowAssetArray(pushes: List<AssetPush>) {
        if (pushes.isEmpty()) return
        val array = JsonArray()
        pushes.forEach { array.add(assetJson(it)) }
        if (array.size() > 0) add(TBL_WORKFLOW_ASSETS, array)
    }

    /** 计算待上行资产的 sha256；空文件 / 读失败直接跳过（没有上传价值）。 */
    private fun buildAssetPushes(assets: List<WorkflowAssetSync.AssetFile>): List<AssetPush> =
        assets.mapNotNull { asset ->
            val file = workflowAssetFiles.file(asset.workflowId, asset.name)
                ?: return@mapNotNull null
            if (file.length() <= 0L) return@mapNotNull null
            val sha = WorkflowAssetSync.sha256(file) ?: return@mapNotNull null
            AssetPush(asset.copy(size = file.length()), sha)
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

    /**
     * 分片上传一组资产。
     *
     * 顺序执行而非并发：单资产 4 MB 分片已经足够快，顺序上传让服务端 SQLite 与磁盘
     * 保持单写者、避免多条 4 MB 请求同时占用内存；某一资产失败立即抛出，整轮不推进
     * 水位线，下一轮按 uploadId（内容哈希）只补缺失分片。
     */
    private suspend fun uploadWorkflowAssets(config: SyncConfig, pushes: List<AssetPush>) {
        for (push in pushes) {
            val file = workflowAssetFiles.file(push.asset.workflowId, push.asset.name)
                ?: continue
            val size = file.length()
            if (size <= 0L) continue
            var sha = push.sha256
            var attempt = 0
            while (true) {
                val plan = api.initAssetUpload(
                    config.baseUrl, config.token, push.asset.key, sha, size
                )
                for (index in plan.missing) {
                    val offset = index.toLong() * plan.chunkSize
                    val length = minOf(plan.chunkSize.toLong(), size - offset).toInt()
                    if (length <= 0) continue
                    api.uploadAssetChunk(
                        config.baseUrl, config.token, plan.uploadId, index, file, offset, length
                    )
                }
                try {
                    api.completeAssetUpload(config.baseUrl, config.token, plan.uploadId)
                    break
                } catch (e: AssetIntegrityException) {
                    // 服务端整张哈希不符：本机文件可能在传输期间被改写。
                    // 重算一次哈希后整张重传（暂存已被服务端清空）；仍不一致则放弃本轮。
                    attempt++
                    val fresh = WorkflowAssetSync.sha256(file)
                    if (attempt >= 2 || fresh == null || fresh == sha) throw e
                    Log.w(TAG, "asset ${push.asset.key} hash mismatch, retransmitting")
                    sha = fresh
                }
            }
        }
    }

    /**
     * 分片下载缺失 / 过旧的资产：先写 cache 临时文件并校验整张 sha256，
     * 通过后才替换 `<filesDir>/workflows/...` 下的正式文件。失败时不落正式文件。
     */
    private suspend fun downloadWorkflowAssets(
        config: SyncConfig,
        downloads: List<AssetDownload>
    ) {
        for (item in downloads.distinctBy { it.key }) {
            if (workflowDao.getByIdOnce(item.workflowId) == null) continue
            val local = workflowAssetFiles.updatedAt(item.workflowId, item.name)
            if (local != null && local >= item.updatedAt) continue
            val tmp = File.createTempFile("lingji-asset-", ".part", context.cacheDir)
            try {
                api.downloadAsset(
                    config.baseUrl, config.token, item.key, item.sha256, item.size, tmp
                )
                if (!workflowAssetFiles.putFromFile(
                        item.workflowId, item.name, tmp, item.updatedAt
                    )
                ) {
                    throw IllegalStateException("写入资产失败：${item.key}")
                }
            } finally {
                tmp.delete()
            }
        }
    }

    /**
     * 与本机上次成功同步的快照做差集，得出被删除的工作流 / 节点 / 资产。
     * 删除入口（UI、agent 工具、编辑保存）无需逐个埋点；首次同步时快照为空，不会误删。
     */
    private fun deriveWorkflowDeletions(
        workflows: List<AgentWorkflowEntity>,
        nodes: List<WorkflowNodeEntity>,
        assets: List<WorkflowAssetSync.AssetFile>
    ): List<SyncTombstoneEntity> {
        val now = System.currentTimeMillis()
        val workflowIds = workflows.map { it.id }.toSet()
        val nodeIds = nodes.map { it.id }.toSet()
        val assetKeys = assets.map { it.key }.toSet()
        val removed = mutableListOf<SyncTombstoneEntity>()
        configStore.knownWorkflowIds.filterNot { it in workflowIds }
            .forEach { removed += SyncTombstoneEntity(TBL_WORKFLOWS, it, now) }
        configStore.knownWorkflowNodeIds.filterNot { it in nodeIds }
            .forEach { removed += SyncTombstoneEntity(TBL_WORKFLOW_NODES, it, now) }
        configStore.knownWorkflowAssetKeys.filterNot { it in assetKeys }
            .forEach { removed += SyncTombstoneEntity(TBL_WORKFLOW_ASSETS, it, now) }
        return removed
    }

    /** 成功同步后记录当前工作流 / 节点 / 资产 id，作为下一轮删除推导的基线。 */
    private suspend fun rememberWorkflowState() {
        val workflows = workflowDao.getAllOnce()
        configStore.knownWorkflowIds = workflows.map { it.id }.toSet()
        configStore.knownWorkflowNodeIds = workflows
            .flatMap { workflowDao.getNodesOnce(it.id) }
            .map { it.id }
            .toSet()
        configStore.knownWorkflowAssetKeys = workflowAssetFiles
            .listAll(workflows.map { it.id })
            .map { it.key }
            .toSet()
    }

    // ── 覆盖云端 / 从云端恢复的辅助逻辑 ──

    /** 记录一条可推送的本机实体，用于「合并本地」时与云端快照做逐条比较。 */
    private data class SyncRow(
        val tbl: String,
        val id: String,
        val updatedAt: Long,
        val entity: Any
    )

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

    /**
     * 覆盖本地前清空本机启用的同步数据。
     * 云端快照中不存在的模型配置会被删除，因此其引用也要一并清理。
     */
    private suspend fun wipeLocalData(config: SyncConfig, cloudChanges: JsonObject) {
        if (config.syncNotes) {
            diaryDao.deleteAll()
            agentRows.clear()
            fragmentDao.deleteAll()
            pageDao.deleteAll()
            summaryDao.deleteAll()
            todoItemDao.deleteAll()
            subjectDao.deleteAll()
            folderDao.deleteAll()
            tombstoneDao.deleteByTables(NOTES_TABLES.toList())
        }
        if (config.syncChat) {
            // 先删消息再删会话，避免外键级联顺序依赖
            homeChatDao.deleteAllMessages()
            homeChatDao.deleteAllConversations()
            tombstoneDao.deleteByTables(CHAT_TABLES.toList())
        }
        if (config.syncWorkflows) {
            // 工作流连同节点、图片资产一并清空
            workflowDao.getAllOnce().forEach { workflow ->
                workflowDao.deleteNodesByWorkflow(workflow.id)
                workflowDao.deleteById(workflow.id)
                workflowAssetFiles.deleteWorkflow(workflow.id)
            }
            tombstoneDao.deleteByTables(WORKFLOW_TABLES.toList())
            configStore.clearKnownWorkflowState()
        }
        if (config.syncModels) {
            val cloudModelIds = entityRows(cloudChanges, TBL_MODEL_CONFIGS)
                .mapNotNull { it.get("id")?.takeIf { id -> id.isJsonPrimitive }?.asString }
                .toSet()
            val localModelIds = modelConfigDao.getModelConfigsOnce().map { it.id }
            modelConfigDao.deleteAll()
            localModelIds.filterNot { it in cloudModelIds }.forEach {
                settingsDao.clearModelReference(it)
            }
            tombstoneDao.deleteByTables(listOf(TBL_MODEL_CONFIGS))
        }
    }

    /** 收集本机全部可同步实体（不做水位线过滤），供合并恢复的补推使用。 */
    private suspend fun collectLocalRows(config: SyncConfig): List<SyncRow> {
        val rows = mutableListOf<SyncRow>()
        if (config.syncNotes) {
            subjectDao.getAllOnce().forEach { rows += SyncRow(TBL_SUBJECTS, it.id, it.updatedAt, it) }
            fragmentDao.getAllOnce().forEach { rows += SyncRow(TBL_FRAGMENTS, it.id, it.updatedAt, it) }
            pageDao.getAllOnce().forEach { rows += SyncRow(TBL_PAGES, it.id, it.updatedAt, it) }
            folderDao.getAllOnce().forEach { rows += SyncRow(TBL_FOLDERS, it.id, it.updatedAt, it) }
            agentRows.rows(-1).forEach { rows += SyncRow(it.table, it.id, it.updatedAt, it.entity) }
            diaryDao.getAllOnce().forEach {
                rows += SyncRow(TBL_DIARY, it.id, it.updatedAt, it)
            }
            summaryDao.getAll().forEach {
                rows += SyncRow(TBL_SUMMARIES, it.subjectId, it.updatedAt, it)
            }
            todoItemDao.getAllOnce().forEach { rows += SyncRow(TBL_TODOS, it.id, it.updatedAt, it) }
        }
        if (config.syncChat) {
            homeChatDao.getConversationsOnce().forEach {
                rows += SyncRow(TBL_CONVERSATIONS, it.id, it.updated_at, it)
            }
            homeChatDao.getAllMessagesOnce().forEach {
                rows += SyncRow(TBL_MESSAGES, it.id, it.updatedAt, it.copy(read_at = 0))
            }
        }
        if (config.syncWorkflows) {
            workflowDao.getAllOnce().forEach { workflow ->
                rows += SyncRow(TBL_WORKFLOWS, workflow.id, workflow.updatedAt, workflow)
                workflowDao.getNodesOnce(workflow.id).forEach { node ->
                    rows += SyncRow(TBL_WORKFLOW_NODES, node.id, node.updatedAt, node)
                }
                workflowAssetFiles.list(workflow.id).forEach { asset ->
                    buildAssetPushes(listOf(asset)).firstOrNull()?.let {
                        rows += SyncRow(TBL_WORKFLOW_ASSETS, asset.key, asset.updatedAt, assetJson(it))
                    }
                }
            }
        }
        if (config.syncModels) {
            modelConfigDao.getModelConfigsOnce().forEach {
                rows += SyncRow(TBL_MODEL_CONFIGS, it.id, it.updatedAt, it)
            }
        }
        return rows
    }

    /** 本机独有的、或比云端更新的记录（合并恢复补推用）。 */
    private fun buildPendingChanges(remote: JsonObject, rows: List<SyncRow>): JsonObject {
        val out = JsonObject()
        val remoteVersions = HashMap<String, Map<String, Long>>()
        for (row in rows) {
            val versions = remoteVersions.getOrPut(row.tbl) { remoteVersionMap(remote, row.tbl) }
            val remoteUpdatedAt = versions[row.id]
            if (remoteUpdatedAt != null && remoteUpdatedAt >= row.updatedAt) continue
            val array = out.getAsJsonArray(row.tbl) ?: JsonArray().also { out.add(row.tbl, it) }
            array.add(gson.toJsonTree(row.entity))
        }
        return out
    }

    private fun remoteVersionMap(changes: JsonObject, tbl: String): Map<String, Long> {
        val idField = when (tbl) {
            TBL_SUMMARIES -> "subjectId"
            AgentSyncRows.HABIT -> "key"
            else -> "id"
        }
        val result = HashMap<String, Long>()
        for (json in entityRows(changes, tbl)) {
            val id = json.get(idField)?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            val ts = json.get("updatedAt")?.takeIf { it.isJsonPrimitive }?.asLong
                ?: json.get("updated_at")?.takeIf { it.isJsonPrimitive }?.asLong
                ?: 0L
            result[id] = ts
        }
        return result
    }

    /** 合并恢复时把本地待推送的墓碑一起带上，避免云端已删除的数据被本机旧数据复活。 */
    private suspend fun buildLocalTombstones(config: SyncConfig): JsonArray {
        val out = JsonArray()
        for (ts in tombstoneDao.getSince(-1)) {
            if (!isCategoryOn(ts.tbl, config)) continue
            out.add(JsonObject().apply {
                addProperty("tbl", ts.tbl)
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

    /** 本机指定实体的更新时间；不存在时返回 null。 */
    private suspend fun localUpdatedAt(tbl: String, id: String): Long? = when (tbl) {
        TBL_SUBJECTS -> subjectDao.getSubjectById(id)?.updatedAt
        TBL_FRAGMENTS -> fragmentDao.getById(id)?.updatedAt
        TBL_PAGES -> pageDao.getById(id)?.updatedAt
        TBL_FOLDERS -> folderDao.getFolderById(id)?.updatedAt
        TBL_CONVERSATIONS -> homeChatDao.getConversationById(id)?.updated_at
        TBL_MESSAGES -> homeChatDao.getMessageById(id)?.updatedAt
        TBL_DIARY -> diaryDao.getById(id)?.updatedAt
        in AgentSyncRows.TABLES -> agentRows.updatedAt(tbl, id)
        TBL_SUMMARIES -> summaryDao.getBySubjectId(id)?.updatedAt
        TBL_TODOS -> todoItemDao.getByIdOnce(id)?.updatedAt
        TBL_MODEL_CONFIGS -> modelConfigDao.getById(id)?.updatedAt
        TBL_WORKFLOWS -> workflowDao.getByIdOnce(id)?.updatedAt
        TBL_WORKFLOW_NODES -> workflowDao.getNodeByIdOnce(id)?.updatedAt
        TBL_WORKFLOW_ASSETS -> WorkflowAssetSync.splitKey(id)
            ?.let { (workflowId, name) -> workflowAssetFiles.updatedAt(workflowId, name) }
        else -> null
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

        /** 工作流图片资产：非 Room 表，按「工作流目录里的文件」生成实体行。 */
        const val TBL_WORKFLOW_ASSETS = "workflow_assets"

        /** 更新源令牌：不落在 Room 里，只作为同步载荷中的一条单行记录。 */
        const val TBL_APP_SETTINGS = "app_settings"
        const val APP_SETTINGS_ID = "singleton"

        /** 笔记类表集合（不含 lingent 对话）：用于按类别汇总水位线与最大时间戳。 */
        private val NOTES_TABLES = AgentSyncRows.TABLES + setOf(
            TBL_SUBJECTS, TBL_FRAGMENTS, TBL_PAGES, TBL_FOLDERS,
            TBL_DIARY, TBL_SUMMARIES, TBL_TODOS
        )

        /** lingent 对话记录：会话与消息，随「对话记录」开关独立同步。 */
        private val CHAT_TABLES = setOf(TBL_CONVERSATIONS, TBL_MESSAGES)

        private val MODEL_TABLES = setOf(TBL_MODEL_CONFIGS)
        private val TOKEN_TABLES = setOf(TBL_APP_SETTINGS)
        private val WORKFLOW_TABLES = setOf(TBL_WORKFLOWS, TBL_WORKFLOW_NODES, TBL_WORKFLOW_ASSETS)
    }
}
