package com.lingji.core.llm

import com.google.gson.JsonArray
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.search.WebCitations
import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * DeepSeek 原生联网（路径一）的引用是怎么从流里出来的。
 *
 * [LLMService.streamChatWithTools] 是逐行手撸的 chunk 解析，共享层的
 * `WebCitations` / `AgentTurnTrace` 只吃它交出来的 `ChatMessage.annotations`。
 * 这里用桩服务器把「annotations 只在带 finish_reason 的最后一个 chunk 的 delta 里出现一次」
 * 这个线上形状固定下来：形状变了（换位置、换字段名）这条测试会先红，而不是等到真机上发现引用不见了。
 */
class LLMNativeCitationStreamTest {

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

    private fun settings() = AISettings(
        provider = APIProvider.OPENAI,
        baseUrl = server.url("/v1").toString().trimEnd('/'),
        apiKey = "stub-key",
        modelName = "stub-model"
    )

    /** 按官方文档的形状拼一段 SSE：若干正文 chunk + 带 finish_reason 的收尾 chunk。 */
    private fun sse(vararg chunks: String): String =
        chunks.joinToString(separator = "") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private fun stream(body: String): Pair<com.lingji.agent.llm.ChatResponse, List<String>> {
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
        return response to tokens
    }

    @Test
    fun `annotations on the final chunk survive into the message`() {
        val body = sse(
            """{"choices":[{"index":0,"delta":{"content":"冰岛"}}]}""",
            """{"choices":[{"index":0,"delta":{"content":"人口约 39 万。"}}]}""",
            """{"choices":[{"index":0,"delta":{"annotations":[""" +
                """{"type":"url_citation","url_citation":{"url":"https://stats.example","title":"冰岛统计局"}},""" +
                """{"type":"url_citation","url_citation":{"url":"file:///etc/passwd","title":"不该出现"}},""" +
                """{"type":"something_else"}],"finish_reason":"stop"}}]}"""
        )

        val (response, tokens) = stream(body)
        val message = response.choices?.firstOrNull()?.message

        assertEquals(listOf("冰岛", "人口约 39 万。"), tokens)
        assertEquals("冰岛人口约 39 万。", message?.content)

        // 解析层只按 type 过滤：非 url_citation 丢掉，协议不合法的 URL 留到展示层再筛
        val annotations = message?.annotations.orEmpty()
        assertEquals(2, annotations.size)
        assertEquals("https://stats.example", annotations[0].url_citation?.url)
        assertEquals("冰岛统计局", annotations[0].url_citation?.title)

        val links = WebCitations.fromAnnotations(annotations)
        assertEquals(1, links.size)
        assertEquals("https://stats.example", links[0].url)
        assertEquals("冰岛统计局", links[0].title)
        assertEquals(1, links[0].index)
    }

    /** 没有引用的轮次保持原样：字段是 null，不能凭空造出空列表。 */
    @Test
    fun `plain stream carries no annotations`() {
        val body = sse(
            """{"choices":[{"index":0,"delta":{"content":"嗨"}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
        )

        val (response, tokens) = stream(body)

        assertEquals(listOf("嗨"), tokens)
        assertNull(response.choices?.firstOrNull()?.message?.annotations)
    }

    /** 异形返回（annotations 不是数组、数组里是垃圾）不能打断这一轮回答。 */
    @Test
    fun `malformed annotations degrade to no citations without losing the answer`() {
        val body = sse(
            """{"choices":[{"index":0,"delta":{"content":"正文照旧"}}]}""",
            """{"choices":[{"index":0,"delta":{"annotations":"oops"}}]}""",
            """{"choices":[{"index":0,"delta":{"annotations":[1,"x",{"type":"url_citation"}]},"finish_reason":"stop"}]}"""
        )

        val (response, tokens) = stream(body)
        val message = response.choices?.firstOrNull()?.message

        assertEquals("正文照旧", tokens.joinToString(""))
        assertTrue(message?.annotations.isNullOrEmpty())
        assertTrue(WebCitations.fromAnnotations(message?.annotations).isEmpty())
    }
}
