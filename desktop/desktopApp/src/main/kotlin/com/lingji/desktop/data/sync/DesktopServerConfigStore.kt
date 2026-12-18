package com.lingji.desktop.data.sync

import com.lingji.desktop.data.db.LingjiDesktopDb

/**
 * 信息岛：内嵌同步服务的监听配置。
 *
 * 与客户端同步配置（[DesktopSyncConfigStore]）分开保存：这里决定本机服务监听哪里、
 * 用哪个端口、要不要令牌；客户端那边决定连到哪一台服务。配置落在本地库 meta 表，重启后保留。
 */
data class EmbeddedServerConfig(
    val enabled: Boolean = true,
    val lan: Boolean = false,
    val port: Int = DesktopSyncConfigStore.DEFAULT_PORT,
    val token: String = "",
) {
    /** 监听地址：仅本机走回环，局域网监听所有网卡。 */
    val host: String get() = if (lan) "0.0.0.0" else "127.0.0.1"

    /** 本机客户端连自己的服务始终走回环，0.0.0.0 不能直接当客户端目标。 */
    val clientHost: String get() = "127.0.0.1"
}

class DesktopServerConfigStore(private val db: LingjiDesktopDb) {

    fun load(): EmbeddedServerConfig = EmbeddedServerConfig(
        enabled = meta("server_enabled") != "0",
        lan = meta("server_lan") == "1",
        port = meta("server_port")?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: DesktopSyncConfigStore.DEFAULT_PORT,
        token = meta("server_token").orEmpty(),
    )

    fun save(config: EmbeddedServerConfig) {
        putMeta("server_enabled", if (config.enabled) "1" else "0")
        putMeta("server_lan", if (config.lan) "1" else "0")
        putMeta("server_port", config.port.toString())
        putMeta("server_token", config.token)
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
}
