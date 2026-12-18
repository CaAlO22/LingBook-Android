package com.lingji.app.data.remote.sync

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.app.data.sync.SyncProtocol
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.net.Proxy
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 云同步服务器 HTTP 客户端（手写 OkHttp + Gson，与 LLMService 风格一致）。
 * 所有方法均为阻塞式，调用方需在 IO 线程使用；网络/协议错误一律抛异常，由上层兜底。
 */
@Singleton
class SyncApi @Inject constructor() {

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val octetMediaType = "application/octet-stream".toMediaType()
    private val gson = Gson()

    /**
     * 局域网扫描专用客户端：局域网内不存在的主机要等 connectTimeout，
     * 因此超时必须短；同时放开并发上限，让整段 /24 能在 1~2 秒内扫完。
     */
    private val scanClient = OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(800, TimeUnit.MILLISECONDS)
        .callTimeout(1500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .proxy(Proxy.NO_PROXY)
        .dispatcher(Dispatcher().apply {
            maxRequests = SCAN_MAX_REQUESTS
            maxRequestsPerHost = SCAN_MAX_REQUESTS
        })
        .build()

    private fun buildRequest(url: String, token: String): Request.Builder {
        val builder = Request.Builder().url(url)
        if (token.isNotBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        return builder
    }

    /** 健康检查，返回服务器时间（毫秒）。 */
    fun ping(baseUrl: String, token: String): Long = serverInfo(baseUrl, token).serverTime

    /**
     * 读取服务器信息：时间 + 同步协议版本。
     *
     * 同步前必须先比对 [SyncServerInfo.schemaVersion]，服务端版本低于本端时拒绝同步，
     * 避免旧服务器静默丢弃它不认识的新表 / 新字段。
     */
    fun serverInfo(baseUrl: String, token: String): SyncServerInfo {
        val request = buildRequest("$baseUrl/api/ping", token).get().build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw SyncApiException(response.code, "HTTP ${response.code}")
            }
            val json = JsonParser.parseString(body).asJsonObject
            val serverTime = json.get("serverTime")?.asLong ?: 0L
            // 旧服务器没有 schemaVersion 字段 -> 按 1（加版本号之前的协议）处理
            val rawVersion = json.get("schemaVersion")
                ?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asInt }.getOrNull() }
            return SyncServerInfo(
                serverTime = serverTime,
                schemaVersion = SyncProtocol.normalizeServerVersion(rawVersion)
            )
        }
    }

    /**
     * 局域网扫描用的探测：短超时、不重试。
     *
     * 只认 `serverTime` 字段，避免把局域网里其他恰好开着 HTTP 服务的设备当成灵记服务器。
     * 服务器开了访问令牌时 ping 也需要授权，故沿用同一个 token。
     *
     * @return 服务器时间（毫秒）；不是灵记服务器时返回 null。
     */
    fun pingFast(baseUrl: String, token: String): Long? {
        val request = buildRequest("$baseUrl/api/ping", token).get().build()
        return runCatching {
            scanClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string().orEmpty()
                JsonParser.parseString(body).asJsonObject.get("serverTime")?.asLong
            }
        }.getOrNull()
    }

    private val agentClient = client.newBuilder().callTimeout(5, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).build()

    /** 短时执行权检查与提交；提交响应丢失时靠下轮拉取恢复，不在 HTTP 层重试。 */
    fun agent(baseUrl: String, token: String, payload: JsonObject): JsonObject {
        val request = buildRequest("$baseUrl/api/sync", token)
            .post(payload.toString().toRequestBody(jsonMediaType)).build()
        agentClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw SyncApiException(response.code, "HTTP ${response.code}")
            return JsonParser.parseString(response.body?.string().orEmpty()).asJsonObject
                .getAsJsonObject("agent") ?: error("服务端未返回主动执行权")
        }
    }

    /** 执行一轮增量同步，返回服务端响应 JSON（含 rev/changes/tombstones）。 */
    fun sync(baseUrl: String, token: String, payload: JsonObject): JsonObject {
        val request = buildRequest("$baseUrl/api/sync", token)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val errorJson = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                val detail = errorJson?.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                // 409 = 服务端判定本端协议版本更高（server_outdated），带上服务端版本号供上层展示
                val serverVersion = errorJson?.get("serverSchemaVersion")
                    ?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asInt }.getOrNull() }
                throw SyncApiException(response.code, detail ?: "HTTP ${response.code}", serverVersion)
            }
            return JsonParser.parseString(body).asJsonObject
        }
    }

    /**
     * 清空云端指定同步表（「覆盖云端数据」的第一步），返回清空后的服务端游标。
     *
     * 该接口是后加的可选能力：旧服务器会返回 404，由上层提示用户升级服务端程序。
     */
    fun resetCloud(
        baseUrl: String,
        token: String,
        deviceId: String,
        tables: List<String>
    ): Long {
        val payload = JsonObject().apply {
            addProperty("deviceId", deviceId)
            addProperty("schemaVersion", SyncProtocol.SCHEMA_VERSION)
            add("tables", JsonArray().apply { tables.forEach { add(it) } })
        }
        val request = buildRequest("$baseUrl/api/sync/reset", token)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val errorJson = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                val detail = errorJson?.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                throw SyncApiException(response.code, detail ?: "HTTP ${response.code}")
            }
            return JsonParser.parseString(body).asJsonObject
                .get("rev")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        }
    }

    // ── 资产分片传输（v6）──
    // 图片不再 base64 塞进同步 JSON：init 拿缺失分片 → PUT 分片 → complete 由服务端
    // 串流拼接并校验整张 sha256。下载按 4 MB 分段 GET，边写临时文件边算哈希。

    /** 创建 / 复用上传会话；[AssetUploadPlan.missing] 为空表示分片已齐，可直接 complete。 */
    fun initAssetUpload(
        baseUrl: String,
        token: String,
        assetId: String,
        sha256: String,
        size: Long
    ): AssetUploadPlan {
        val payload = JsonObject().apply {
            addProperty("assetId", assetId)
            addProperty("sha256", sha256)
            addProperty("size", size)
        }
        val request = buildRequest("$baseUrl/api/asset/init", token)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw SyncApiException(response.code, errorDetail(body, response.code))
            }
            val json = JsonParser.parseString(body).asJsonObject
            val uploadId = json.get("uploadId")?.takeIf { it.isJsonPrimitive }?.asString
                ?: throw SyncApiException(response.code, "asset init: missing uploadId")
            val chunkSize = json.get("chunkSize")?.takeIf { it.isJsonPrimitive }?.asInt
                ?: ASSET_CHUNK_SIZE
            val missing = json.getAsJsonArray("missing")
                ?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asInt }
                ?: emptyList()
            return AssetUploadPlan(uploadId, chunkSize, missing)
        }
    }

    /** 上传单个分片；服务端校验长度（可选片级 sha256），失败抛 [SyncApiException]。 */
    fun uploadAssetChunk(
        baseUrl: String,
        token: String,
        uploadId: String,
        index: Int,
        file: File,
        offset: Long,
        length: Int
    ) {
        val bytes = ByteArray(length)
        java.io.RandomAccessFile(file, "r").use {
            it.seek(offset)
            it.readFully(bytes)
        }
        val url = "$baseUrl/api/asset/chunk?uploadId=${encode(uploadId)}&index=$index"
        val request = buildRequest(url, token)
            .put(bytes.toRequestBody(octetMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val body = response.body?.string().orEmpty()
                throw SyncApiException(response.code, errorDetail(body, response.code))
            }
        }
    }

    /**
     * 通知服务端收齐并校验整张 sha256。
     *
     * 422 表示哈希不符（服务端不落库并清空暂存），抛 [AssetIntegrityException]
     * 供上层「重算哈希后整张重传」；其它错误按普通 API 异常处理。
     */
    fun completeAssetUpload(baseUrl: String, token: String, uploadId: String) {
        val payload = JsonObject().apply { addProperty("uploadId", uploadId) }
        val request = buildRequest("$baseUrl/api/asset/complete", token)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                if (response.code == 422) {
                    throw AssetIntegrityException(errorDetail(body, response.code))
                }
                throw SyncApiException(response.code, errorDetail(body, response.code))
            }
        }
    }

    /**
     * 分段下载资产到 [dest]，返回实际 sha256；与 [expectedSha256] 不符时删除 [dest] 并抛异常。
     * 下载过程不把整张图读入内存；下载失败后下一次整体重下（不做跨轮次断点续传）。
     */
    fun downloadAsset(
        baseUrl: String,
        token: String,
        assetId: String,
        expectedSha256: String,
        size: Long,
        dest: File
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileOutputStream(dest).use { out ->
            var offset = 0L
            while (offset < size) {
                val length = minOf(ASSET_CHUNK_SIZE.toLong(), size - offset).toInt()
                val url = "$baseUrl/api/asset?id=${encode(assetId)}&offset=$offset&length=$length"
                val request = buildRequest(url, token).get().build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw SyncApiException(response.code, "asset download HTTP ${response.code}")
                    }
                    val input = response.body?.byteStream()
                        ?: throw SyncApiException(response.code, "asset download: empty body")
                    val buffer = ByteArray(256 * 1024)
                    var remaining = length
                    while (remaining > 0) {
                        val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                        if (read <= 0) throw SyncApiException(response.code, "asset download: truncated")
                        out.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        remaining -= read
                    }
                }
                offset += length
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            dest.delete()
            throw AssetIntegrityException("资产校验失败：期望 $expectedSha256，实际 $actual")
        }
        return actual
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun errorDetail(body: String, code: Int): String {
        val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        val detail = json?.get("error")?.takeIf { it.isJsonPrimitive }?.asString
        val message = json?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
        return listOfNotNull(detail, message).joinToString(": ").ifBlank { "HTTP $code" }
    }

    /**
     * 拉取云端模型目录。
     * @param knownVersion 本机已缓存的目录版本；与服务端一致时服务端只回 `unchanged`，
     *   一轮轮询的流量只有几十字节。
     */
    fun fetchModelCatalog(
        baseUrl: String,
        token: String,
        knownVersion: Int?
    ): ModelCatalogResponse {
        val url = if (knownVersion != null && knownVersion > 0) {
            "$baseUrl/api/model_catalog?version=$knownVersion"
        } else {
            "$baseUrl/api/model_catalog"
        }
        val request = buildRequest(url, token).get().build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw SyncApiException(response.code, "HTTP ${response.code}")
            }
            return gson.fromJson(body, ModelCatalogResponse::class.java) ?: ModelCatalogResponse()
        }
    }

    companion object {
        /** 局域网扫描的并发上限：一整段 /24 一次性发出去，1~2 秒即可扫完。 */
        private const val SCAN_MAX_REQUESTS = 128

        /** 资产分片大小（与服务端一致）：4 MB，弱网单请求约 1~3 秒，30 MB 图仅 8 次请求。 */
        const val ASSET_CHUNK_SIZE = 4 * 1024 * 1024
    }
}

/** 资产上传计划：缺哪些分片、每片多大。 */
data class AssetUploadPlan(
    val uploadId: String,
    val chunkSize: Int,
    val missing: List<Int>
)

/** 服务端整张哈希校验失败（422），需要客户端重算哈希后重传。 */
class AssetIntegrityException(message: String) : Exception(message)

/** 服务器信息：`/api/ping` 的响应。 */
data class SyncServerInfo(
    val serverTime: Long,
    /** 服务端同步协议版本；旧服务器没有该字段时按 [SyncProtocol.LEGACY_SCHEMA_VERSION] 处理。 */
    val schemaVersion: Int = SyncProtocol.LEGACY_SCHEMA_VERSION
)

class SyncApiException(
    val statusCode: Int,
    message: String,
    /** 服务端在 409 响应里回带的协议版本（仅 `server_outdated` 时有值）。 */
    val serverSchemaVersion: Int? = null
) : Exception(message)
