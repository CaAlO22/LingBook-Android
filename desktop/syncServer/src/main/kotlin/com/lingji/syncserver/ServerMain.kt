package com.lingji.syncserver

import io.ktor.server.engine.embeddedServer
import io.ktor.server.cio.CIO
import java.io.File

/**
 * 独立运行入口（调试 / 与 Python 版对照）。
 *
 * 桌面包内默认不经过这里，而是由 [EmbeddedSyncServer] 以同进程方式启动；
 * 该入口保留与 Python `lingji_sync_server.py` 一致的命令行参数，便于交叉验证。
 */
fun main(args: Array<String>) {
    fun arg(name: String): String? =
        args.indexOf(name).let { index -> if (index >= 0) args.getOrNull(index + 1) else null }

    val dbPath = File(arg("--db") ?: "lingji_sync.db")
    val assetDir = arg("--assets")?.let(::File)
        ?: File(dbPath.parentFile ?: File("."), "lingji_sync_assets")
    val host = arg("--host") ?: "0.0.0.0"
    val port = arg("--port")?.toIntOrNull() ?: DEFAULT_PORT
    val token = arg("--token")

    val store = SyncStore(dbPath, assetDir)
    Runtime.getRuntime().addShutdownHook(Thread {
        runCatching { store.close() }
    })

    val engine = embeddedServer(CIO, host = host, port = port) {
        syncModule(store, token)
    }
    println(
        "灵记同步服务器已启动: http://$host:$port  (db=$dbPath, auth=${if (token.isNullOrEmpty()) "off" else "on"}, " +
            "schema=v${SyncContract.SCHEMA_VERSION})"
    )
    println("管理台: http://${if (host == "0.0.0.0" || host == "::") "127.0.0.1" else host}:$port/admin")
    engine.start(wait = true)
}
