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

    override fun loadConfig(): SyncConfig = SyncConfig(
        syncNotes = meta("sync_notes") == "1",
        syncModels = meta("sync_models") == "1",
        syncTokens = meta("sync_tokens") == "1",
        host = meta("sync_host") ?: DEFAULT_HOST,
        port = meta("sync_port")?.toIntOrNull() ?: DEFAULT_PORT,
        token = meta("sync_token").orEmpty(),
    )

    fun saveConfig(config: SyncConfig) {
        putMeta("sync_notes", if (config.syncNotes) "1" else "0")
        putMeta("sync_models", if (config.syncModels) "1" else "0")
        putMeta("sync_tokens", if (config.syncTokens) "1" else "0")
        putMeta("sync_host", config.host)
        putMeta("sync_port", config.port.toString())
        putMeta("sync_token", config.token)
    }

    override var lastRev: Long
        get() = meta("sync_last_rev")?.toLongOrNull() ?: 0L
        set(value) = putMeta("sync_last_rev", value.toString())

    override var watermarkNotes: Long
        get() = meta("sync_wm_notes")?.toLongOrNull() ?: 0L
        set(value) = putMeta("sync_wm_notes", value.toString())

    override var watermarkModels: Long
        get() = meta("sync_wm_models")?.toLongOrNull() ?: 0L
        set(value) = putMeta("sync_wm_models", value.toString())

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
