package com.lingji.app.data.mcp

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** MCP 工具定义（tools/list 返回项）。 */
data class McpToolDef(
    val name: String,
    val description: String,
    val inputSchema: JsonObject
)

/** MCP 工具调用结果：文本 + 图片（data URI）+ 是否错误。 */
data class McpCallResult(
    val text: String,
    val images: List<String>,
    val isError: Boolean
)

/**
 * 单个 MCP 服务器的 JSON-RPC 客户端（Streamable HTTP 传输）。
 * POST 到服务器 URL，Accept 同时声明 json 与 event-stream；
 * 响应可能是普通 JSON 或 SSE 流，两种都解析。会话 id 从响应头捕获并回传。
 */
class McpClient(private val url: String, private val token: String) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()
    private val idCounter = AtomicInteger(1)

    @Volatile
    private var sessionId: String? = null

    /** 释放连接池，避免断开后仍有空闲连接占着服务器。 */
    fun close() {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    /** 握手；成功返回服务器名称，失败抛异常。 */
    suspend fun initialize(): String {
        val params = JsonObject().apply {
            addProperty("protocolVersion", "2025-03-26")
            add("capabilities", JsonObject())
            add("clientInfo", JsonObject().apply {
                addProperty("name", "lingji")
                addProperty("version", "3.0")
            })
        }
        val response = rpc("initialize", params) ?: throw IOException("initialize 无响应")
        response.get("error")?.let { throw IOException("initialize 失败：$it") }
        val serverName = response.getAsJsonObject("result")
            ?.getAsJsonObject("serverInfo")?.get("name")?.asString ?: "MCP 服务器"
        rpc("notifications/initialized", null, expectResponse = false)
        return serverName
    }

    suspend fun listTools(): List<McpToolDef> {
        val tools = mutableListOf<McpToolDef>()
        var cursor: String? = null
        repeat(5) {
            val params = JsonObject().apply { cursor?.let { addProperty("cursor", it) } }
            val response = rpc("tools/list", params) ?: throw IOException("tools/list 无响应")
            response.get("error")?.let { throw IOException("tools/list 失败：$it") }
            val result = response.getAsJsonObject("result") ?: return tools
            result.getAsJsonArray("tools")?.forEach { element ->
                val obj = element.asJsonObject
                tools.add(
                    McpToolDef(
                        name = obj.get("name")?.asString ?: return@forEach,
                        description = obj.get("description")?.takeIf { it.isJsonPrimitive }?.asString ?: "",
                        inputSchema = obj.getAsJsonObject("inputSchema") ?: JsonObject().apply {
                            addProperty("type", "object")
                            add("properties", JsonObject())
                        }
                    )
                )
            }
            cursor = result.get("nextCursor")?.takeIf { it.isJsonPrimitive }?.asString
            if (cursor == null) return tools
        }
        return tools
    }

    /** 调用工具；文本扁平化，图片转 data URI 交由管理器注入模型上下文。 */
    suspend fun callTool(name: String, arguments: JsonObject): McpCallResult {
        val params = JsonObject().apply {
            addProperty("name", name)
            add("arguments", arguments)
        }
        val response = rpc("tools/call", params)
            ?: return McpCallResult("MCP 调用无响应", emptyList(), true)
        response.get("error")?.let { return McpCallResult("MCP 调用失败：$it", emptyList(), true) }
        val result = response.getAsJsonObject("result")
            ?: return McpCallResult("MCP 返回缺少 result", emptyList(), true)
        val texts = mutableListOf<String>()
        val images = mutableListOf<String>()
        result.getAsJsonArray("content")?.forEach { element ->
            val obj = element.asJsonObject
            when (obj.get("type")?.asString) {
                "text" -> obj.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.let { texts.add(it) }
                "image" -> {
                    val data = obj.get("data")?.takeIf { it.isJsonPrimitive }?.asString
                    val mime = obj.get("mimeType")?.takeIf { it.isJsonPrimitive }?.asString ?: "image/png"
                    if (data != null) images.add("data:$mime;base64,$data")
                }
                "resource" -> texts.add(obj.get("resource")?.toString() ?: "[资源]")
            }
        }
        result.get("structuredContent")?.let { texts.add(it.toString()) }
        val body = texts.joinToString("\n").ifBlank { "（空结果）" }
        val isError = result.get("isError")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        return McpCallResult(body, images, isError)
    }

    private suspend fun rpc(method: String, params: JsonObject?, expectResponse: Boolean = true): JsonObject? =
        withContext(Dispatchers.IO) {
            val requestId = idCounter.getAndIncrement()
            val body = JsonObject().apply {
                addProperty("jsonrpc", "2.0")
                if (expectResponse) addProperty("id", requestId)
                addProperty("method", method)
                if (params != null) add("params", params)
            }
            val requestBody = body.toString().toRequestBody("application/json".toMediaType())
            var sessionRetried = false
            while (true) {
                val builder = Request.Builder()
                    .url(url)
                    .post(requestBody)
                    .header("Accept", "application/json, text/event-stream")
                val currentSession = sessionId
                currentSession?.let { builder.header("Mcp-Session-Id", it) }
                if (token.isNotBlank()) builder.header("Authorization", "Bearer $token")
                var expired = false
                val parsed = client.newCall(builder.build()).execute().use { response ->
                    response.header("Mcp-Session-Id")?.let { sessionId = it }
                    // 会话过期时服务器返回 404：清空会话重试一次（MCP Streamable HTTP 约定）
                    if (response.code == 404 && currentSession != null && !sessionRetried) {
                        expired = true
                        return@use null
                    }
                    if (!response.isSuccessful) throw IOException("MCP HTTP ${response.code}")
                    if (!expectResponse) return@withContext null
                    val responseBody = response.body
                    // byteStream 会处理透明解压，因此这里限制的是解压后的实际字节数。
                    val text = responseBody?.byteStream()?.use { input ->
                        readResponseTextLimited(
                            input = input,
                            maxBytes = MAX_RESPONSE_BYTES,
                            maxChars = MAX_RESPONSE_CHARS,
                            charset = responseBody.contentType()?.charset() ?: Charsets.UTF_8
                        )
                    }.orEmpty()
                    val contentType = response.header("Content-Type").orEmpty()
                    val obj = if (contentType.contains("text/event-stream")) {
                        parseSse(text, requestId)
                    } else {
                        parseJson(text)
                    }
                    // 必须收到与本次请求 id 一致的响应，避免把服务器通知误当结果
                    if (obj != null && obj.get("id")?.takeIf { it.isJsonPrimitive }?.asInt != requestId) {
                        throw IOException("MCP 响应 id 与请求不匹配")
                    }
                    obj
                }
                if (!expired) return@withContext parsed
                sessionRetried = true
                sessionId = null
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }

    private fun parseJson(text: String): JsonObject? =
        runCatching { gson.fromJson(text, JsonObject::class.java) }.getOrNull()

    /** SSE 流里找与请求 id 匹配的 JSON-RPC 响应（跳过通知与心跳）。 */
    private fun parseSse(text: String, requestId: Int): JsonObject? {
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) continue
            val payload = trimmed.removePrefix("data:").trim()
            if (payload.isEmpty() || payload == "[DONE]") continue
            val obj = parseJson(payload) ?: continue
            if (!obj.has("id") || !(obj.has("result") || obj.has("error"))) continue
            if (obj.get("id")?.takeIf { it.isJsonPrimitive }?.asInt == requestId) return obj
        }
        return null
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 8L * 1024 * 1024
        const val MAX_RESPONSE_CHARS = 8 * 1024 * 1024
    }
}

