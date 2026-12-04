package com.lingji.desktop.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.desktop.data.agent.DesktopAgentExtras
import com.lingji.desktop.data.agent.DesktopMcpClient
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.repository.AgentExtrasRepository
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 全部使用 127.0.0.1 临时端口本地假 MCP 服务；不是外网/真实 MCP 兼容性认证。 */
class DesktopMcpClientTest {
    @TempDir lateinit var dir: Path

    @Test fun `local fake service verifies handshake bearer session pagination and tool result`() = runBlocking {
        FakeMcp { exchange, request ->
            when (request.method) {
                "tools/list" -> if (request.body.getAsJsonObject("params").has("cursor")) {
                    exchange.json(request, """{"tools":[{"name":"second","description":"第二项","inputSchema":{"type":"object"}}]}""")
                } else exchange.json(request, """{"tools":[{"name":"echo","description":"本地假工具","inputSchema":{"type":"object"}}],"nextCursor":"page2"}""")
                "tools/call" -> exchange.json(request, """{"content":[{"type":"text","text":"假服务结果"},{"type":"image","mimeType":"image/png","data":"aGVsbG8="},{"type":"resource","resource":{"uri":"test://local"}}],"structuredContent":{"ok":true}}""")
                else -> exchange.standard(request)
            }
        }.use { fake ->
            DesktopMcpClient(fake.url, "fixture-token").use { client ->
                assertEquals("local-fake-mcp", client.initialize())
                assertEquals(listOf("echo", "second"), client.listTools().map { it.name })
                val result = client.callTool("echo", JsonObject())
                assertTrue(result.text.contains("假服务结果"))
                assertTrue(result.text.contains("test://local"))
                assertTrue(result.text.contains("\"ok\":true"))
                assertEquals(listOf("data:image/png;base64,aGVsbG8="), result.images)
                assertFalse(result.isError)
                val requests = fake.requests
                assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/list", "tools/call"), requests.map { it.method })
                assertTrue(requests.all { it.authorization == "Bearer fixture-token" })
                assertFalse(requests[1].body.has("id"))
                assertTrue(requests.drop(1).all { it.session == "fake-session" && it.version == "2025-03-26" })
                assertTrue(requests.all { it.accept.contains("text/event-stream") })
            }
        }
    }

