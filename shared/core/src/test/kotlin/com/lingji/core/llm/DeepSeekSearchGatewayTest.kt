package com.lingji.core.llm

import com.google.gson.JsonParser
import com.lingji.agent.search.DeepSeekWebSearch
import com.lingji.agent.search.WebSearchGateway
import com.lingji.agent.search.WebSearchOutcome
import com.lingji.agent.search.WebSearchQuery
import com.lingji.agent.search.WebSearchResult
import com.lingji.agent.search.WebSearchTool
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 路径二的落地：Search 接口的 HTTP 形态 + `web_search` 工具回流给模型的文本。
 *
 * 用 MockWebServer 断言真实请求（路径、鉴权头、请求体字段），
 * 不依赖供应商在线，也不会真的产生搜索计费。
 */
class DeepSeekSearchGatewayTest {

    private lateinit var server: MockWebServer

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun gateway() = DeepSeekSearchGateway(server.url("/").toString().trimEnd('/'))

    private fun baseUrl() = server.url("/").toString().trimEnd('/')

    private val searchBody = """
        {"results":[
          {"title":"DeepSeek 发布新模型","url":"https://news.example/a","snippet":"短摘要",
           "summary":"适合模型阅读的长摘要内容","site_name":"news.example","date":"2026-12-04T08:00:00Z"}
        ]}
    """.trimIndent()

