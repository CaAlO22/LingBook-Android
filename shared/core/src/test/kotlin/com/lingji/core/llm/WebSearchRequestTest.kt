package com.lingji.core.llm

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.search.DeepSeekSearchApi
import com.lingji.agent.search.DeepSeekWebSearch
import com.lingji.agent.search.WebSearchMode
import com.lingji.agent.search.WebSearchQuery
import com.lingji.agent.search.WebSearchResult
import com.lingji.core.llm.models.ChatRequest
import com.lingji.core.llm.strategy.DeepSeekRequestStrategy
import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import com.lingji.core.model.ThinkingLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 两条搜索路径的请求构造单测（安卓与桌面共用同一份共享层判定，这里跑桌面侧的策略）。
 *
 * 路径一：模型支持 DeepSeek 服务端联网（flash 及其旧名）→ `tools` 里声明
 * `{"type":"deepseek_web_search"}`，同一轮里照常带 function tools；搜索不按次计费。
 * 路径二：不支持服务端联网的模型 → 不声明联网工具，改由 `web_search` 工具代跑（按次扣费）。
 * 成本口径：同档位下原生只是省掉按次搜索费，不会因为「换路径」多花一次工具往返的 token，
 * 所以原生可用时必须把收费的 `web_search` 从请求里剔掉。
 */
class WebSearchRequestTest {

    private val strategy = DeepSeekRequestStrategy()

    private fun settings(
        model: String,
        enabled: Boolean,
        searchKey: String = "",
        apiKey: String = "sk-primary-deepseek-key"
    ) = AISettings(
        provider = APIProvider.DEEPSEEK,
        baseUrl = "https://api.deepseek.com",
        apiKey = apiKey,
        modelName = model,
        thinkingLevel = ThinkingLevel.OFF,
        webSearchEnabled = enabled,
        webSearchApiKey = searchKey
    )

    private fun functionTools(vararg names: String): JsonArray = JsonArray().apply {
        names.forEach { name ->
            add(JsonObject().apply {
                addProperty("type", "function")
                add("function", JsonObject().apply { addProperty("name", name) })
            })
        }
    }

    private fun containsNative(tools: JsonArray?): Boolean = tools?.any {
        it.isJsonObject && it.asJsonObject.get("type")?.asString == DeepSeekWebSearch.NATIVE_TOOL_TYPE
    } == true

    private fun functionToolNames(tools: JsonArray?): List<String> =
        tools?.filter { it.isJsonObject && it.asJsonObject.get("type")?.asString == "function" }
            ?.map { it.asJsonObject.getAsJsonObject("function").get("name").asString }
            ?: emptyList()

    // ── 路径判定 ──

    @Test
    fun `白名单 DeepSeek 模型走原生联网工具`() {
        assertEquals(
            WebSearchMode.DEEPSEEK_NATIVE,
            DeepSeekWebSearch.resolveMode("DEEPSEEK", "deepseek-flash", enabled = true)
        )
    }

    @Test
    fun `白名单之外的 DeepSeek 模型走代跑搜索`() {
        assertEquals(
            WebSearchMode.DEEPSEEK_PROXY,
            DeepSeekWebSearch.resolveMode("DEEPSEEK", "deepseek-v4-pro", enabled = true)
        )
        assertEquals(
            WebSearchMode.DEEPSEEK_PROXY,
            DeepSeekWebSearch.resolveMode("DEEPSEEK", null, enabled = true)
        )
    }

    @Test
    fun `非 DeepSeek 供应商不声明原生工具，只暴露 web_search`() {
        assertEquals(
            WebSearchMode.DEEPSEEK_PROXY,
            DeepSeekWebSearch.resolveMode("OPENAI", "deepseek-flash", enabled = true)
        )
        assertTrue(DeepSeekWebSearch.shouldExposeProxyTool(WebSearchMode.DEEPSEEK_PROXY))
        assertFalse(DeepSeekWebSearch.shouldExposeProxyTool(WebSearchMode.DEEPSEEK_NATIVE))
        assertFalse(DeepSeekWebSearch.shouldExposeProxyTool(WebSearchMode.OFF))
    }