    @Test fun `local fake SSE skips notifications joins data lines and returns before stream EOF`() = runBlocking {
        val release = CountDownLatch(1)
        FakeMcp { exchange, request ->
            if (request.method != "tools/call") exchange.standard(request)
            else {
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { stream ->
                    val sse = ": heartbeat\n\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\n" +
                        "data: {\"jsonrpc\":\"2.0\",\"id\":999999,\"result\":{}}\n\n" +
                        "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":${request.id},\ndata: \"result\":{\"content\":[{\"type\":\"text\",\"text\":\"模拟工具失败\"}],\"isError\":true}}\n\n"
                    stream.write(sse.toByteArray()); stream.flush()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
        }.use { fake ->
            try {
                DesktopMcpClient(fake.url).use { client ->
                    val result = withTimeout(3_000) { client.callTool("echo", JsonObject()) }
                    assertTrue(result.isError)
                    assertEquals("模拟工具失败", result.text)
                }
            } finally { release.countDown() }
        }
    }

    @Test fun `local fake session expiration performs a new handshake instead of unauthenticated replay`() = runBlocking {
        val handshakes = AtomicInteger()
        FakeMcp { exchange, request ->
            when (request.method) {
                "initialize" -> {
                    exchange.responseHeaders.add("Mcp-Session-Id", "session-${handshakes.incrementAndGet()}")
                    exchange.json(request, """{"protocolVersion":"2025-03-26","serverInfo":{"name":"local-fake-mcp"}}""")
                }
                "tools/list" -> if (request.session == "session-1") exchange.sendResponseHeaders(404, -1) else exchange.standard(request)
                else -> exchange.standard(request)
            }
        }.use { fake ->
            DesktopMcpClient(fake.url).use { client ->
                assertEquals("echo", client.listTools().single().name)
                assertEquals(2, handshakes.get())
                assertEquals(listOf("session-1", "session-2"), fake.requests.filter { it.method == "tools/list" }.map { it.session })
                assertTrue(fake.requests.filter { it.method == "initialize" }.all { it.session == null })
            }
        }
    }

    @Test fun `local fake rejects mismatched response ID malformed JSON and RPC error without leaking token`() = runBlocking {
        for (mode in listOf("id", "json", "rpc")) {
            FakeMcp { exchange, request ->
                if (request.method != "tools/call") exchange.standard(request)
                else when (mode) {
                    "id" -> exchange.text("application/json", """{"jsonrpc":"2.0","id":999999,"result":{}}""")
                    "json" -> exchange.text("application/json", "not json")
                    else -> exchange.text("application/json", """{"jsonrpc":"2.0","id":${request.id},"error":{"code":-1,"message":"fixture-secret"}}""")
                }
            }.use { fake ->
                DesktopMcpClient(fake.url, "fixture-secret").use { client ->
                    val failure = assertFailsWith<IOException> { client.callTool("echo", JsonObject()) }
                    assertFalse(failure.message.orEmpty().contains("fixture-secret"))
                    assertTrue(failure.message.orEmpty().isNotBlank())
                }
            }
        }
    }

    @Test fun `local fake oversized body and repeated cursor are rejected without partial success`() = runBlocking {
        FakeMcp { exchange, request ->
            if (request.method == "tools/call") exchange.json(request, """{"content":[{"type":"text","text":"${"x".repeat(8 * 1024 * 1024)}"}]}""")
            else exchange.standard(request)
        }.use { fake ->
            DesktopMcpClient(fake.url).use { client ->
                assertTrue(assertFailsWith<IOException> { client.callTool("echo", JsonObject()) }.message.orEmpty().contains("8 MiB"))
            }
        }
        FakeMcp { exchange, request ->
            if (request.method == "tools/list") exchange.json(request, """{"tools":[],"nextCursor":"same"}""")
            else exchange.standard(request)
        }.use { fake ->
            DesktopMcpClient(fake.url).use { client ->
                assertTrue(assertFailsWith<IOException> { client.listTools() }.message.orEmpty().contains("游标重复"))
            }
        }
    }

    @Test fun `local fake cancellation and close interrupt a pending HTTP request`() = runBlocking {
        for (closeClient in listOf(false, true)) {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            FakeMcp { exchange, request ->
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                exchange.standard(request)
            }.use { fake ->
                val client = DesktopMcpClient(fake.url)
                try {
                    val request = async { client.initialize() }
                    assertTrue(withContext(Dispatchers.IO) { started.await(3, TimeUnit.SECONDS) })
                    withTimeout(2_000) {
                        if (closeClient) { client.close(); request.join() } else request.cancelAndJoin()
                    }
                    assertTrue(request.isCancelled)
                } finally { release.countDown(); client.close() }
            }
        }
    }

    @Test fun `local fake timeout reports an IO error rather than hanging on an open SSE stream`() = runBlocking {
        val release = CountDownLatch(1)
        FakeMcp { exchange, request ->
            if (request.method != "tools/call") exchange.standard(request)
            else {
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write(": heartbeat\n\n".toByteArray())
                exchange.responseBody.flush()
                release.await(5, TimeUnit.SECONDS)
            }
        }.use { fake ->
            try {
                DesktopMcpClient(fake.url, requestTimeoutMillis = 500).use { client ->
                    val failure = assertFailsWith<IOException> { client.callTool("echo", JsonObject()) }
                    assertTrue(failure.message.orEmpty().contains("超时"))
                }
            } finally { release.countDown() }
        }
    }

    @Test fun `local fake MCP facade injects images invalidates old tools and exposes failed connection state`() = runBlocking {
        FakeMcp { exchange, request ->
            if (request.method == "tools/call") {
                val fail = request.body.getAsJsonObject("params").getAsJsonObject("arguments").has("fail")
                exchange.json(request, """{"content":[{"type":"text","text":"本地假图片"},{"type":"image","mimeType":"image/png","data":"aGVsbG8="}],"isError":$fail}""")
            }
            else exchange.standard(request)
        }.use { fake ->
            val db = LingjiDesktopDb(dir.resolve("facade.db").toFile())
            val extras = DesktopAgentExtras(AgentExtrasRepository(db))
            try {
                val server = extras.saveServer(name = "local fake", url = fake.url)
                extras.refreshEnabled()
                assertEquals("connected", extras.states.value[server.id]?.status)
                assertTrue(extras.states.value[server.id]!!.message.contains("未执行工具测试"))
                val images = InMemoryImageStore()
                val tool = extras.tools(images).single()
                assertTrue(tool.name.matches(Regex("[A-Za-z0-9_-]{1,64}")))
                assertTrue(tool.name.startsWith("mcp__${server.id.replace("-", "")}__echo_"))
                val output = JsonParser.parseString(tool.execute(JsonObject())).asJsonObject
                assertEquals(1, output.getAsJsonArray("image_numbers")[0].asInt)
                assertEquals("data:image/png;base64,aGVsbG8=", images.getImage(1))
                assertTrue(tool.execute(JsonObject().apply { addProperty("fail", true) }).contains("MCP_CALL_FAILED"))
                assertEquals(1, images.getImageCount()) // 失败工具返回的图片不得注入模型上下文。
                extras.setServerEnabled(server.id, false)
                assertTrue(extras.tools(images).isEmpty())
                assertTrue(tool.execute(JsonObject()).contains("MCP_NOT_CONNECTED"))
                extras.setServerEnabled(server.id, true)
                assertEquals("connected", extras.states.value[server.id]?.status)
                val newTool = extras.tools(images).single()
                extras.deleteServer(server.id)
                assertTrue(newTool.execute(JsonObject()).contains("MCP_NOT_CONNECTED"))
                assertFalse(extras.states.value.containsKey(server.id))
            } finally { extras.close(); db.close() }
        }
        FakeMcp { exchange, _ -> exchange.sendResponseHeaders(503, -1) }.use { fake ->
            val db = LingjiDesktopDb(dir.resolve("failed.db").toFile())
            val extras = DesktopAgentExtras(AgentExtrasRepository(db))
            try {
                val server = extras.saveServer(name = "failing local fake", url = fake.url)
                assertFalse(extras.connect(server.id))
                assertEquals("error", extras.states.value[server.id]?.status)
                assertTrue(extras.states.value[server.id]!!.message.contains("503"))
            } finally { extras.close(); db.close() }
        }
    }

    @Test fun `MCP names remain valid and distinct for Unicode and long remote names`() = runBlocking {
        val names = listOf("查询.数据", "查询/数据", "x".repeat(100) + "a", "x".repeat(100) + "b")
        FakeMcp { exchange, request ->
            if (request.method == "tools/list") {
                val tools = com.google.gson.JsonArray().apply {
                    names.forEach { name -> add(JsonObject().apply {
                        addProperty("name", name)
                        add("inputSchema", JsonObject().apply { addProperty("type", "object") })
                    }) }
                }
                exchange.json(request, JsonObject().apply { add("tools", tools) }.toString())
            } else exchange.standard(request)
        }.use { fake ->
            val db = LingjiDesktopDb(dir.resolve("tool-names.db").toFile())
            val extras = DesktopAgentExtras(AgentExtrasRepository(db))
            try {
                extras.saveServer(name = "中文服务器", url = fake.url)
                extras.refreshEnabled()
                val mapped = extras.tools(InMemoryImageStore()).map { it.name }
                assertEquals(names.size, mapped.distinct().size)
                assertTrue(mapped.all { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) })
            } finally { extras.close(); db.close() }
        }
    }

    @Test fun `local fake disabling during handshake cannot resurrect connection or swallow cancellation`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        FakeMcp { exchange, request ->
            if (request.method == "initialize") { started.countDown(); release.await(5, TimeUnit.SECONDS) }
            exchange.standard(request)
        }.use { fake ->
            val db = LingjiDesktopDb(dir.resolve("race.db").toFile())
            val extras = DesktopAgentExtras(AgentExtrasRepository(db))
            try {
                val server = extras.saveServer(name = "delayed local fake", url = fake.url)
                val connection = async { extras.connect(server.id) }
                assertTrue(withContext(Dispatchers.IO) { started.await(3, TimeUnit.SECONDS) })
                extras.setServerEnabled(server.id, false)
                release.countDown()
                withTimeout(2_000) { connection.join() }
                assertTrue(connection.isCancelled)
                assertTrue(extras.tools(InMemoryImageStore()).isEmpty())
                assertFalse(extras.states.value.containsKey(server.id))
            } finally { release.countDown(); extras.close(); db.close() }
        }
    }