    @Test
    fun `搜索请求走文档规定的路径与鉴权头`() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(searchBody))

        val outcome = gateway().search("sk-test-key-000000", WebSearchQuery(query = "DeepSeek 新模型", count = 3))

        assertTrue(outcome is WebSearchOutcome.Success)
        val recorded = server.takeRequest()
        assertEquals("/v1/tools/search", recorded.path)
        assertEquals("POST", recorded.method)
        assertEquals("Bearer sk-test-key-000000", recorded.getHeader("Authorization"))
        assertTrue(recorded.getHeader("Content-Type").orEmpty().startsWith("application/json"))
        val body = JsonParser.parseString(recorded.body.readUtf8()).asJsonObject
        assertEquals("DeepSeek 新模型", body.get("query").asString)
        assertEquals(3, body.get("count").asInt)
    }

    @Test
    fun `成功响应归一化成可引用的结果列表`() = runBlocking {
        server.enqueue(MockResponse().setBody(searchBody))

        val outcome = gateway().search("sk-test-key-000000", WebSearchQuery(query = "DeepSeek"))

        val results = (outcome as WebSearchOutcome.Success).results
        assertEquals(1, results.size)
        assertEquals("https://news.example/a", results.first().url)
        assertEquals("适合模型阅读的长摘要内容", results.first().summary)
    }

    @Test
    fun `余额不足按不可重试失败并给出充值提示`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(402)
                .setBody("""{"error":{"message":"Insufficient Balance","code":"insufficient_credit"}}""")
        )

        val outcome = gateway().search("sk-test-key-000000", WebSearchQuery(query = "天气"))

        val failure = outcome as WebSearchOutcome.Failure
        assertEquals(402, failure.httpStatus)
        assertFalse(failure.retryable)
        assertTrue(failure.message.contains("充值"))
        assertTrue(failure.message.contains("Insufficient Balance"))
    }

    @Test
    fun `限流按可重试失败`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("{}"))

        val failure = gateway().search("sk-test-key-000000", WebSearchQuery(query = "天气")) as WebSearchOutcome.Failure

        assertEquals(429, failure.httpStatus)
        assertTrue(failure.retryable)
    }

    @Test
    fun `200 带 error 体也算失败`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"error":{"message":"Authentication Fails"}}"""))

        val failure = gateway().search("bad-key", WebSearchQuery(query = "天气")) as WebSearchOutcome.Failure

        assertEquals("Authentication Fails", failure.message)
    }

    @Test
    fun `空白搜索词不发请求`() = runBlocking {
        val failure = gateway().search("sk-test-key-000000", WebSearchQuery(query = "   ")) as WebSearchOutcome.Failure

        assertEquals(0, server.requestCount)
        assertTrue(failure.message.contains("搜索词"))
    }

    @Test
    fun `连接测试只打一次最小搜索，失败时返回可读原因`() = runBlocking {
        server.enqueue(MockResponse().setBody(searchBody))
        assertNull(gateway().probe("sk-test-key-000000"))
        assertEquals(
            1,
            JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject.get("count").asInt
        )

        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad key"}}"""))
        val probeFailure = gateway().probe("bad-key")

        assertTrue(probeFailure != null && probeFailure.contains("API Key"), probeFailure.orEmpty())
    }

    @Test
    fun `端点已含搜索路径时不重复拼接`() {
        val endpoint = "${baseUrl()}/v1/tools/search/"

        val withSlash = DeepSeekSearchGateway.resolveEndpoint(endpoint)
        val plain = DeepSeekSearchGateway.resolveEndpoint("https://api.deepseek.com")

        assertTrue(withSlash.endsWith("/v1/tools/search"))
        assertEquals("https://api.deepseek.com/v1/tools/search", plain)
        assertEquals(
            "https://api.deepseek.com/v1/tools/search",
            DeepSeekSearchGateway.resolveEndpoint("https://api.deepseek.com/")
        )
    }

    // ── web_search 工具：把网关结果回流成模型可读的 tool 消息 ──

    @Test
    fun `工具把搜索命中编排成带编号的引用材料`() = runBlocking {
        val gateway = FakeGateway(
            WebSearchOutcome.Success(
                listOf(WebSearchResult(title = "官方公告", url = "https://d.example/1", summary = "发布了新版本"))
            )
        )
        val tool = WebSearchTool(gateway = gateway, apiKeyProvider = { "sk-test-key-000000" })

        val result = tool.execute(params("""{"query":"DeepSeek 新版本","count":"2"}"""))

        assertTrue(result.contains("[1] 官方公告"))
        // 模型常把条数写成字符串，工具要能吃下
        assertEquals(2, gateway.lastQuery?.count)
        assertEquals(DeepSeekWebSearch.PROXY_TOOL_NAME, tool.name)
    }

    @Test
    fun `工具在没有 Key 时直接失败并指路设置页`() = runBlocking {
        val gateway = FakeGateway(WebSearchOutcome.Success(emptyList()))
        val tool = WebSearchTool(gateway = gateway, apiKeyProvider = { "" })

        val result = tool.execute(params("""{"query":"任意问题"}"""))

        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("INVALID_PARAMETER"))
        assertTrue(result.contains("设置"))
        assertEquals(null, gateway.lastQuery)
    }

    @Test
    fun `工具把搜索失败转成结构化错误并说明能否重试`() = runBlocking {
        val gateway = FakeGateway(WebSearchOutcome.Failure("搜索请求过于频繁", httpStatus = 429, retryable = true))
        val tool = WebSearchTool(gateway = gateway, apiKeyProvider = { "sk-test-key-000000" })

        val result = tool.execute(params("""{"query":"天气"}"""))

        assertTrue(result.contains("EXECUTION_FAILED"))
        assertTrue(result.contains("\"retryable\":true"))
    }

    @Test
    fun `工具拦住超长搜索词，不消耗搜索配额`() = runBlocking {
        val gateway = FakeGateway(WebSearchOutcome.Success(emptyList()))
        val tool = WebSearchTool(gateway = gateway, apiKeyProvider = { "sk-test-key-000000" })

        val result = tool.execute(params("""{"query":"${"字".repeat(200)}"}"""))

        assertTrue(result.contains("INVALID_PARAMETER"))
        assertEquals(null, gateway.lastQuery)
    }

    @Test
    fun `缺少 query 参数时返回缺参错误`() = runBlocking {
        val tool = WebSearchTool(
            gateway = FakeGateway(WebSearchOutcome.Success(emptyList())),
            apiKeyProvider = { "sk-test-key-000000" }
        )

        val result = tool.execute(params("{}"))

        assertTrue(result.contains("MISSING_PARAMETER"))
    }

    private fun params(json: String) = JsonParser.parseString(json).asJsonObject

    private class FakeGateway(private val outcome: WebSearchOutcome) : WebSearchGateway {
        var lastQuery: WebSearchQuery? = null

        override suspend fun search(apiKey: String, query: WebSearchQuery): WebSearchOutcome {
            lastQuery = query
            return outcome
        }

        override suspend fun probe(apiKey: String): String? = null
    }
}