    @Test
    fun `开关关闭时不联网`() {
        assertEquals(WebSearchMode.OFF, DeepSeekWebSearch.resolveMode("DEEPSEEK", "deepseek-flash", enabled = false))
    }

    @Test
    fun `供应商 id 大小写与空格不影响判定`() {
        assertEquals(
            WebSearchMode.DEEPSEEK_NATIVE,
            DeepSeekWebSearch.resolveMode("deepseek ", " DeepSeek-Flash ", enabled = true)
        )
    }

    @Test
    fun `原生联网工具可与几十个 function tools 共存，带工具不再降级`() {
        // 实测（真实 Key，2026-12-05）：flash + deepseek_web_search + 40 个 function tools → HTTP 200，
        // function call 与服务端搜索都照常触发（usage.server_tool_use.tool_search 非 0）。
        val declared = DeepSeekWebSearch.resolveMode("DEEPSEEK", "deepseek-flash", enabled = true)

        assertEquals(WebSearchMode.DEEPSEEK_NATIVE, declared)
        assertEquals(WebSearchMode.DEEPSEEK_NATIVE, DeepSeekWebSearch.effectiveMode(declared, functionToolCount = 28))
        assertEquals(WebSearchMode.DEEPSEEK_NATIVE, DeepSeekWebSearch.effectiveMode(declared, functionToolCount = 0))
    }

    @Test
    fun `旧模型名与 flash 别名同样走原生，不误走收费接口`() {
        // 价格页脚注 (1)：旧模型名仍由 V4.1-Flash 承接；实测带原生声明返回 200，响应 model 归一为 deepseek-flash
        listOf(
            "deepseek-flash",
            "deepseek-v4-flash",
            "deepseek-v4-flash-vision-exp",
            "deepseek-chat",
            "deepseek-reasoner"
        ).forEach { model ->
            assertEquals(
                WebSearchMode.DEEPSEEK_NATIVE,
                DeepSeekWebSearch.resolveMode("DEEPSEEK", model, enabled = true),
                model
            )
        }
        // 明确不支持的模型必须留在路径二：实测 v4-pro 带原生声明直接 400
        assertFalse(DeepSeekWebSearch.supportsNativeWebSearch("deepseek-v4-pro"))
        assertFalse(DeepSeekWebSearch.supportsNativeWebSearch(""))
        assertFalse(DeepSeekWebSearch.supportsNativeWebSearch(null))
    }

    @Test
    fun `非 DeepSeek 供应商即使模型名含 flash 也不走原生`() {
        // 别的厂商也有 gemini-flash 这类名字，判定必须先看供应商
        assertEquals(
            WebSearchMode.DEEPSEEK_PROXY,
            DeepSeekWebSearch.resolveMode("GOOGLE", "gemini-flash", enabled = true)
        )
    }

    @Test
    fun `没有可用 Key 时按关闭处理，不发必然失败的请求`() {
        val (mode, tools) = DeepSeekWebSearch.resolveRequestTools(
            providerId = DeepSeekWebSearch.PROVIDER_ID,
            modelName = "deepseek-flash",
            enabled = true,
            webSearchApiKey = "",
            primaryApiKey = "  ",
            tools = null
        )

        assertEquals(WebSearchMode.OFF, mode)
        assertNull(tools)
    }

    @Test
    fun `搜索设置里没有单独填 Key 时复用主模型 Key`() {
        val (mode, tools) = DeepSeekWebSearch.resolveRequestTools(
            providerId = DeepSeekWebSearch.PROVIDER_ID,
            modelName = "deepseek-flash",
            enabled = true,
            webSearchApiKey = "",
            primaryApiKey = "sk-primary-deepseek-key",
            tools = null
        )

        assertEquals(WebSearchMode.DEEPSEEK_NATIVE, mode)
        assertTrue(containsNative(tools))
    }

