package com.lingji.desktop.data.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.lingji.desktop.data.repository.validateMcpUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

/** 与安卓 MCP 的 schema / 文本 / data URI 结果保持一致。 */
data class McpToolDef(val name: String, val description: String, val inputSchema: JsonObject)
data class McpCallResult(val text: String, val images: List<String>, val isError: Boolean)

/**
 * 仅 Streamable HTTP（POST JSON / SSE），不是旧版 GET /sse 传输。
 * 不依赖 core 的 implementation OkHttp。JDK 21 java.net.http 必须随桌面运行时分发。
 * SSE 收到对应 id 即返回，不等待长连接 EOF；取消/关闭会中断请求并关闭响应流。
 */
class DesktopMcpClient(
    private val url: String,
    private val token: String = "",
    private val requestTimeoutMillis: Long = 60_000,
) : AutoCloseable {
    private val uri = validateMcpUrl(url)
    init {
        require(requestTimeoutMillis > 0) { "请求超时必须大于 0" }
        require(token.none { it == '\r' || it == '\n' }) { "Token 不能包含换行" }
    }
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()
    private val workers = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "lingji-mcp-http").apply { isDaemon = true }
    }
    private val lifecycle = Any()
    private data class Exchange(val task: FutureTask<Unit>, val stream: AtomicReference<InputStream?>, val cancel: () -> Unit)
    private val exchanges = mutableSetOf<Exchange>()
    private val ids = AtomicInteger(1)
    private val handshakeLock = Mutex()
    @Volatile private var sessionId: String? = null
    @Volatile private var protocolVersion = "2025-03-26"
    @Volatile private var initialized = false
    @Volatile private var closed = false
    private var serverName = "MCP 服务器"

    suspend fun initialize(): String = handshakeLock.withLock {
        check(!closed) { "MCP 客户端已关闭" }
        if (!initialized) handshake()
        serverName
    }

    private suspend fun handshake() {
        initialized = false
        sessionId = null
        protocolVersion = "2025-03-26"
        val params = JsonObject().apply {
            addProperty("protocolVersion", protocolVersion)
            add("capabilities", JsonObject())
            add("clientInfo", JsonObject().apply {
                addProperty("name", "lingji-desktop")
                addProperty("version", "0.1.0")
            })
        }
        val result = rawRpc("initialize", params).result()
        val negotiated = result.get("protocolVersion")?.asString ?: throw IOException("MCP initialize 缺少协议版本")
        if (negotiated !in setOf("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25")) {
            throw IOException("MCP 不支持服务器协议版本")
        }
        protocolVersion = negotiated
        serverName = result.getAsJsonObject("serverInfo")?.get("name")?.asString ?: "MCP 服务器"
        rawRpc("notifications/initialized", null, notification = true)
        initialized = true
    }

    suspend fun listTools(): List<McpToolDef> {
        initialize()
        val tools = mutableListOf<McpToolDef>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(100) {
            val params = JsonObject().apply { cursor?.let { addProperty("cursor", it) } }
            val result = rpc("tools/list", params).result()
            val definitions = result.getAsJsonArray("tools") ?: throw IOException("MCP tools/list 缺少 tools")
            definitions.forEach { element ->
                val obj = element.asJsonObject
                val name = obj.get("name")?.asString?.takeIf { it.isNotBlank() } ?: throw IOException("MCP 工具缺少名称")
                if (tools.any { it.name == name }) throw IOException("MCP 工具名称重复")
                tools += McpToolDef(name, obj.get("description")?.takeUnless { it.isJsonNull }?.asString.orEmpty(),
                    obj.getAsJsonObject("inputSchema") ?: JsonObject().apply {
                        addProperty("type", "object"); add("properties", JsonObject())
                    })
            }
            cursor = result.get("nextCursor")?.takeUnless { it.isJsonNull }?.asString
            if (cursor == null) return tools
            if (!cursors.add(cursor)) throw IOException("MCP tools/list 分页游标重复")
        }
        throw IOException("MCP tools/list 分页超过 100 页，未加载不完整的工具列表")
    }

    suspend fun callTool(name: String, arguments: JsonObject): McpCallResult {
        initialize()
        val result = rpc("tools/call", JsonObject().apply {
            addProperty("name", name); add("arguments", arguments)
        }).result()
        val texts = mutableListOf<String>()
        val images = mutableListOf<String>()
        result.getAsJsonArray("content")?.forEach { element ->
            val obj = element.asJsonObject
            when (obj.get("type")?.asString) {
                "text" -> obj.get("text")?.asString?.let(texts::add)
                "image" -> {
                    val data = obj.get("data")?.asString ?: throw IOException("MCP 图片缺少 data")
                    val mime = obj.get("mimeType")?.asString ?: "image/png"
                    if (!mime.matches(Regex("image/[a-zA-Z0-9.+-]+"))) throw IOException("MCP 图片 MIME 类型无效")
                    images += "data:$mime;base64,$data"
                }
                "resource" -> texts += obj.get("resource")?.toString() ?: "[资源]"
                else -> texts += obj.toString()
            }
        }
        result.get("structuredContent")?.takeUnless { it.isJsonNull }?.let { texts += it.toString() }
        return McpCallResult(texts.joinToString("\n").ifBlank { "（空结果）" }, images,
            result.get("isError")?.asBoolean == true)
    }

    private suspend fun rpc(method: String, params: JsonObject): JsonObject? {
        val previousSession = sessionId
        return try {
            rawRpc(method, params)
        } catch (e: HttpFailure) {
            if (e.status != 404 || previousSession == null) throw e
            // 过期后必须重新握手，不能只去掉 session header 重放业务请求。
            handshakeLock.withLock {
                if (sessionId == previousSession) handshake()
            }
            rawRpc(method, params)
        }
    }

    private suspend fun rawRpc(method: String, params: JsonObject?, notification: Boolean = false): JsonObject? {
        val id = ids.getAndIncrement()
        val body = JsonObject().apply {
            addProperty("jsonrpc", "2.0")
            if (!notification) addProperty("id", id)
            addProperty("method", method)
            params?.let { add("params", it) }
        }
        try {
            val builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(requestTimeoutMillis))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            sessionId?.let { builder.header("Mcp-Session-Id", it) }
            if (method != "initialize") builder.header("MCP-Protocol-Version", protocolVersion)
            if (token.isNotBlank()) builder.header("Authorization", "Bearer $token")
            return withTimeout(requestTimeoutMillis) {
                exchange(builder.build(), id, notification, method == "initialize")
            }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("MCP 请求超时")
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpFailure) {
            throw e
        } catch (e: Exception) {
            throw IOException(safeMessage(e.message ?: "MCP 请求失败"))
        }
    }

    private suspend fun exchange(request: HttpRequest, id: Int, notification: Boolean, captureSession: Boolean): JsonObject? =
        suspendCancellableCoroutine { continuation ->
            val input = AtomicReference<InputStream?>()
            lateinit var exchange: Exchange
            val task = FutureTask<Unit> {
                val result = runCatching {
                    val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
                    input.set(response.body())
                    response.body().use { stream ->
                        if (!continuation.isActive) throw CancellationException("MCP 请求已取消")
                        if (response.statusCode() !in 200..299) throw HttpFailure(response.statusCode())
                        if (captureSession) sessionId = response.headers().firstValue("Mcp-Session-Id").orElse(null)
                        val parsed = if (notification) null else {
                            val decoded = if (response.headers().firstValue("Content-Encoding").orElse("").equals("gzip", true)) GZIPInputStream(stream) else stream
                            bounded(decoded).bufferedReader(Charsets.UTF_8).use { reader ->
                                if (response.headers().firstValue("Content-Type").orElse("").contains("text/event-stream", true)) {
                                    readSse(reader, id)
                                } else validateResponse(parseObject(reader.readText()), id)
                            }
                        }
                        parsed
                    }
                }
                // 完整关闭 response 后只 resume 一次，避免 close 抛错造成双重恢复。
                input.set(null)
                synchronized(lifecycle) { exchanges.remove(exchange) }
                continuation.resumeWith(result)
            }
            exchange = Exchange(task, input) { continuation.cancel(CancellationException("MCP 客户端已关闭")) }
            continuation.invokeOnCancellation {
                task.cancel(true)
                input.getAndSet(null)?.let { stream -> runCatching { stream.close() } }
                synchronized(lifecycle) { exchanges.remove(exchange) }
            }
            synchronized(lifecycle) {
                if (closed) continuation.cancel(CancellationException("MCP 客户端已关闭"))
                else if (continuation.isActive) {
                    exchanges += exchange
                    workers.execute(task)
                }
            }
        }

    private fun readSse(reader: java.io.BufferedReader, id: Int): JsonObject {
        val data = StringBuilder()
        fun event(): JsonObject? {
            val payload = data.toString().trim()
            data.setLength(0)
            if (payload.isEmpty() || payload == "[DONE]") return null
            val obj = parseObject(payload)
            if (obj.get("id") != JsonPrimitive(id)) return null // 跳过通知与其他请求的事件
            return validateResponse(obj, id)
        }
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) event()?.let { return it }
            else if (line.startsWith("data:")) {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.substring(5).removePrefix(" "))
            }
        }
        return event() ?: throw IOException("MCP SSE 未返回匹配请求的结果")
    }

    private fun parseObject(text: String): JsonObject = try {
        JsonParser.parseString(text).asJsonObject
    } catch (_: Exception) { throw IOException("MCP 返回无效 JSON") }

    private fun validateResponse(obj: JsonObject, id: Int): JsonObject {
        if (obj.get("jsonrpc")?.asString != "2.0" || obj.get("id") != JsonPrimitive(id)) throw IOException("MCP 响应 id 或 jsonrpc 与请求不匹配")
        if (obj.has("result") == obj.has("error")) throw IOException("MCP 响应必须包含 result 或 error")
        return obj
    }

    private fun JsonObject?.result(): JsonObject {
        this ?: throw IOException("MCP 未返回响应")
        get("error")?.let { throw IOException(safeMessage("MCP JSON-RPC 错误：$it")) }
        return getAsJsonObject("result") ?: throw IOException("MCP 缺少 result")
    }

    private fun safeMessage(message: String): String = message.replace(url, "[MCP 地址]").let {
        if (token.isBlank()) it else it.replace(token, "[已遮盖]")
    }

    override fun close() {
        val pending = synchronized(lifecycle) {
            if (closed) return
            closed = true
            exchanges.toList().also { exchanges.clear() }
        }
        pending.forEach { it.cancel() }
        workers.shutdownNow()
        http.shutdownNow()
    }

    private class HttpFailure(val status: Int) : IOException("MCP HTTP $status")

    private fun bounded(input: InputStream): InputStream = object : FilterInputStream(input) {
        private var remaining = 8L * 1024 * 1024
        override fun read(): Int = super.read().also { if (it != -1 && --remaining < 0) throw IOException("MCP 响应超过 8 MiB") }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val count = `in`.read(buffer, offset, minOf(length.toLong(), remaining + 1).toInt())
            if (count > 0) {
                remaining -= count
                if (remaining < 0) throw IOException("MCP 响应超过 8 MiB")
            }
            return count
        }
    }
}
