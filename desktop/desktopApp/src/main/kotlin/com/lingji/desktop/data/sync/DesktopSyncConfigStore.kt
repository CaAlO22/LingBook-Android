package com.lingji.desktop.data.sync

import com.lingji.core.sync.DeviceIdFormat
import com.lingji.core.sync.SyncConfig
import com.lingji.core.sync.SyncConfigStore
import com.lingji.desktop.data.db.LingjiDesktopDb

/**
 * 桌面端同步配置 / 游标存储：落在本地 SQLite 的 meta 表，重启后自动恢复。
 *
 * 水位线与 lastRev 分开保存：关闭某一类同步时它自己的水位线不推进，
 * 重新开启后可继续补传关闭期间产生的改动（语义与 Android SharedPreferences 版一致）。
 */
class DesktopSyncConfigStore(private val db: LingjiDesktopDb) : SyncConfigStore {

    init {
        db.write { c ->
            // v7 前的独立记忆库可能比笔记水位更早，首次升级同时重放远端与本地。
            c.createStatement().use { st ->
                if (st.executeUpdate("INSERT OR IGNORE INTO meta(key,value) VALUES('sync_agent_v7','1')") == 1) {
                    st.executeUpdate("UPDATE meta SET value='0' WHERE key IN ('sync_last_rev','sync_wm_notes')")
                }
            }
            val initialized = c.createStatement().use { st ->
                st.executeQuery("SELECT 1 FROM meta WHERE key = 'sync_models_local_storage_v1'").use { it.next() }
            }
            if (!initialized) c.createStatement().use { st ->
                // 旧版本可能开启模型同步但跳过落库，不能沿用已经越过模型记录的全局游标。
                st.executeUpdate("UPDATE meta SET value = '0' WHERE key = 'sync_last_rev' AND EXISTS (SELECT 1 FROM meta WHERE key = 'sync_models' AND value = '1')")
                st.executeUpdate("INSERT INTO meta(key, value) VALUES('sync_models_local_storage_v1', '1')")
            }
        }
    }

    override fun loadConfig(): SyncConfig = SyncConfig(
        syncNotes = meta("sync_notes") == "1",
        syncWorkflows = meta("sync_workflows") == "1",
        syncChat = meta("sync_chat") == "1",
        syncModels = meta("sync_models") == "1",
        syncTokens = meta("sync_tokens") == "1",
        host = meta("sync_host") ?: DEFAULT_HOST,
        port = meta("sync_port")?.toIntOrNull() ?: DEFAULT_PORT,
        token = meta("sync_token").orEmpty(),
    )

    fun saveConfig(config: SyncConfig) {
        // 关闭期间全局游标仍前进，重新开启时重放远端历史，按原有 LWW 合并。
        if ((config.syncModels && meta("sync_models") != "1") ||
            (config.syncNotes && meta("sync_notes") != "1") ||
            (config.syncChat && meta("sync_chat") != "1")) lastRev = 0L
        putMeta("sync_notes", if (config.syncNotes) "1" else "0")
        putMeta("sync_workflows", if (config.syncWorkflows) "1" else "0")
        putMeta("sync_chat", if (config.syncChat) "1" else "0")
        putMeta("sync_models", if (config.syncModels) "1" else "0")
        putMeta("sync_tokens", if (config.syncTokens) "1" else "0")
        putMeta("sync_host", config.host)
        putMeta("sync_port", config.port.toString())
        putMeta("sync_token", config.token)
    }

    /** 用户是否显式改过服务器地址；首次启动据此把默认目标对齐到内嵌服务。 */
    fun hasConfiguredServer(): Boolean = meta("sync_host") != null

    override var lastRev: Long
        get() = meta("sync_last_rev")?.toLongOrNull() ?: 0L
        set(value) = putMeta("sync_last_rev", value.toString())

    override var watermarkNotes: Long
        get() = meta("sync_wm_notes")?.toLongOrNull() ?: 0L
        set(value) = putMeta("sync_wm_notes", value.toString())

    override var watermarkModels: Long
        get() = meta("sync_wm_models")?.toLongOrNull() ?: 0L
        set(value) = putMeta("sync_wm_models", value.toString())

    override var watermarkWorkflows: Long
        get() = meta("sync_wm_workflows")?.toLongOrNull() ?: 0L
        set(value) = putMeta("sync_wm_workflows", value.toString())

    override var watermarkChat: Long
        // 首次开启对话同步时沿用笔记水位线（与 Android 版一致），避免补传全部历史
        get() = meta("sync_wm_chat")?.toLongOrNull() ?: watermarkNotes
        set(value) = putMeta("sync_wm_chat", value.toString())

    override var knownWorkflowIds: Set<String>
        get() = readIdSet("sync_known_workflows")
        set(value) = putIdSet("sync_known_workflows", value)

    override var knownWorkflowNodeIds: Set<String>
        get() = readIdSet("sync_known_workflow_nodes")
        set(value) = putIdSet("sync_known_workflow_nodes", value)

    override var knownWorkflowAssetKeys: Set<String>
        get() = readIdSet("sync_known_workflow_assets")
        set(value) = putIdSet("sync_known_workflow_assets", value)

    override var workflowBaselineDone: Boolean
        get() = meta("sync_workflow_baseline_done") == "1"
        set(value) = putMeta("sync_workflow_baseline_done", if (value) "1" else "0")

    override fun clearKnownWorkflowState() {
        putMeta("sync_known_workflows", "")
        putMeta("sync_known_workflow_nodes", "")
        putMeta("sync_known_workflow_assets", "")
    }

    private fun readIdSet(key: String): Set<String> =
        meta(key).orEmpty().split('\n').filter { it.isNotBlank() }.toSet()

    private fun putIdSet(key: String, value: Set<String>) = putMeta(key, value.joinToString("\n"))

    override var watermarkTokens: Long
        get() = meta("sync_wm_tokens")?.toLongOrNull() ?: 0L
        set(value) = putMeta("sync_wm_tokens", value.toString())

    override var lastSyncAt: Long
        get() = meta("sync_last_at")?.toLongOrNull() ?: 0L
        set(value) = putMeta("sync_last_at", value.toString())

    override var deviceId: String
        get() {
            meta("sync_device_id")?.takeIf { DeviceIdFormat.isValid(it) }?.let { return it }
            val generated = DeviceIdFormat.derive(
                "desktop|${System.getProperty("user.name").orEmpty()}|${System.getenv("COMPUTERNAME").orEmpty()}"
            )
            putMeta("sync_device_id", generated)
            return generated
        }
        set(value) {
            if (DeviceIdFormat.isValid(DeviceIdFormat.normalize(value))) {
                putMeta("sync_device_id", DeviceIdFormat.normalize(value))
            }
        }

    private fun meta(key: String): String? = db.read { c ->
        c.prepareStatement("SELECT value FROM meta WHERE key = ?").use { ps ->
            ps.setString(1, key)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun putMeta(key: String, value: String) {
        db.write { c ->
            c.prepareStatement(
                "INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value"
            ).use { ps ->
                ps.setString(1, key)
                ps.setString(2, value)
                ps.executeUpdate()
            }
        }
    }

    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 8765
    }
}