    @Test
    fun `开关关闭后残留的联网工具声明会被剔除`() {
        val stale = JsonArray().apply {
            add(functionTools("list_pages")[0])
            add(DeepSeekWebSearch.nativeToolDeclaration())
        }

        val (mode, tools) = DeepSeekWebSearch.resolveRequestTools(
            providerId = DeepSeekWebSearch.PROVIDER_ID,
            modelName = "deepseek-flash",
            enabled = false,
            webSearchApiKey = "",
            primaryApiKey = "sk-primary-deepseek-key",
            tools = stale
        )

        assertEquals(WebSearchMode.OFF, mode)
        assertFalse(containsNative(tools))
        assertEquals(listOf("list_pages"), functionToolNames(tools))
    }

    @Test
    fun `原生联网工具只声明一次`() {
        val tools = JsonArray().apply {
            add(DeepSeekWebSearch.nativeToolDeclaration())
            add(functionTools("get_page")[0])
        }

        val out = DeepSeekWebSearch.applyTo(tools, WebSearchMode.DEEPSEEK_NATIVE)

        assertEquals(2, out?.size())
        assertEquals(1, out?.count { it.asJsonObject.get("type")?.asString == DeepSeekWebSearch.NATIVE_TOOL_TYPE })
    }

    @Test
    fun `applyTo 原生时剔除收费工具，代理时保留`() {
        val tools = functionTools("web_search", "click")

        val nativeOut = DeepSeekWebSearch.applyTo(tools, WebSearchMode.DEEPSEEK_NATIVE)
        assertTrue(containsNative(nativeOut))
        assertEquals(listOf("click"), functionToolNames(nativeOut))

        val proxyOut = DeepSeekWebSearch.applyTo(tools, WebSearchMode.DEEPSEEK_PROXY)
        assertFalse(containsNative(proxyOut))
        assertEquals(listOf("web_search", "click"), functionToolNames(proxyOut))
    }

    @Test
    fun `applyTo 已是目标形态时不重新序列化，上游无工具时也要给出声明`() {
        val alreadyNative = JsonArray().apply {
            add(functionTools("click")[0])
            add(DeepSeekWebSearch.nativeToolDeclaration())
        }
        assertTrue(DeepSeekWebSearch.applyTo(alreadyNative, WebSearchMode.DEEPSEEK_NATIVE) === alreadyNative)
        assertTrue(DeepSeekWebSearch.applyTo(alreadyNative, WebSearchMode.OFF) !== alreadyNative)
        assertFalse(containsNative(DeepSeekWebSearch.applyTo(alreadyNative, WebSearchMode.OFF)))

        val fromNull = DeepSeekWebSearch.applyTo(null, WebSearchMode.DEEPSEEK_NATIVE)
        assertEquals(1, fromNull?.size())
        assertTrue(containsNative(fromNull))
        assertNull(DeepSeekWebSearch.applyTo(null, WebSearchMode.DEEPSEEK_PROXY))
    }

    // ── 策略落进请求体 ──

    @Test
    fun `路径一：DeepSeek 请求体的 tools 带原生联网声明`() {
        val body = strategy.buildChatRequestBody(
            settings = settings(model = "deepseek-flash", enabled = true),
            messages = listOf(ChatMessage("user", "今天有什么新闻")),
            stream = true,
            tools = null,
            temperature = null
        )

        assertTrue(containsNative(body.tools))
        assertEquals("deepseek-flash", body.model)
    }

    @Test
    fun `路径一：无自定义工具时请求体只声明联网工具`() {
        val body = strategy.buildChatRequestBody(
            settings = settings(model = "deepseek-flash", enabled = true),
            messages = listOf(ChatMessage("user", "hi")),
            stream = false,
            tools = null,
            temperature = null
        )

        // 无自定义工具时只有联网声明
        assertEquals(1, body.tools?.size())
    }

