package com.lingji.desktop.data.remote

import com.lingji.core.model.APIProvider
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 仅使用 loopback 临时端口的 mock HTTP fixture，不访问真实供应商，不认证线上接口。 */
class ProviderBalanceServiceTest {
    @Test
    fun `mock DeepSeek preserves base path bearer and shared balance formatting`() = runBlocking<Unit> {
        MockBalanceServer { exchange ->
            exchange.json(
                """{"is_available":false,"balance_infos":[
                    {"currency":"CNY","total_balance":"12.50","topped_up_balance":"10.00","granted_balance":"2.50"},
                    {"currency":"USD","total_balance":"1.20"}
                ]}"""
            )
        }.use { mock ->
            val result = service().query(APIProvider.DEEPSEEK, "${mock.url}/gateway/v1///", LITERAL_KEY)
            assertEquals("账户余额不可用 · ¥12.50（充值 ¥10.00 + 赠金 ¥2.50）；\$1.20", result.getOrThrow())
            val request = mock.requests.single()
            assertEquals("GET", request.method)
            assertEquals("/gateway/v1/user/balance", request.path)
            assertEquals("Bearer $LITERAL_KEY", request.authorization)
            assertNull(request.apiKey)
            assertEquals("application/json", request.accept)
        }
    }

    @Test
    fun `mock MiMo uses api-key and shared cash gift credit frozen formatting`() = runBlocking<Unit> {
        MockBalanceServer { exchange ->
            exchange.json(
                """{"is_available":true,"balance_infos":[{"currency":"CNY","total_available":"21.00",
                    "cash_balance":"10.00","gift_balance":"5.00","credit_available":"6.00","frozen_balance":"2.00"}]}"""
            )
        }.use { mock ->
            val result = service().query(APIProvider.XIAOMI, "${mock.url}/v1/", LITERAL_KEY)
            assertEquals("¥21.00（现金 ¥10.00 + 赠金 ¥5.00 + 授信 ¥6.00），冻结 ¥2.00", result.getOrThrow())
            val request = mock.requests.single()
            assertEquals("GET", request.method)
            assertEquals("/v1/platform/balance", request.path)
            assertEquals(LITERAL_KEY, request.apiKey)
            assertNull(request.authorization)
        }
    }

    @Test
    fun `mock resolves both environment forms once per request and sends value unchanged`() = runBlocking<Unit> {
        // 故意让变量值看起来像另一个引用，验证不会递归解析或发送打码值。
        val value = "env:NOT_ANOTHER_LOOKUP+/=mock-value"
        val lookups = mutableListOf<String>()
        val balance = service {
            lookups += it
            if (it == "BALANCE_MOCK_KEY") value else error("不应递归查找")
        }
        MockBalanceServer { it.json("{}") }.use { mock ->
            val references = listOf("env:BALANCE_MOCK_KEY", "\${BALANCE_MOCK_KEY}")
            for (reference in references) {
                assertEquals("余额信息为空", balance.query(APIProvider.DEEPSEEK, mock.url, reference).getOrThrow())
            }
            assertEquals(listOf("BALANCE_MOCK_KEY", "BALANCE_MOCK_KEY"), lookups)
            assertTrue(mock.requests.all { it.authorization == "Bearer $value" })
        }
    }

    @Test
    fun `mock missing balance stays empty rather than inventing balance or usage`() = runBlocking<Unit> {
        for (provider in listOf(APIProvider.DEEPSEEK, APIProvider.XIAOMI)) {
            for (body in listOf("{}", """{"balance_infos":[]}""")) {
                MockBalanceServer { it.json(body) }.use { mock ->
                    assertEquals("余额信息为空", service().query(provider, mock.url, LITERAL_KEY).getOrThrow())
                }
            }
        }
    }

    @Test
    fun `unsupported providers never resolve credentials or send a mock request`() = runBlocking<Unit> {
        val lookupCalled = AtomicBoolean(false)
        val balance = service { lookupCalled.set(true); RESOLVED_KEY }
        MockBalanceServer { it.json("{}") }.use { mock ->
            for (provider in APIProvider.entries.filter { it != APIProvider.DEEPSEEK && it != APIProvider.XIAOMI }) {
                val message = safeFailure(balance.query(provider, mock.url, ENV_REFERENCE))
                assertTrue(message.contains("暂不支持余额查询"))
            }
            assertFalse(lookupCalled.get())
            assertTrue(mock.requests.isEmpty())
        }
    }

