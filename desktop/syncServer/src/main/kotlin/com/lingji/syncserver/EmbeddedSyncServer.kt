package com.lingji.syncserver

import io.ktor.server.engine.EmbeddedServer
import java.io.File

/**
 * 桌面包内嵌同步服务端：只允许绑定回环地址，生命周期跟随桌面进程。
 *
 * 端口被占用 / 启动失败时不抛异常，而是返回 [StartResult.Failed]，
 * 由桌面端提示并回退到「连接外部服务」。
 */
class EmbeddedSyncServer(
    val dataDir: File,
    val port: Int = DEFAULT_PORT,
    val token: String? = null,
    val host: String = "127.0.0.1",
) {
    private var engine: EmbeddedServer<*, *>? = null
    private var store: SyncStore? = null

    val baseUrl: String get() = "http://$host:$port"

    sealed class StartResult {
        data class Started(val baseUrl: String, val schemaVersion: Int) : StartResult()
        data class Failed(val message: String, val portInUse: Boolean) : StartResult()
    }

    fun start(): StartResult {
        if (engine != null) return StartResult.Started(baseUrl, SyncContract.SCHEMA_VERSION)
        val dbFile = File(dataDir, "lingji_sync.db")
        val assetDir = File(dataDir, "lingji_sync_assets")
        return try {
            val created = SyncStore(dbFile, assetDir)
            val server = try {
                buildSyncServer(created, token, host, port)
            } catch (t: Throwable) {
                created.close()
                throw t
            }
            try {
                server.start(wait = false)
            } catch (t: Throwable) {
                runCatching { server.stop(0, 0) }
                created.close()
                throw t
            }
            store = created
            engine = server
            StartResult.Started(baseUrl, SyncContract.SCHEMA_VERSION)
        } catch (t: Throwable) {
            stop()
            val text = (t.message ?: t.javaClass.simpleName)
            val inUse = text.contains("Address already in use", ignoreCase = true) ||
                text.contains("BindException", ignoreCase = true)
            StartResult.Failed(text, inUse)
        }
    }

    fun stop() {
        runCatching { engine?.stop(500, 1500) }
        engine = null
        runCatching { store?.close() }
        store = null
    }
}