    @Test
    fun `路径一：agent 轮次带几十个工具时仍声明联网工具`() {
        val names = (1..30).map { "tool_$it" }
        val body = strategy.buildChatRequestBody(
            settings = settings(model = "deepseek-flash", enabled = true),
            messages = listOf(ChatMessage("user", "帮我整理待办")),
            stream = false,
            tools = functionTools(*names.toTypedArray()),
            temperature = null
        )

        assertTrue(containsNative(body.tools))
        assertEquals(names, functionToolNames(body.tools))
    }

    @Test
    fun `路径一：请求体里剔掉收费的 web_search，其余工具原样保留`() {
        val body = strategy.buildChatRequestBody(
            settings = settings(model = "deepseek-flash", enabled = true),
            messages = listOf(ChatMessage("user", "查一下今天的新闻")),
            stream = false,
            tools = functionTools("click", "web_search", "add_todo"),
            temperature = null
        )

        assertTrue(containsNative(body.tools))
        assertEquals(listOf("click", "add_todo"), functionToolNames(body.tools))
        assertFalse(functionToolNames(body.tools).contains(DeepSeekWebSearch.PROXY_TOOL_NAME))
    }

    @Test
    fun `路径二：不支持服务端的模型保留收费工具，且不声明联网工具`() {
        val tools = functionTools("web_search", "click")

        val body = strategy.buildChatRequestBody(
            settings = settings(model = "deepseek-v4-pro", enabled = true),
            messages = listOf(ChatMessage("user", "查一下今天的新闻")),
            stream = false,
            tools = tools,
            temperature = null
        )

        assertFalse(containsNative(body.tools))
        assertEquals(listOf("web_search", "click"), functionToolNames(body.tools))
    }

    @Test
    fun `路径二：非白名单 DeepSeek 模型的请求体保持原样`() {
        val tools = functionTools("list_pages")

        val body = strategy.buildChatRequestBody(
            settings = settings(model = "deepseek-v4-pro", enabled = true),
            messages = listOf(ChatMessage("user", "hi")),
            stream = false,
            tools = tools,
            temperature = null
        )

        assertFalse(containsNative(body.tools))
        assertEquals(listOf("list_pages"), functionToolNames(body.tools))
        // 路径二靠 web_search 工具补搜索能力，工具名由共享层固定
        assertTrue(DeepSeekWebSearch.shouldExposeProxyTool(WebSearchMode.DEEPSEEK_PROXY))
    }

    @Test
    fun `开关关闭时请求体不带任何联网声明`() {
        val body = strategy.buildChatRequestBody(
            settings = settings(model = "deepseek-flash", enabled = false),
            messages = listOf(ChatMessage("user", "hi")),
            stream = false,
            tools = null,
            temperature = null
        )

        assertFalse(containsNative(body.tools))
    }

    @Test
    fun `序列化后 tools 字段形如文档的 OpenAI 兼容形式`() {
        val body: ChatRequest = strategy.buildChatRequestBody(
            settings = settings(model = "deepseek-flash", enabled = true),
            messages = listOf(ChatMessage("user", "hi")),
            stream = false,
            tools = null,
            temperature = null
        )

        val json = JsonParser.parseString(gson().toJson(body)).asJsonObject
        val declared = json.getAsJsonArray("tools")[0].asJsonObject
        assertEquals(DeepSeekWebSearch.NATIVE_TOOL_TYPE, declared.get("type").asString)
        assertFalse(declared.has("function"))
    }

    private fun gson() = com.google.gson.Gson()

    // ── Search 接口的请求与解析 ──

