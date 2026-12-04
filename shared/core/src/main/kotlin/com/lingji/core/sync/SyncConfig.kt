package com.lingji.core.sync

/** 云同步配置快照：笔记 / 工作流 / 对话记录 / 模型配置 / 访问令牌各自独立开关。 */
data class SyncConfig(
    val syncNotes: Boolean,
    /** 工作流（工作流 / 节点 / 图片资产）独立开关。 */
    val syncWorkflows: Boolean = false,
    /** lingent 对话记录（会话 / 消息）独立开关。 */
    val syncChat: Boolean = false,
    val syncModels: Boolean,
    val syncTokens: Boolean,
    val host: String,
    val port: Int,
    val token: String
) {
    val baseUrl: String get() = "http://$host:$port"
    val isValid: Boolean get() = host.isNotBlank() && port in 1..65535

    /** 任一类别开启即视为启用同步。 */
    val enabled: Boolean get() = syncNotes || syncWorkflows || syncChat || syncModels || syncTokens
}

/**
 * 同步配置与游标存储的抽象。
 *
 * Android 版落在 SharedPreferences，桌面版落在配置文件 / 首选项；core 只关心读写语义。
 * 三类内容的水位线各自独立：关闭某一类时，它既不推送也不应用远端变更，
 * 且自己的水位线不推进，重新开启后仍能补上关闭期间的本地改动。
 */
interface SyncConfigStore {
    fun loadConfig(): SyncConfig

    var lastRev: Long
    var watermarkNotes: Long
    var watermarkModels: Long
    var watermarkTokens: Long

    /** 工作流（工作流 / 节点 / 图片资产）的推送水位线。 */
    var watermarkWorkflows: Long
        get() = 0L
        set(_) {}

    /** lingent 对话记录（会话 / 消息）的推送水位线。 */
    var watermarkChat: Long
        get() = 0L
        set(_) {}

    var lastSyncAt: Long
    var deviceId: String

    // ── 工作流删除推导：与上次成功同步的快照做差集 ──
    // 工作流的删除入口分散在 UI 与 agent 工具中，逐处埋墓碑容易漏；
    // 默认空实现让只同步笔记的实现无需关心。
    var knownWorkflowIds: Set<String>
        get() = emptySet()
        set(_) {}
    var knownWorkflowNodeIds: Set<String>
        get() = emptySet()
        set(_) {}
    var knownWorkflowAssetKeys: Set<String>
        get() = emptySet()
        set(_) {}

    /**
     * 是否已做过一次「仅工作流」的全量基线拉取。
     *
     * 旧客户端（v4 及以前）不认识工作流表，却会推进全局 lastRev；
     * 不补基线的话，它们在线期间产生的工作流在升级后会被永久跳过。
     */
    var workflowBaselineDone: Boolean
        get() = false
        set(_) {}

    /** 覆盖本地数据后清空删除推导快照，避免把云端数据又当成「本机删除」推上去。 */
    fun clearKnownWorkflowState() {
        knownWorkflowIds = emptySet()
        knownWorkflowNodeIds = emptySet()
        knownWorkflowAssetKeys = emptySet()
    }
}

/** 内存实现：桌面侧最简落地 + 单元测试使用。 */
class InMemorySyncConfigStore(
    private var config: SyncConfig = SyncConfig(
        syncNotes = false,
        syncModels = false,
        syncTokens = false,
        host = "",
        port = 8765,
        token = ""
    ),
    override var deviceId: String = "LJ-TEST-0000-0000"
) : SyncConfigStore {

    override var lastRev: Long = 0L
    override var watermarkNotes: Long = 0L
    override var watermarkModels: Long = 0L
    override var watermarkTokens: Long = 0L
    override var watermarkWorkflows: Long = 0L
    override var watermarkChat: Long = 0L
    override var lastSyncAt: Long = 0L
    override var knownWorkflowIds: Set<String> = emptySet()
    override var knownWorkflowNodeIds: Set<String> = emptySet()
    override var knownWorkflowAssetKeys: Set<String> = emptySet()
    override var workflowBaselineDone: Boolean = false

    fun updateConfig(block: (SyncConfig) -> SyncConfig) {
        config = block(config)
    }

    override fun loadConfig(): SyncConfig = config
}
