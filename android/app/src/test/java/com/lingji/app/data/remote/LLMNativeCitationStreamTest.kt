package com.lingji.app.data.remote

import com.google.gson.JsonArray
import com.lingji.app.data.remote.models.ChatMessage
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.APIProvider
import com.lingji.agent.search.WebCitations
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * DeepSeek 原生联网（路径一）的引用注解：安卓这份 chunk 解析要能在
 * 「带 finish_reason 的最后一个 chunk 的 delta」里把 `annotations` 捞出来。
 *
 * 与桌面端 `LLMNativeCitationStreamTest` 成对——两端的 [LLMService.streamChatWithTools]
 * 是各自实现、共享同一套下游结构（`WebCitations` / `AgentTurnTrace`），所以各自都要有一条
 * 把线上形状固定下来的测试。形状变了会先在这里红，而不是等真机上发现引用不见了。
 */
class LLMNativeCitationStreamTest {

    private lateinit var server: MockWebServer
    private val service = LLMService()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun settings() = AISettings(
        provider = APIProvider.OPENAI,
        baseUrl = server.url("/v1").toString().trimEnd('/'),
        apiKey = "stub-key",
        modelName = "stub-model"
    )

    private fun sse(vararg chunks: String): String =
        chunks.joinToString(separator = "") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private class Result(val response: com.lingji.app.data.remote.models.ChatResponse, val tokens: List<String>)

    private fun stream(body: String): Result {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body))
        val tokens = mutableListOf<String>()
        val response = runBlocking {
            service.streamChatWithTools(
                messages = listOf(ChatMessage("user", "冰岛人口多少")),
                tools = JsonArray(),
                settings = settings(),
                onToken = { tokens.add(it) },
                onReasoning = { }
            )
        }
        return Result(response, tokens)
    }

    @Test
    fun annotationsOnFinalChunkSurviveIntoMessage() {
        val body = sse(
            """{"choices":[{"index":0,"delta":{"content":"冰岛"}}]}""",
            """{"choices":[{"index":0,"delta":{"content":"人口约 39 万。"}}]}""",
            """{"choices":[{"index":0,"delta":{"annotations":[""" +
                """{"type":"url_citation","url_citation":{"url":"https://stats.example","title":"冰岛统计局"}},""" +
                """{"type":"url_citation","url_citation":{"url":"file:///etc/passwd","title":"不该出现"}},""" +
                """{"type":"something_else"}],"finish_reason":"stop"}}]}"""
        )

        val outcome = stream(body)
        val message = outcome.response.choices?.firstOrNull()?.message

        assertEquals(listOf("冰岛", "人口约 39 万。"), outcome.tokens)
        assertEquals("冰岛人口约 39 万。", message?.content)

        val annotations = message?.annotations.orEmpty()
        assertEquals(2, annotations.size)
        assertEquals("https://stats.example", annotations[0].url_citation?.url)
        assertEquals("冰岛统计局", annotations[0].url_citation?.title)

        val links = WebCitations.fromAnnotations(annotations)
        assertEquals(1, links.size)
        assertEquals("https://stats.example", links[0].url)
        assertEquals(1, links[0].index)
    }

    /** 没有引用的轮次保持原样：字段是 null，不能凭空造出空列表。 */
    @Test
    fun plainStreamCarriesNoAnnotations() {
        val body = sse(
            """{"choices":[{"index":0,"delta":{"content":"嗨"}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
        )

        val outcome = stream(body)

        assertEquals(listOf("嗨"), outcome.tokens)
        assertNull(outcome.response.choices?.firstOrNull()?.message?.annotations)
    }

    /** 异形返回（annotations 不是数组、数组里是垃圾）不能打断这一轮回答。 */
    @Test
    fun malformedAnnotationsDegradeWithoutLosingTheAnswer() {
        val body = sse(
            """{"choices":[{"index":0,"delta":{"content":"正文照旧"}}]}""",
            """{"choices":[{"index":0,"delta":{"annotations":"oops"}}]}""",
            """{"choices":[{"index":0,"delta":{"annotations":[1,"x",{"type":"url_citation"}]},"finish_reason":"stop"}]}"""
        )

        val outcome = stream(body)
        val message = outcome.response.choices?.firstOrNull()?.message

        assertEquals("正文照旧", outcome.tokens.joinToString(""))
        assertTrue(message?.annotations.isNullOrEmpty())
        assertTrue(WebCitations.fromAnnotations(message?.annotations).isEmpty())
    }
}