    @Test
    fun `搜索请求体按文档约束裁剪参数`() {
        val body = DeepSeekSearchApi.buildRequestBody(
            WebSearchQuery(query = "灵记 笔记", count = 999, oriQuestion = "  ", needContent = true)
        )

        assertEquals("灵记 笔记", body.get("query").asString)
        assertEquals(DeepSeekSearchApi.COUNT_MAX, body.get("count").asInt)
        assertFalse(body.has("ori_question"))
        assertTrue(body.get("need_content").asBoolean)
    }

    @Test
    fun `非法条数收敛到本端请求默认值而不是报错`() {
        // 文档里省略 count 时供应商默认给 10 条；本端总会带上 count，
        // 越界时收敛到自己的 5 条，避免搜索上下文吃掉笔记正文。
        assertEquals(WebSearchQuery.DEFAULT_COUNT, DeepSeekSearchApi.clampCount(0))
        assertEquals(WebSearchQuery.DEFAULT_COUNT, DeepSeekSearchApi.clampCount(-3))
        assertEquals(DeepSeekSearchApi.COUNT_MAX, DeepSeekSearchApi.clampCount(500))
        assertEquals(7, DeepSeekSearchApi.clampCount(7))
    }

    @Test
    fun `query 按 Unicode 码点截断，不切断表情符号`() {
        val emoji = "🐱".repeat(200)

        val body = DeepSeekSearchApi.buildRequestBody(WebSearchQuery(query = emoji))
        val sent = body.get("query").asString

        assertEquals(DeepSeekSearchApi.QUERY_MAX_CODEPOINTS, DeepSeekSearchApi.countCodePoints(sent))
        // 每个表情是代理对：128 个码点占 256 个 char，且必须是完整的表情
        assertEquals(256, sent.length)
        assertTrue(sent.endsWith("🐱"))
    }

    @Test
    fun `ori_question 超长时同样截断`() {
        val body = DeepSeekSearchApi.buildRequestBody(
            WebSearchQuery(query = "q", oriQuestion = "问".repeat(300))
        )

        assertEquals(
            DeepSeekSearchApi.ORI_QUESTION_MAX_CODEPOINTS,
            DeepSeekSearchApi.countCodePoints(body.get("ori_question").asString)
        )
    }

    @Test
    fun `query 校验：空白与超长都不通过，128 个字符刚好通过`() {
        assertNotNull(DeepSeekSearchApi.validateQuery("   "))
        assertNotNull(DeepSeekSearchApi.validateQuery("字".repeat(129)))
        assertEquals(null, DeepSeekSearchApi.validateQuery("字".repeat(128)))
        assertEquals(null, DeepSeekSearchApi.validateQuery("deepseek v4 release"))
    }

    @Test
    fun `响应解析对齐文档字段，缺 url 的条目跳过`() {
        val root = JsonParser.parseString(
            """
            {"results":[
              {"title":"A","url":"https://a.example","snippet":"短","summary":"长摘要","content":"正文",
               "site_name":"a.example","date":"2026-12-01T00:00:00Z","rerank_score":2.5,"authority":4},
              {"title":"no url"},
              "garbage"
            ]}
            """.trimIndent()
        )

        val results = DeepSeekSearchApi.parseResults(root)

        assertEquals(1, results.size)
        val first = results.first()
        assertEquals("A", first.title)
        assertEquals("长摘要", first.summary)
        assertEquals("a.example", first.siteName)
        assertEquals("2026-12-01T00:00:00Z", first.date)
        assertEquals(2.5, first.rerankScore)
        assertEquals(4, first.authority)
    }

    @Test
    fun `响应结构异常时返回空列表而不是抛错`() {
        val none = emptyList<WebSearchResult>()
        assertEquals(none, DeepSeekSearchApi.parseResults(null))
        assertEquals(none, DeepSeekSearchApi.parseResults(JsonParser.parseString("{}")))
        assertEquals(none, DeepSeekSearchApi.parseResults(JsonParser.parseString("""{"results":null}""")))
        assertEquals(none, DeepSeekSearchApi.parseResults(JsonParser.parseString("""{"results":"oops"}""")))
    }

