package com.lingji.core.sync

import com.google.gson.JsonObject

/**
 * 同步服务端传输抽象。
 *
 * 生产实现是 [SyncApi]（OkHttp）；单元测试可注入内存假实现，不必起 HTTP 服务。
 */
interface SyncTransport {
    fun serverInfo(baseUrl: String, token: String): SyncServerInfo
    fun sync(baseUrl: String, token: String, payload: JsonObject): JsonObject
    fun resetCloud(baseUrl: String, token: String, deviceId: String, tables: List<String>): Long
}
