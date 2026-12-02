package com.lingji.core.llm

import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import com.lingji.core.model.ThinkingLevel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApiKeyEnvTest {

    private lateinit var server: MockWebServer
    private val env = mutableMapOf("LINGJI_UNIT_KEY" to "sk-unit-1")
    private val service = LLMService { name -> env[name] }

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun settings(apiKey: String) = AISettings(
        provider = APIProvider.OPENAI,
        baseUrl = server.url("/v1").toString().trimEnd('/'),
        apiKey = apiKey,
        modelName = "mock-model",
        thinkingLevel = ThinkingLevel.OFF,
    )

    private fun enqueueOk() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"pong"}}]}""")
        )
    }

    @Test
    fun `parse supports env prefix and braced form`() {
        assertEquals(ApiKeyEnv.Reference("NAME", "env:NAME"), ApiKeyEnv.parse("env:NAME"))
        assertEquals(ApiKeyEnv.Reference("NAME", "ENV:NAME"), ApiKeyEnv.parse("ENV:NAME"))
        assertEquals(ApiKeyEnv.Reference("NAME", "\${NAME}"), ApiKeyEnv.parse(" \${NAME} "))
        assertNull(ApiKeyEnv.parse("sk-literal-key"))
        assertNull(ApiKeyEnv.parse("token-env:NAME"))
        assertTrue(ApiKeyEnv.isReference("env:NAME"))
        assertFalse(ApiKeyEnv.isReference("sk-xxx"))
    }

    @Test
    fun `resolve reads variable and leaves literals untouched`() {
        assertEquals("sk-unit-1", ApiKeyEnv.resolve("env:LINGJI_UNIT_KEY") { env[it] })
        assertEquals("sk-unit-1", ApiKeyEnv.resolve("\${LINGJI_UNIT_KEY}") { env[it] })
        assertEquals("sk-literal", ApiKeyEnv.resolve("sk-literal") { env[it] })
    }

    @Test
    fun `resolve reports missing blank and nameless references`() {
        val missing = assertFailsWith<ApiKeyEnv.ResolveException> {
            ApiKeyEnv.resolve("env:LINGJI_MISSING_X") { null }
        }
        assertEquals("LINGJI_MISSING_X", missing.variableName)
        assertTrue(missing.message.orEmpty().contains("不存在"))
        assertTrue(missing.message.orEmpty().contains("LINGJI_MISSING_X"))

        val blank = assertFailsWith<ApiKeyEnv.ResolveException> {
            ApiKeyEnv.resolve("\${LINGJI_BLANK_X}") { "   " }
        }
        assertTrue(blank.message.orEmpty().contains("为空"))
        assertTrue(blank.message.orEmpty().contains("LINGJI_BLANK_X"))

        val nameless = assertFailsWith<ApiKeyEnv.ResolveException> {
            ApiKeyEnv.resolve("env:") { null }
        }
        assertTrue(nameless.message.orEmpty().contains("缺少变量名"))
    }

    @Test
    fun `mask never exposes literal keys`() {
        assertEquals("***", ApiKeyEnv.mask("sk-secret-value"))
        assertEquals("env:NAME", ApiKeyEnv.mask("env:NAME"))
        assertEquals("\${NAME}", ApiKeyEnv.mask("\${NAME}"))
        assertEquals("（空）", ApiKeyEnv.mask(""))
    }

    @Test
    fun `llm service resolves reference on every request`() = runBlocking {
        val settings = settings("env:LINGJI_UNIT_KEY")

        enqueueOk()
        service.generate("PING", settings)
        val first = server.takeRequest()
        assertEquals("Bearer sk-unit-1", first.getHeader("Authorization"))

        // 同一份设置对象、不重新保存；只改环境变量值，下一次请求应立即使用新值
        env["LINGJI_UNIT_KEY"] = "sk-unit-2"
        enqueueOk()
        service.generate("PING", settings)
        val second = server.takeRequest()
        assertEquals("Bearer sk-unit-2", second.getHeader("Authorization"))

        // 设置本身始终保留引用字符串
        assertEquals("env:LINGJI_UNIT_KEY", settings.apiKey)
    }

    @Test
    fun `missing variable fails ping without sending a request`() = runBlocking {
        val settings = settings("\${LINGJI_MISSING_KEY}")
        val (ok, message) = service.testConnection(settings)

        assertFalse(ok)
        assertTrue(message.contains("LINGJI_MISSING_KEY"))
        assertTrue(message.contains("不存在"))
        assertEquals(0, server.requestCount)
    }
}
