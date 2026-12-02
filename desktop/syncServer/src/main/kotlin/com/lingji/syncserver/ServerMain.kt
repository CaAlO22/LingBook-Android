package com.lingji.syncserver

/**
 * P0.5 占位：Ktor 同步服务端将在 P2 实现。
 *
 * 目标接口（与 Python v4 黄金实现一致）：
 *  GET  /api/ping
 *  GET  /api/model_catalog
 *  POST /api/sync
 *  POST /api/sync/reset
 *  GET  /admin 与 /api/admin 管理接口
 */
fun main() {
    println("Lingji syncServer placeholder — Ktor implementation lands in P2.")
    println("Protocol SCHEMA_VERSION=${com.lingji.core.sync.SyncProtocol.SCHEMA_VERSION}")
}
