package com.lingji.core.llm

import com.google.gson.JsonParser
import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import com.lingji.core.model.ThinkingLevel
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LLMRequestTest {

    private lateinit var server: MockWebServer
    private val service = LLMService()

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun okResponse() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"pong"}}]}""")
        )
    }

    private fun settings(baseUrl: String, provider: APIProvider = APIProvider.OPENAI) = AISettings(
        provider = provider,
        baseUrl = baseUrl,
        apiKey = "test-key",
        modelName = "gpt-6-astra",
        thinkingLevel = ThinkingLevel.HIGH
    )

    @Test
    fun `openai chat request appends chat completions and carries auth`() = runBlocking {
        okResponse()
        val base = server.url("/v1").toString().trimEnd('/')

        val answer = service.generate("PING", settings(base))

        assertEquals("pong", answer)
        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer test-key", recorded.getHeader("Authorization"))
        val body = JsonParser.parseString(recorded.body.readUtf8()).asJsonObject
        assertEquals("gpt-6-astra", body.get("model").asString)
        assertEquals("high", body.get("reasoning_effort").asString)
        val messages = body.getAsJsonArray("messages")
        assertEquals("system", messages[0].asJsonObject.get("role").asString)
        assertEquals("PING", messages[1].asJsonObject.get("content").asString)
    }

    @Test
    fun `base url ending with responses is used as-is`() = runBlocking {
        okResponse()
        val base = server.url("/responses").toString()

        service.generate("PING", settings(base))

        val recorded = server.takeRequest()
        assertEquals("/responses", recorded.path)
        val body = JsonParser.parseString(recorded.body.readUtf8()).asJsonObject
        assertEquals("gpt-6-astra", body.get("model").asString)
        assertTrue(body.has("messages"))
    }

    @Test
    fun `mimo provider uses api-key header`() = runBlocking {
        okResponse()
        val base = server.url("/v1").toString().trimEnd('/')

        service.generate("PING", settings(base, APIProvider.XIAOMI))

        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("test-key", recorded.getHeader("api-key"))
        assertEquals(null, recorded.getHeader("Authorization"))
    }
}
