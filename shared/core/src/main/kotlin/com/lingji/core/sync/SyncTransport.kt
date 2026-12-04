package com.lingji.core.sync

import com.google.gson.JsonObject
import java.io.File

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

/**
 * 工作流图片资产的分片传输（v6）。
 *
 * 与 [SyncTransport] 分开是为了让只测笔记同步的假实现不必关心文件接口；
 * [SyncApi] 同时实现两者，[SyncRepository] 在构造时自动探测。
 */
interface SyncAssetTransport {
    fun initAssetUpload(
        baseUrl: String,
        token: String,
        assetId: String,
        sha256: String,
        size: Long
    ): AssetUploadPlan

    fun uploadAssetChunk(
        baseUrl: String,
        token: String,
        uploadId: String,
        index: Int,
        file: File,
        offset: Long,
        length: Int
    )

    fun completeAssetUpload(baseUrl: String, token: String, uploadId: String)

    /** 分段下载到 [dest] 并校验整张 sha256，返回实际哈希；不一致时删除 [dest] 并抛异常。 */
    fun downloadAsset(
        baseUrl: String,
        token: String,
        assetId: String,
        expectedSha256: String,
        size: Long,
        dest: File
    ): String
}

/** 资产上传计划：缺哪些分片、每片多大。 */
data class AssetUploadPlan(
    val uploadId: String,
    val chunkSize: Int,
    val missing: List<Int>
)

/** 服务端整张哈希校验失败（422），需要客户端重算哈希后重传。 */
class AssetIntegrityException(message: String) : Exception(message)