    @Test
    fun `blank key and missing empty or malformed env reference fail before mock request`() = runBlocking<Unit> {
        MockBalanceServer { it.json("{}") }.use { mock ->
            for (key in listOf("", " \t\n")) {
                assertTrue(safeFailure(service().query(APIProvider.DEEPSEEK, mock.url, key)).contains("请先填写 API Key"))
            }
            for (value in listOf(null, "", "   ")) {
                val balance = service { value }
                for (reference in listOf(ENV_REFERENCE, "\${BALANCE_MOCK_KEY}", "env:", "\${}")) {
                    val message = safeFailure(balance.query(APIProvider.DEEPSEEK, mock.url, reference), reference)
                    assertTrue(message.contains("环境变量"))
                }
            }
            assertTrue(mock.requests.isEmpty())
        }
    }

    @Test
    fun `mock HTTP errors expose status and safe hints but never echoed response or credentials`() = runBlocking<Unit> {
        for (status in listOf(400, 401, 403, 429, 500, 503)) {
            MockBalanceServer { exchange ->
                exchange.json("""{"error":{"message":"$ENV_REFERENCE $RESOLVED_KEY server-private-detail"}}""", status)
            }.use { mock ->
                val result = service { RESOLVED_KEY }.query(APIProvider.DEEPSEEK, mock.url, ENV_REFERENCE)
                val message = safeFailure(result)
                assertTrue(message.contains("HTTP $status"))
                assertFalse(message.contains("server-private-detail"))
            }
        }
        MockBalanceServer { it.json("""{"message":"$LITERAL_KEY server-private-detail"}""", 401) }.use { mock ->
            assertTrue(safeFailure(service().query(APIProvider.XIAOMI, mock.url, LITERAL_KEY)).contains("HTTP 401"))
        }
    }

    @Test
    fun `mock invalid JSON is rejected without exposing parser inputs or causes`() = runBlocking<Unit> {
        for (body in listOf("", "null", "[]", "not-json $RESOLVED_KEY", "{\"$RESOLVED_KEY\":", "{} {}", "{'x':1}")) {
            MockBalanceServer { it.json(body) }.use { mock ->
                val message = safeFailure(service { RESOLVED_KEY }.query(APIProvider.DEEPSEEK, mock.url, ENV_REFERENCE))
                assertTrue(message.contains("JSON"))
            }
        }
    }

    @Test
    fun `mock successful balance fields cannot echo literal or resolved credentials`() = runBlocking<Unit> {
        for (provider in listOf(APIProvider.DEEPSEEK, APIProvider.XIAOMI)) {
            MockBalanceServer { exchange ->
                // JSON 转义还原后也必须脱敏，而非只在原始 body 上查找。
                val escapedKey = RESOLVED_KEY.replace("m", "\\u006d")
                exchange.json(
                    """{"balance_infos":[{"currency":"CNY","total_balance":"$escapedKey $ENV_REFERENCE",
                        "total_available":"$escapedKey $ENV_REFERENCE","gift_balance":"$escapedKey"}]}"""
                )
            }.use { mock ->
                val text = service { RESOLVED_KEY }.query(provider, mock.url, ENV_REFERENCE).getOrThrow()
                assertFalse(text.contains(RESOLVED_KEY))
                assertFalse(text.contains(ENV_REFERENCE))
                assertTrue(text.contains("***"))
            }
        }
        MockBalanceServer { it.json("""{"balance_infos":[{"total_balance":"$LITERAL_KEY"}]}""") }.use { mock ->
            val text = service().query(APIProvider.DEEPSEEK, mock.url, LITERAL_KEY).getOrThrow()
            assertFalse(text.contains(LITERAL_KEY))
        }
    }

    @Test
    fun `mock body exactly one MiB is accepted`() = runBlocking<Unit> {
        val json = """{"balance_infos":[]}"""
        val body = json + " ".repeat(MAX_BODY_BYTES - json.toByteArray().size)
        MockBalanceServer { it.json(body) }.use { mock ->
            assertEquals("余额信息为空", service().query(APIProvider.DEEPSEEK, mock.url, LITERAL_KEY).getOrThrow())
        }
    }

