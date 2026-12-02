package com.lingji.core.sync

/** 云同步配置快照：笔记 / 模型配置 / 访问令牌三类各自独立开关。 */
data class SyncConfig(
    val syncNotes: Boolean,
    val syncModels: Boolean,
    val syncTokens: Boolean,
    val host: String,
    val port: Int,
    val token: String
) {
    val baseUrl: String get() = "http://$host:$port"
    val isValid: Boolean get() = host.isNotBlank() && port in 1..65535

    /** 任一类别开启即视为启用同步。 */
    val enabled: Boolean get() = syncNotes || syncModels || syncTokens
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
    var lastSyncAt: Long
    var deviceId: String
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
    override var lastSyncAt: Long = 0L

    fun updateConfig(block: (SyncConfig) -> SyncConfig) {
        config = block(config)
    }

    override fun loadConfig(): SyncConfig = config
}