/**
 * 流式读取响应，同时限制解压后的字节数和字符数。
 * 调用方负责关闭 [input]。
 */
internal fun readResponseTextLimited(
    input: InputStream,
    maxBytes: Long,
    maxChars: Int,
    charset: Charset = Charsets.UTF_8
): String {
    require(maxBytes >= 0) { "maxBytes must not be negative" }
    require(maxChars >= 0) { "maxChars must not be negative" }

    var bytesRead = 0L
    val boundedInput = object : InputStream() {
        override fun read(): Int {
            val value = input.read()
            if (value != -1) {
                if (bytesRead >= maxBytes) throw IOException("MCP 响应过大（超过 $maxBytes 字节）")
                bytesRead++
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val remaining = maxBytes - bytesRead
            val readLength = if (remaining < length) (remaining + 1).toInt() else length
            val count = input.read(buffer, offset, readLength)
            if (count > 0) {
                if (count.toLong() > maxBytes - bytesRead) {
                    throw IOException("MCP 响应过大（超过 $maxBytes 字节）")
                }
                bytesRead += count
            }
            return count
        }
    }

    val result = StringBuilder(minOf(maxChars, DEFAULT_BUFFER_SIZE))
    val reader = InputStreamReader(boundedInput, charset)
    val buffer = CharArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = reader.read(buffer)
        if (count == -1) break
        if (count > maxChars - result.length) {
            throw IOException("MCP 响应过大（超过 $maxChars 字符）")
        }
        result.append(buffer, 0, count)
    }
    return result.toString()
}