    @Test
    fun `mock oversized declared length is rejected without waiting for body`() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        MockBalanceServer { exchange ->
            exchange.sendResponseHeaders(200, MAX_BODY_BYTES.toLong() + 1)
            exchange.responseBody.flush()
            release.await(10, TimeUnit.SECONDS)
        }.use { mock ->
            try {
                val message = safeFailure(withTimeout(5_000) { service().query(APIProvider.DEEPSEEK, mock.url, LITERAL_KEY) })
                assertTrue(message.contains("1 MiB"))
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `mock chunked body is byte limited before EOF even for multibyte UTF-8`() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        // 字符数小于 1 MiB，UTF-8 字节数大于 1 MiB，且不发送结束块。
        val body = """{"unused":"${"界".repeat(MAX_BODY_BYTES / 3 + 1)}"}""".toByteArray()
        MockBalanceServer { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write(body)
            exchange.responseBody.flush()
            release.await(10, TimeUnit.SECONDS)
        }.use { mock ->
            try {
                val message = safeFailure(withTimeout(5_000) { service().query(APIProvider.XIAOMI, mock.url, LITERAL_KEY) })
                assertTrue(message.contains("1 MiB"))
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `mock redirects never forward credentials or reveal Location`() = runBlocking<Unit> {
        MockBalanceServer { it.json("{}") }.use { destination ->
            for (status in listOf(301, 302, 303, 307, 308)) {
                MockBalanceServer { exchange ->
                    exchange.responseHeaders.add("Location", "${destination.url}/capture?key=$RESOLVED_KEY")
                    exchange.json("""{"message":"$ENV_REFERENCE $RESOLVED_KEY"}""", status)
                }.use { origin ->
                    val message = safeFailure(service { RESOLVED_KEY }.query(APIProvider.XIAOMI, origin.url, ENV_REFERENCE))
                    assertTrue(message.contains("HTTP $status"))
                    assertTrue(message.contains("不允许重定向"))
                    assertFalse(message.contains(destination.url))
                }
            }
            assertTrue(destination.requests.isEmpty())
        }
    }

    @Test
    fun `invalid URLs and header credentials fail safely before any mock request`() = runBlocking<Unit> {
        MockBalanceServer { it.json("{}") }.use { mock ->
            val port = mock.url.substringAfterLast(':')
            for (url in listOf(
                "file:///mock-only", "ftp://127.0.0.1:$port", "//127.0.0.1:$port",
                "http://$LITERAL_KEY:password@127.0.0.1:$port", "${mock.url}?key=$LITERAL_KEY",
                "${mock.url}#$LITERAL_KEY", "http://[invalid-$LITERAL_KEY", "http://127.0.0.1:99999"
            )) {
                assertTrue(safeFailure(service().query(APIProvider.DEEPSEEK, url, LITERAL_KEY)).contains("HTTP(S)"))
            }
            val invalidKey = "$LITERAL_KEY\r\nX-Echo: $RESOLVED_KEY"
            safeFailure(service().query(APIProvider.DEEPSEEK, mock.url, invalidKey))
            // HttpRequest 的非法 Header 异常也不能作为 cause 流出。
            safeFailure(service().query(APIProvider.DEEPSEEK, mock.url, "${LITERAL_KEY}密钥"))
            assertTrue(mock.requests.isEmpty())
        }
    }

    @Test
    fun `environment lookup exception is replaced instead of retaining secret cause`() = runBlocking<Unit> {
        MockBalanceServer { it.json("{}") }.use { mock ->
            val balance = service { throw IllegalStateException("$ENV_REFERENCE $RESOLVED_KEY") }
            safeFailure(balance.query(APIProvider.DEEPSEEK, mock.url, ENV_REFERENCE))
            assertTrue(mock.requests.isEmpty())
        }
    }

    @Test
    fun `mock timeout covers both response headers and an unfinished body`() = runBlocking<Unit> {
        for (sendHeaders in listOf(false, true)) {
            val release = CountDownLatch(1)
            MockBalanceServer { exchange ->
                if (sendHeaders) {
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.write("{".toByteArray())
                    exchange.responseBody.flush()
                }
                release.await(10, TimeUnit.SECONDS)
            }.use { mock ->
                try {
                    val balance = ProviderBalanceService(requestTimeoutMillis = 1_000)
                    val message = safeFailure(withTimeout(5_000) { balance.query(APIProvider.DEEPSEEK, mock.url, LITERAL_KEY) })
                    assertTrue(message.contains("超时"))
                    assertEquals(1, mock.requests.size)
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun `mock cancellation rethrows and closes network before headers and during body`() = runBlocking<Unit> {
        for (sendHeaders in listOf(false, true)) {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val disconnected = CountDownLatch(1)
            val cancellationSeen = AtomicBoolean(false)
            val resultReturned = AtomicBoolean(false)
            MockBalanceServer { exchange ->
                try {
                    if (sendHeaders) {
                        exchange.sendResponseHeaders(200, 0)
                        exchange.responseBody.write("{".toByteArray())
                        exchange.responseBody.flush()
                    }
                    started.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    if (!sendHeaders) exchange.sendResponseHeaders(200, 0)
                    // 总量低于限制；必须因取消断开，不能靠超限或正常 EOF 假装中止了网络。
                    val chunk = ByteArray(8 * 1024) { ' '.code.toByte() }
                    repeat(64) {
                        exchange.responseBody.write(chunk)
                        exchange.responseBody.flush()
                    }
                } catch (_: IOException) {
                    disconnected.countDown()
                }
            }.use { mock ->
                try {
                    val balance = ProviderBalanceService(requestTimeoutMillis = 30_000)
                    val pending = async {
                        try {
                            balance.query(APIProvider.DEEPSEEK, mock.url, LITERAL_KEY)
                            resultReturned.set(true)
                        } catch (e: CancellationException) {
                            cancellationSeen.set(true)
                            throw e
                        }
                    }
                    assertTrue(withContext(Dispatchers.IO) { started.await(3, TimeUnit.SECONDS) })
                    withTimeout(2_000) { pending.cancelAndJoin() }
                    assertTrue(cancellationSeen.get())
                    assertFalse(resultReturned.get())
                    release.countDown()
                    assertTrue(withContext(Dispatchers.IO) { disconnected.await(3, TimeUnit.SECONDS) })
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun `caller timeout is cancellation rather than a failed Result`() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        MockBalanceServer { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write("{".toByteArray())
            exchange.responseBody.flush()
            release.await(10, TimeUnit.SECONDS)
        }.use { mock ->
            try {
                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(500) { service().query(APIProvider.DEEPSEEK, mock.url, LITERAL_KEY) }
                }
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `injected client cannot enable redirects or omit connection timeout`() {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.ALWAYS).build().use { client ->
            assertFailsWith<IllegalArgumentException> { ProviderBalanceService(client = client) }
        }
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build().use { client ->
            assertFailsWith<IllegalArgumentException> { ProviderBalanceService(client = client) }
        }
        assertFailsWith<IllegalArgumentException> { ProviderBalanceService(requestTimeoutMillis = 0) }
    }

    private data class MockRequest(
        val method: String,
        val path: String,
        val authorization: String?,
        val apiKey: String?,
        val accept: String?,
    )

    private class MockBalanceServer(handler: (HttpExchange) -> Unit) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool { task ->
            Thread(task, "mock-provider-balance").apply { isDaemon = true }
        }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = CopyOnWriteArrayList<MockRequest>()
        val url: String get() = "http://127.0.0.1:${server.address.port}"

        init {
            server.executor = executor
            server.createContext("/") { exchange ->
                try {
                    exchange.use {
                        requests += MockRequest(
                            exchange.requestMethod,
                            exchange.requestURI.path,
                            exchange.requestHeaders.getFirst("Authorization"),
                            exchange.requestHeaders.getFirst("api-key"),
                            exchange.requestHeaders.getFirst("Accept"),
                        )
                        handler(exchange)
                    }
                } catch (_: IOException) {
                    // 拒绝响应、超限和取消都可能主动关闭 mock 的 socket。
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            server.start()
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private companion object {
        const val MAX_BODY_BYTES = 1024 * 1024
        const val LITERAL_KEY = "mock-literal-balance-secret"
        const val RESOLVED_KEY = "mock-resolved-balance-secret"
        const val ENV_REFERENCE = "env:BALANCE_MOCK_KEY"

        fun service(lookup: (String) -> String? = { null }) = ProviderBalanceService(
            requestTimeoutMillis = 3_000,
            environmentLookup = lookup,
        )

        fun HttpExchange.json(body: String, status: Int = 200) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) responseBody.write(bytes)
        }

        fun safeFailure(result: Result<String>, vararg extraSecrets: String): String {
            assertTrue(result.isFailure)
            val error = assertNotNull(result.exceptionOrNull())
            val trace = error.stackTraceToString()
            for (secret in listOf(LITERAL_KEY, RESOLVED_KEY, ENV_REFERENCE) + extraSecrets) {
                if (secret.isNotEmpty()) assertFalse(trace.contains(secret), "失败结果不得包含 mock 凭据")
            }
            assertNull(error.cause)
            assertTrue(error.suppressed.isEmpty())
            return assertNotNull(error.message).also { assertTrue(it.isNotBlank()) }
        }
    }
}