    @Test
    fun `OpenAI 兼容错误体能取出可读说明`() {
        val root = JsonParser.parseString("""{"error":{"message":"Authentication Fails","type":"authentication_error"}}""")

        assertEquals("Authentication Fails", DeepSeekSearchApi.parseErrorMessage(root))
        assertEquals(null, DeepSeekSearchApi.parseErrorMessage(JsonParser.parseString("""{"results":[]}""")))
    }

    @Test
    fun `HTTP 状态码给出重试口径`() {
        assertTrue(DeepSeekSearchApi.describeHttpError(401, null).contains("API Key"))
        assertTrue(DeepSeekSearchApi.describeHttpError(402, null).contains("充值"))
        assertTrue(DeepSeekSearchApi.describeHttpError(429, "慢一点").contains("慢一点"))
        assertTrue(DeepSeekSearchApi.isRetryableStatus(429))
        assertTrue(DeepSeekSearchApi.isRetryableStatus(503))
        assertFalse(DeepSeekSearchApi.isRetryableStatus(401))
    }

    @Test
    fun `上下文编排优先用长摘要并受字符预算约束`() {
        val results = listOf(
            WebSearchResult(title = "第一条", url = "https://a", summary = "S".repeat(500), snippet = "短"),
            WebSearchResult(title = "第二条", url = "https://b", content = "正文")
        )

        val context = DeepSeekSearchApi.formatContext(results)

        assertTrue(context.startsWith("[1] 第一条"))
        assertTrue(context.contains("[2] 第二条"))
        assertTrue(context.contains("https://b"))
        // 有 summary 就不再退回 snippet
        assertFalse(context.contains("短"))

        // 供应商已按相关性排序：预算不够时从前往后截断，
        // 不能为了多塞一条而把最相关的第一条丢掉。
        val tight = DeepSeekSearchApi.formatContext(results, budgetChars = 530)
        assertTrue(tight.contains("[1] 第一条"))
        assertFalse(tight.contains("[2]"))
        assertTrue(DeepSeekSearchApi.formatContext(results, budgetChars = 100).isEmpty())
    }

    @Test
    fun `无结果时工具返回值仍是结构化 JSON，模型不会读到半截文本`() {
        val out = DeepSeekSearchApi.formatToolResult("关键词", emptyList())

        val parsed = JsonParser.parseString(out).asJsonObject
        assertEquals("关键词", parsed.get("query").asString)
        assertEquals(0, parsed.getAsJsonArray("results").size())
        assertTrue(parsed.get("message").asString.isNotBlank())
    }

    @Test
    fun `工具返回值带编号引用提示`() {
        val out = DeepSeekSearchApi.formatToolResult(
            "DeepSeek V4",
            listOf(WebSearchResult(title = "发布说明", url = "https://x", summary = "今天发布"))
        )

        assertTrue(out.contains("[1] 发布说明"))
        assertTrue(out.contains("搜索词：DeepSeek V4"))
    }

    @Test
    fun `文档里的工具冲突错误能被识别`() {
        assertTrue(
            DeepSeekWebSearch.isToolConflict(
                "tools: other tools cannot be used together with deepseek_web_search, deepseek_read_url, safety_check or title yet"
            )
        )
        assertTrue(DeepSeekWebSearch.isToolConflict("deepseek_web_search can only be declared once"))
        assertFalse(DeepSeekWebSearch.isToolConflict("Rate limit reached"))
        assertFalse(DeepSeekWebSearch.isToolConflict(null))
    }

    @Test
    fun `三种路径都有面向用户的说明`() {
        WebSearchMode.values().forEach { mode ->
            assertTrue(DeepSeekWebSearch.describeMode(mode).isNotBlank(), mode.name)
        }
    }
}