    private data class Request(val body: JsonObject, val authorization: String?, val session: String?, val version: String?, val accept: String) {
        val method: String get() = body.get("method").asString
        val id: Int get() = body.get("id").asInt
    }

    private class FakeMcp(handler: (HttpExchange, Request) -> Unit) : AutoCloseable {
        val requests = CopyOnWriteArrayList<Request>()
        private val executor = Executors.newCachedThreadPool { Thread(it, "local-fake-mcp-test").apply { isDaemon = true } }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@FakeMcp.executor
            createContext("/mcp") { exchange ->
                try {
                    val request = Request(JsonParser.parseString(exchange.requestBody.bufferedReader().use { it.readText() }).asJsonObject,
                        exchange.requestHeaders.getFirst("Authorization"), exchange.requestHeaders.getFirst("Mcp-Session-Id"),
                        exchange.requestHeaders.getFirst("MCP-Protocol-Version"), exchange.requestHeaders.getFirst("Accept").orEmpty())
                    requests += request
                    handler(exchange, request)
                } catch (_: IOException) {
                    // 假服务测试取消/提前读取完成时，客户端允许主动关闭 socket。
                } finally { exchange.close() }
            }
            start()
        }
        val url = "http://127.0.0.1:${server.address.port}/mcp"
        override fun close() { server.stop(0); executor.shutdownNow() }
    }

    private fun HttpExchange.standard(request: Request) {
        when (request.method) {
            "initialize" -> {
                responseHeaders.add("Mcp-Session-Id", "fake-session")
                json(request, """{"protocolVersion":"2025-03-26","capabilities":{"tools":{}},"serverInfo":{"name":"local-fake-mcp"}}""")
            }
            "notifications/initialized" -> sendResponseHeaders(202, -1)
            "tools/list" -> json(request, """{"tools":[{"name":"echo","description":"local fake tool","inputSchema":{"type":"object","properties":{}}}]}""")
            else -> json(request, """{"content":[{"type":"text","text":"local fake result"}]}""")
        }
    }
    private fun HttpExchange.json(request: Request, result: String) = text("application/json", """{"jsonrpc":"2.0","id":${request.id},"result":$result}""")
    private fun HttpExchange.text(contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        responseHeaders.add("Content-Type", contentType)
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
