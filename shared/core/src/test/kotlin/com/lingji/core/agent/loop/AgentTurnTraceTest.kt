package com.lingji.core.agent.loop

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.llm.ChatAnnotation
import com.lingji.agent.llm.ChatAnnotations
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ChatResponse
import com.lingji.agent.llm.Choice
import com.lingji.agent.llm.ToolCall
import com.lingji.agent.llm.ToolCallFunction
import com.lingji.agent.llm.UrlCitation
import com.lingji.agent.loop.AgentCallbacks
import com.lingji.agent.loop.AgentInterruption
import com.lingji.agent.loop.AgentLoop
import com.lingji.agent.loop.AgentRunConfig
import com.lingji.agent.loop.AgentTurnSummary
import com.lingji.agent.loop.AgentTurnTrace
import com.lingji.agent.loop.Thinking
import com.lingji.agent.loop.ThinkingSeconds
import com.lingji.agent.port.AgentLlm
import com.lingji.agent.port.DeviceProfile
import com.lingji.agent.port.PromptContext
import com.lingji.agent.port.PromptHabit
import com.lingji.agent.port.ToolProvider
import com.lingji.agent.prompt.SystemPromptBuilder
import com.lingji.agent.search.DeepSeekSearchApi
import com.lingji.agent.search.WebCitation
import com.lingji.agent.search.WebCitations
import com.lingji.agent.search.WebSearchResult
import com.lingji.agent.tool.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 聊天气泡两项展示优化的共享口径：引用链接抽取 + 思考用时实测。
 *
 * `shared/agent` 自己没有测试源集，两端把它当源码目录引入，所以测试放在 `:core`
 * （`shared/core` 的 main 里 srcDir 指向 `../agent/src/main/kotlin`），
 * 跑一次就等于把安卓与桌面共用的那一份逻辑都验了。
 */
class AgentTurnTraceTest {

    // ───────────────────── 引用链接抽取 ─────────────────────

    /** 真实形态：编号 + 标题 + 来源 + 链接，全部来自 DeepSeekSearchApi.formatContext。 */
    @Test
    fun `parseToolResult reads numbered links out of the formatted search block`() {
        val text = DeepSeekSearchApi.formatToolResult(
            "灵记 版本",
            listOf(
                WebSearchResult(
                    title = "灵记 3.4 发布",
                    url = "https://example.com/release",
                    summary = "发布说明",
                    siteName = "示例网",
                    date = "2026-12-01T00:00:00Z"
                ),
                WebSearchResult(title = "第二条", url = "https://other.example/a", snippet = "摘要")
            )
        )

        val links = WebCitations.parseToolResult(text)

        assertEquals(2, links.size)
        assertEquals(1, links[0].index)
        assertEquals("灵记 3.4 发布", links[0].title)
        assertEquals("https://example.com/release", links[0].url)
        assertEquals(2, links[1].index)
        assertEquals("https://other.example/a", links[1].url)
    }

    /** 标题为空时 formatContext 会拿 URL 顶位，那种情况不该再重复展示一次链接当标题。 */
    @Test
    fun `parseToolResult leaves the title blank when the url stands in for it`() {
        val text = DeepSeekSearchApi.formatToolResult(
            "q",
            listOf(WebSearchResult(title = "", url = "https://a.example/x", snippet = "正文"))
        )

        val links = WebCitations.parseToolResult(text)

        assertEquals(1, links.size)
        assertEquals("", links[0].title)
        assertEquals("https://a.example/x", links[0].url)
    }

    /** 没有结果 / 工具报错时返回的是 JSON 或 Error 文本，不该抽出任何链接。 */
    @Test
    fun `parseToolResult yields nothing for empty or failed search results`() {
        assertEquals(emptyList<WebCitation>(), WebCitations.parseToolResult(DeepSeekSearchApi.formatToolResult("q", emptyList())))
        assertEquals(emptyList<WebCitation>(), WebCitations.parseToolResult("Error: 尚未配置可用的 DeepSeek API Key"))
        assertEquals(emptyList<WebCitation>(), WebCitations.parseToolResult(null))
    }

    /** 正文里也可能出现「链接：」字样，只认条目内第一条；编号不连续视为假编号。 */
    @Test
    fun `parseToolResult ignores url-ish lines inside body text`() {
        val text = """
            搜索词：q
            以下是可引用的网页资料，请在结论中标注来源编号 [n]。

            [1] 真来源
            链接：https://real.example/page
            正文里提到 链接：https://fake.example/quoted

            [5] 编号断掉了不算
            链接：https://skip.example
        """.trimIndent()

        val links = WebCitations.parseToolResult(text)

        assertEquals(listOf("https://real.example/page"), links.map { it.url })
    }

    /** 非 http(s) 协议不进可点击列表。 */
    @Test
    fun `parseToolResult rejects non http schemes`() {
        assertEquals(emptyList<WebCitation>(), WebCitations.parseToolResult("[1] 危险\n链接：javascript:alert(1)"))
        assertFalse(WebCitations.isHttpUrl("data:text/html,x"))
        assertFalse(WebCitations.isHttpUrl("https://a.example has space"))
        assertTrue(WebCitations.isHttpUrl("http://a.example"))
    }

    /** 同一轮搜两次拿到同一页面：按 URL 去重，保留第一次出现的顺序与编号。 */
    @Test
    fun `merge dedupes by url keeping first appearance`() {
        val first = listOf(WebCitation("A", "https://a.example/", 1))
        val second = listOf(
            WebCitation("A 又出现", "https://a.example", 1),
            WebCitation("B", "https://b.example/x", 2)
        )

        val merged = WebCitations.merge(listOf(first, second))

        assertEquals(listOf("https://a.example/", "https://b.example/x"), merged.map { it.url })
        assertEquals(1, merged[0].index)
    }

    /** 回答里带编号标注：只展示被标注命中的那条。 */
    @Test
    fun `selectForAnswer keeps only the cited indexes`() {
        val links = listOf(
            WebCitation("A", "https://a.example", 1),
            WebCitation("B", "https://b.example", 2),
            WebCitation("C", "https://c.example", 3)
        )

        val picked = WebCitations.selectForAnswer("结论是这样 [2]，另外还有一点。", links)

        assertTrue(picked.matchedByReference)
        assertEquals(listOf("https://b.example"), picked.links.map { it.url })
    }

    /** 中文方括号与直接把 URL 写进回答，同样算引用到了。 */
    @Test
    fun `selectForAnswer matches full-width brackets and bare urls`() {
        val links = listOf(
            WebCitation("A", "https://a.example", 1),
            WebCitation("B", "https://b.example", 2)
        )

        val fullWidth = WebCitations.selectForAnswer("见【1】的说明。", links)
        val bareUrl = WebCitations.selectForAnswer("详见 https://b.example 页面。", links)

        assertEquals(listOf("https://a.example"), fullWidth.links.map { it.url })
        assertEquals(listOf("https://b.example"), bareUrl.links.map { it.url })
        assertTrue(fullWidth.matchedByReference)
        assertTrue(bareUrl.matchedByReference)
    }

    /** 一个编号都没标注时兜底展示本轮搜到的全部链接，且标记为非显式命中。 */
    @Test
    fun `selectForAnswer falls back to every result when the answer cites nothing`() {
        val links = listOf(WebCitation("A", "https://a.example", 1), WebCitation("B", "https://b.example", 2))

        val picked = WebCitations.selectForAnswer("我直接回答了，没有标注。", links)

        assertFalse(picked.matchedByReference)
        assertEquals(2, picked.links.size)
    }

    /** 根本没搜索 → 没有引用段可显示。 */
    @Test
    fun `selectForAnswer is empty when there were no search results`() {
        assertTrue(WebCitations.selectForAnswer("普通回答", emptyList<WebCitation>()).isEmpty)
    }

    /** 落库往返：编码解码后字段一致；脏数据不炸。 */
    @Test
    fun `encode decode round trip survives dirty payloads`() {
        val links = listOf(WebCitation("标题 带\"引号\"", "https://a.example?x=1&y=2", 1))

        assertEquals(links, WebCitations.decode(WebCitations.encode(links)))
        assertNull(WebCitations.encode(emptyList()))
        assertEquals(emptyList<WebCitation>(), WebCitations.decode("not json"))
        assertEquals(emptyList<WebCitation>(), WebCitations.decode("""[{"u":"ftp://nope"}]"""))
        assertEquals(emptyList<WebCitation>(), WebCitations.decode(null))
    }

    /** 展示条数封顶，长列表不会把气泡撑爆。 */
    @Test
    fun `select caps the displayed list`() {
        val many = (1..20).map { WebCitation("t$it", "https://e.example/$it", it) }

        assertEquals(WebCitations.MAX_LINKS, WebCitations.selectForAnswer("无标注", many).links.size)
        assertEquals(WebCitations.MAX_LINKS, WebCitations.decode(WebCitations.encode(many)).size)
    }

    @Test
    fun `displayHost strips scheme and path`() {
        assertEquals("a.example", WebCitations.displayHost("https://www.a.example/x/y"))
    }

    // ───────────────────── 思考用时 ─────────────────────

    /** 没开启思考（一个推理增量都没有）→ 0 毫秒、不显示。 */
    @Test
    fun `trace reports no thinking when no reasoning delta arrives`() {
        val trace = AgentTurnTrace { 0L }

        trace.noteReasoningDelta("")
        trace.noteAnswerDelta("你好")

        assertFalse(trace.hasReasoning())
        assertEquals(0L, trace.elapsedMillis())
        assertNull(ThinkingSeconds.display(0L))
        assertNull(ThinkingSeconds.label(0L))
    }

    /** 跨多段推理累加，且不把工具执行时间算进去。 */
    @Test
    fun `trace accumulates reasoning across iterations`() {
        var now = 1_000_000_000L // 段 1 起于 1s
        val trace = AgentTurnTrace { now }

        trace.noteReasoningDelta("想")
        now += 2_000_000_000L
        assertTrue(trace.noteAnswerDelta("答")) // 第一个正文字符闭合推理段
        now += 30_000_000_000L // 工具执行 30s，不该计入
        trace.noteReasoningDelta("又想")
        now += 1_500_000_000L
        assertEquals(3_500L, trace.elapsedMillis()) // 含在途段：2000 + 1500

        now += 500_000_000L
        assertTrue(trace.noteAnswerDelta("再答"))
        assertEquals(4_000L, trace.elapsedMillis())
        assertEquals("思考 4 秒", ThinkingSeconds.label(trace.elapsedMillis()))
        // 段已闭合，重复收尾没有副作用
        assertFalse(trace.closeSegment())
    }

    /** 流式途中读到的就是「到目前为止」的实测值，被打断时同样成立。 */
    @Test
    fun `trace exposes in-flight reasoning duration`() {
        var now = 0L
        val trace = AgentTurnTrace { now }

        trace.noteReasoningDelta("思考中")
        now += 700_000_000L

        assertTrue(trace.hasReasoning())
        assertEquals(700L, trace.elapsedMillis())
        assertEquals("思考不到 1 秒", ThinkingSeconds.label(700L))
    }

    /** 时钟被拨动导致负值时收敛到 0，绝不显示负数秒。 */
    @Test
    fun `trace clamps backwards clocks`() {
        var now = 5_000_000_000L
        val trace = AgentTurnTrace { now }
        trace.noteReasoningDelta("想")
        now -= 2_000_000_000L

        trace.closeSegment()

        assertEquals(0L, trace.elapsedMillis())
    }

    @Test
    fun `thinking label rounds to nearest second`() {
        assertEquals(Thinking.UnderOneSecond, ThinkingSeconds.display(1L))
        assertEquals(Thinking.UnderOneSecond, ThinkingSeconds.display(999L))
        assertEquals(Thinking.Seconds(1), ThinkingSeconds.display(1_000L))
        assertEquals(Thinking.Seconds(1), ThinkingSeconds.display(1_400L))
        assertEquals(Thinking.Seconds(2), ThinkingSeconds.display(1_500L))
        assertEquals("思考 12 秒", ThinkingSeconds.label(12_400L))
    }

    // ───────────────────── AgentLoop 端到端 ─────────────────────

    /**
     * 一轮「推理 → web_search → 推理 → 带编号的回答」。
     *
     * 假钟每收到一次增量前进 1 秒，所以 3000ms 就是「两段推理各自的跨度之和」：
     * 段 1 = 1s→3s（正文到达即闭合），段 2 = 4s→5s；中间的 30s 工具往返不在其中。
     */
    @Test
    fun `agent loop emits thinking time and citations at turn end`() = runBlocking {
        var now = 0L
        val tick = { now += 1_000_000_000L }
        val searchResult = DeepSeekSearchApi.formatToolResult(
            "灵记",
            listOf(
                WebSearchResult(title = "来源一", url = "https://one.example", snippet = "a"),
                WebSearchResult(title = "来源二", url = "https://two.example", snippet = "b")
            )
        )
        val summaries = mutableListOf<AgentTurnSummary>()
        val elapsed = mutableListOf<Long>()
        val toolCalls = mutableListOf<String>()
        val interim = mutableListOf<String>()
        var completed: String? = null

        AgentLoop(
            llm = ScriptedLlm(
                reasoning = listOf(listOf("先想想", "再想想"), listOf("补充想想")),
                answerSegments = listOf(listOf("我先调工具"), listOf("结论是 [1]。")),
                toolCallTurn = 0,
                tick = tick
            ),
            prompts = FakePromptContext,
            images = InMemoryImageStore(),
            nanoClock = { now }
        ).run(
            question = "灵记最新版本是什么",
            priorMessages = emptyList(),
            tools = FakeTools("web_search" to searchResult),
            config = AgentRunConfig(
                scope = SystemPromptBuilder.Scope.GLOBAL,
                maxIterations = 5,
                maxTotalIterations = 5,
                emitInterimText = true
            ),
            callbacks = AgentCallbacks(
                onToken = { },
                onToolCall = { name, _, _ -> toolCalls.add(name) },
                onInterimText = { interim.add(it) },
                onThinkingElapsed = { elapsed.add(it) },
                onTurnSummary = { summaries.add(it) },
                onComplete = { completed = it }
            )
        )

        assertEquals("结论是 [1]。", completed)
        assertEquals(listOf("web_search"), toolCalls)
        assertEquals(listOf("我先调工具"), interim)
        assertEquals(1, summaries.size)
        val summary = summaries.first()
        assertEquals(3_000L, summary.thinkingMillis)
        assertTrue(summary.matchedByReference)
        assertEquals(listOf("https://one.example"), summary.citations.map { it.url })
        assertEquals(listOf(0L, 1_000L, 2_000L, 2_000L, 3_000L), elapsed)
        // 收尾值与最后一次流式刷新一致：平台落库和界面显示不会跳数
        assertEquals(elapsed.last(), summary.thinkingMillis)
        assertEquals("""[{"i":1,"t":"来源一","u":"https://one.example"}]""", summary.citationsJson)
    }

    /** 没搜索的轮次不产出引用，但收尾回调仍要有，平台才能覆盖式落库。 */
    @Test
    fun `agent loop emits empty citations when no search ran`() = runBlocking {
        var now = 0L
        val tick = { now += 1_000_000_000L }
        val summaries = mutableListOf<AgentTurnSummary>()

        AgentLoop(
            llm = ScriptedLlm(
                reasoning = listOf(listOf("想")),
                answerSegments = listOf(listOf("普通回答")),
                toolCallTurn = -1,
                tick = tick
            ),
            prompts = FakePromptContext,
            images = InMemoryImageStore(),
            nanoClock = { now }
        ).run(
            question = "你好",
            priorMessages = emptyList(),
            tools = FakeTools(),
            config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 3, maxTotalIterations = 3),
            callbacks = AgentCallbacks(onToken = { }, onTurnSummary = { summaries.add(it) })
        )

        assertEquals(1, summaries.size)
        assertTrue(summaries.first().citations.isEmpty())
        assertNull(summaries.first().citationsJson)
        assertEquals(1_000L, summaries.first().thinkingMillis)
    }

    /** 没开思考的轮次：一次用时回调都没有，summary 里也是 0。 */
    @Test
    fun `agent loop stays silent about thinking when the model never reasons`() = runBlocking {
        var now = 0L
        val summaries = mutableListOf<AgentTurnSummary>()
        val elapsed = mutableListOf<Long>()

        AgentLoop(
            llm = ScriptedLlm(
                reasoning = listOf(emptyList()),
                answerSegments = listOf(listOf("直接回答")),
                toolCallTurn = -1,
                tick = { now += 1_000_000_000L }
            ),
            prompts = FakePromptContext,
            images = InMemoryImageStore(),
            nanoClock = { now }
        ).run(
            question = "你好",
            priorMessages = emptyList(),
            tools = FakeTools(),
            config = AgentRunConfig(SystemPromptBuilder.Scope.SINGLE_NOTE, maxIterations = 3, maxTotalIterations = 3, includeWorkflowPrompt = false),
            callbacks = AgentCallbacks(onToken = { }, onThinkingElapsed = { elapsed.add(it) }, onTurnSummary = { summaries.add(it) })
        )

        assertTrue(elapsed.isEmpty())
        assertEquals(0L, summaries.first().thinkingMillis)
        assertNull(ThinkingSeconds.label(summaries.first().thinkingMillis))
    }

    /** 流出一段推理后抛出：已闭合的推理时长仍然要交出去（1s→2s = 1000ms）。 */
    @Test
    fun `agent loop emits a summary before onError`() = runBlocking {
        var now = 0L
        val summaries = mutableListOf<AgentTurnSummary>()
        val errors = mutableListOf<String>()

        AgentLoop(
            llm = FailingLlm(tick = { now += 1_000_000_000L }),
            prompts = FakePromptContext,
            images = InMemoryImageStore(),
            nanoClock = { now }
        ).run(
            question = "你好",
            priorMessages = emptyList(),
            tools = FakeTools(),
            config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 3, maxTotalIterations = 3),
            callbacks = AgentCallbacks(onToken = { }, onTurnSummary = { summaries.add(it) }, onError = { errors.add(it) })
        )

        assertEquals(listOf("网络中断"), errors)
        assertEquals(1, summaries.size)
        // 已流完的推理段仍然算数：段 1 = 1s→2s = 1000ms
        assertEquals(1_000L, summaries.first().thinkingMillis)
    }

    /**
     * 用户打断：取消照常向外抛，但抛之前要把已实测的思考用时和「没有半截正文」这件事交给平台
     * （见 [AgentInterruptionTest]：落库与否由平台按 `worthPersisting` 决定）。
     */
    @Test
    fun `agent loop rethrows cancellation after handing over the elapsed thinking`() = runBlocking {
        val summaries = mutableListOf<AgentTurnSummary>()
        val interruptions = mutableListOf<AgentInterruption>()

        assertFailsWith<CancellationException> {
            AgentLoop(
                llm = FailingLlm(tick = { }, cancel = true),
                prompts = FakePromptContext,
                images = InMemoryImageStore()
            ).run(
                question = "你好",
                priorMessages = emptyList(),
                tools = FakeTools(),
                config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 3, maxTotalIterations = 3),
                callbacks = AgentCallbacks(
                    onToken = { },
                    onTurnSummary = { summaries.add(it) },
                    onInterrupted = { interruptions.add(it) }
                )
            )
        }

        assertEquals(1, summaries.size)
        // 只流了推理就断：半截正文为空，平台不该为此写一条只有标记的回答。
        assertTrue(interruptions.single().partial.isBlank())
        assertFalse(interruptions.single().worthPersisting(intermediateRows = 0))
    }

    // ───────────────── DeepSeek 原生联网（路径一）─────────────────

    /** 走一遍网络层同款路径：原始 `annotations` JSON → 模型对象 → 展示结构。 */
    private fun citationsFromAnnotations(raw: String): List<WebCitation> =
        WebCitations.fromAnnotations(ChatAnnotations.parse(JsonParser.parseString(raw).asJsonArray))

    /** 服务端按正文引用顺序给出注解，`start_index`/`end_index` 我们不用（引用统一列在末尾）。 */
    @Test
    fun `native annotations become citations in the order the server sent them`() {
        val links = citationsFromAnnotations(
            """[
              {"type":"url_citation","url_citation":{"url":"https://b.example/x","title":"乙篇","start_index":40,"end_index":60}},
              {"type":"url_citation","url_citation":{"url":"https://a.example","title":"甲篇","start_index":0,"end_index":12}}
            ]"""
        )

        assertEquals(listOf("https://b.example/x", "https://a.example"), links.map { it.url })
        assertEquals(listOf(1, 2), links.map { it.index })
        assertEquals(listOf("乙篇", "甲篇"), links.map { it.title })
    }

    /** 文档：`title` 未知时服务端填的就是 URL，那种情况等同没有标题。 */
    @Test
    fun `annotation whose title equals the url carries no title`() {
        val same = citationsFromAnnotations(
            """[{"type":"url_citation","url_citation":{"url":"https://a.example/p","title":"https://a.example/p"}}]"""
        )
        val ignoreCase = citationsFromAnnotations(
            """[{"type":"url_citation","url_citation":{"url":"https://c.example","title":"HTTPS://C.EXAMPLE"}}]"""
        )

        assertEquals("", same.single().title)
        assertEquals("", ignoreCase.single().title)
    }

    /** 只认 `url_citation`；非 http(s) 的「链接」绝不进可点列表。 */
    @Test
    fun `foreign annotation types and unsafe urls are dropped`() {
        val links = citationsFromAnnotations(
            """[
              {"type":"file_citation","file_citation":{"url":"https://ignored.example"}},
              {"type":"url_citation","url_citation":{"url":"javascript:alert(1)","title":"钩子"}},
              {"type":"url_citation","url_citation":{"url":"file:///etc/passwd"}},
              {"type":"url_citation"},
              {"type":"url_citation","url_citation":{"url":"https://kept.example","title":"留下"}}
            ]"""
        )

        assertEquals(listOf("https://kept.example"), links.map { it.url })
    }

    /** 网络层给什么形状都不许抛：异形就当没有引用，回答正文照常显示。 */
    @Test
    fun `dirty annotation payloads degrade to no citations`() {
        assertTrue(ChatAnnotations.parse(null).isEmpty())
        assertTrue(WebCitations.fromAnnotations(null).isEmpty())
        listOf(
            "[]",
            """["x",3,null,true]""",
            """[{"type":"url_citation","url_citation":"不是对象"}]""",
            """[{"type":"url_citation","url_citation":{"url":null,"title":null}}]""",
            """[{"url_citation":{"url":"https://no-type.example"}}]"""
        ).forEach { raw ->
            assertTrue(citationsFromAnnotations(raw).isEmpty(), "应当一条都不产出：$raw")
        }
    }

    /** 同一页面的斜杠 / fragment / 大小写差异只留第一条，编号仍连续。 */
    @Test
    fun `duplicate annotation urls collapse to the first`() {
        val links = citationsFromAnnotations(
            """[
              {"type":"url_citation","url_citation":{"url":"https://Example.com/a/","title":"首条"}},
              {"type":"url_citation","url_citation":{"url":"https://example.com/a#sec","title":"同页锚点"}},
              {"type":"url_citation","url_citation":{"url":"https://example.com/b","title":"另一页"}}
            ]"""
        )

        assertEquals(listOf("https://Example.com/a/", "https://example.com/b"), links.map { it.url })
        assertEquals(listOf(1, 2), links.map { it.index })
    }

    /** 与代理路径共用同一道上限闸门。 */
    @Test
    fun `annotations beyond the cap are dropped`() {
        val entries = (1..WebCitations.MAX_LINKS + 3).joinToString(",") {
            """{"type":"url_citation","url_citation":{"url":"https://e$it.example","title":"来源$it"}}"""
        }

        val links = citationsFromAnnotations("[$entries]")

        assertEquals(WebCitations.MAX_LINKS, links.size)
        assertEquals(listOf(1, WebCitations.MAX_LINKS), listOf(links.first().index, links.last().index))
    }

    /** 原生联网的注解天生就是「被用到」的来源，正文里没有任何编号也对得上。 */
    @Test
    fun `model citations need no mark in the answer`() {
        val trace = AgentTurnTrace { 0L }
        trace.noteModelCitations(
            WebCitations.fromAnnotations(
                listOf(ChatAnnotation(type = ChatAnnotations.URL_CITATION, url_citation = UrlCitation(url = "https://one.example", title = "来源一")))
            )
        )

        val selection = trace.citations("结论里一个编号都没写")

        assertEquals(listOf("https://one.example"), selection.links.map { it.url })
        assertTrue(selection.matchedByReference)
    }

    /** 两条路径万一同轮出现：服务端注解在前，工具里匹配到的补后面，重复 URL 只留一条、编号重排。 */
    @Test
    fun `model and tool citations merge with model first`() {
        val searchResult = DeepSeekSearchApi.formatToolResult(
            "灵记",
            listOf(
                WebSearchResult(title = "工具一", url = "https://tool.example", snippet = "a"),
                WebSearchResult(title = "重合", url = "https://shared.example", snippet = "b")
            )
        )
        val trace = AgentTurnTrace { 0L }
        trace.noteToolResult("web_search", searchResult)
        trace.noteModelCitations(
            WebCitations.fromAnnotations(
                listOf(ChatAnnotation(type = ChatAnnotations.URL_CITATION, url_citation = UrlCitation(url = "https://shared.example", title = "服务端标注")))
            )
        )

        val selection = trace.citations("两处来源：https://tool.example")

        assertEquals(listOf("https://shared.example", "https://tool.example"), selection.links.map { it.url })
        assertEquals(listOf(1, 2), selection.links.map { it.index })
    }

    /** 纯代理轮次不改编号：模型看到的 `[1]` 必须还是列表里的 1。 */
    @Test
    fun `proxy only turn keeps the search result numbering`() {
        val trace = AgentTurnTrace { 0L }
        trace.noteToolResult(
            "web_search",
            DeepSeekSearchApi.formatToolResult(
                "灵记",
                listOf(
                    WebSearchResult(title = "一", url = "https://one.example", snippet = "a"),
                    WebSearchResult(title = "二", url = "https://two.example", snippet = "b")
                )
            )
        )

        val selection = trace.citations("见 [2]。")

        assertEquals(listOf("https://two.example"), selection.links.map { it.url })
        assertEquals(listOf(2), selection.links.map { it.index })
    }

    /** 路径一端到端：全程没有 `web_search` 工具，引用照样从响应注解里进气泡，且不回传给模型。 */
    @Test
    fun `agent loop emits native citations without any web_search tool`() = runBlocking {
        var now = 0L
        val tick = { now += 1_000_000_000L }
        val summaries = mutableListOf<AgentTurnSummary>()
        val toolCalls = mutableListOf<String>()
        val llm = ScriptedLlm(
            reasoning = listOf(listOf("先查一下")),
            answerSegments = listOf(listOf("冰岛人口约 39.4 万。")),
            toolCallTurn = -1,
            tick = tick,
            annotationTurn = 0,
            annotations = listOf(
                ChatAnnotation(type = ChatAnnotations.URL_CITATION, url_citation = UrlCitation(url = "https://stats.example", title = "冰岛统计局")),
                ChatAnnotation(type = ChatAnnotations.URL_CITATION, url_citation = UrlCitation(url = "https://news.example", title = "https://news.example"))
            )
        )

        AgentLoop(
            llm = llm,
            prompts = FakePromptContext,
            images = InMemoryImageStore(),
            nanoClock = { now }
        ).run(
            question = "冰岛有多少人",
            priorMessages = emptyList(),
            tools = FakeTools(),
            config = AgentRunConfig(
                scope = SystemPromptBuilder.Scope.GLOBAL,
                maxIterations = 5,
                maxTotalIterations = 5
            ),
            callbacks = AgentCallbacks(
                onToken = { },
                onToolCall = { name, _, _ -> toolCalls.add(name) },
                onTurnSummary = { summaries.add(it) },
                onComplete = { }
            )
        )

        assertEquals(emptyList(), toolCalls)
        val summary = summaries.single()
        assertTrue(summary.matchedByReference)
        assertEquals(listOf("https://stats.example", "https://news.example"), summary.citations.map { it.url })
        assertEquals(1_000L, summary.thinkingMillis)
        assertEquals(
            """[{"i":1,"t":"冰岛统计局","u":"https://stats.example"},{"i":2,"t":"","u":"https://news.example"}]""",
            summary.citationsJson
        )
        // 回传给模型的 assistant 历史不带 annotations：文档说会忽略，但请求体没必要多出这个字段
        assertTrue(llm.receivedMessages.all { history -> history.none { it.annotations != null } })
    }

    // ───────────────────── 测试替身 ─────────────────────

    /**
     * 按脚本回放的模型：每次 streamChat 先吐这一轮的推理增量，再吐正文增量；
     * 第 [toolCallTurn] 轮回一条带 `web_search` 工具调用的消息（-1 表示不回），
     * 第 [annotationTurn] 轮的响应带服务端引用注解（原生联网路径）。
     * 每吐一个增量先调用 [tick]，让注入的假钟与回调读取的时刻一致。
     * [receivedMessages] 记下每次收到的历史，用来盯住「引用不该被回传」。
     */
    private class ScriptedLlm(
        private val reasoning: List<List<String>>,
        private val answerSegments: List<List<String>>,
        private val toolCallTurn: Int,
        private val tick: () -> Unit,
        private val annotationTurn: Int = -1,
        private val annotations: List<ChatAnnotation> = emptyList()
    ) : AgentLlm {
        private var turn = 0
        val receivedMessages = mutableListOf<List<ChatMessage>>()

        override suspend fun hasAssistant() = false
        override suspend fun keepReasoning() = false
        override suspend fun keepAssistantReasoning() = false
        override suspend fun supportsVision() = false

        override suspend fun streamChat(
            messages: List<ChatMessage>,
            tools: JsonArray,
            onToken: (String) -> Unit,
            onReasoning: (String) -> Unit
        ): ChatResponse {
            val index = turn
            turn++
            receivedMessages += messages
            reasoning.getOrElse(index) { emptyList() }.forEach {
                tick()
                onReasoning(it)
            }
            answerSegments.getOrElse(index) { emptyList() }.forEach {
                tick()
                onToken(it)
            }
            val content = answerSegments[index].joinToString("")
            val annotated = annotations.takeIf { index == annotationTurn && it.isNotEmpty() }
            return if (index == toolCallTurn) {
                ChatResponse(listOf(Choice(message = ChatMessage(role = "assistant", content = content, tool_calls = listOf(ToolCall("call-1", function = ToolCallFunction("web_search", """{"query":"灵记"}"""))), annotations = annotated))))
            } else {
                ChatResponse(listOf(Choice(message = ChatMessage(role = "assistant", content = content, annotations = annotated))))
            }
        }

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse = error("unused")
        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    /** 先流一段推理（[tick] 两次，让这一秒真实可测），再抛出；[cancel] 为 true 时抛取消。 */
    private class FailingLlm(
        private val tick: () -> Unit,
        private val cancel: Boolean = false
    ) : AgentLlm {
        override suspend fun hasAssistant() = false
        override suspend fun keepReasoning() = false
        override suspend fun keepAssistantReasoning() = false
        override suspend fun supportsVision() = false

        override suspend fun streamChat(
            messages: List<ChatMessage>,
            tools: JsonArray,
            onToken: (String) -> Unit,
            onReasoning: (String) -> Unit
        ): ChatResponse {
            tick()
            onReasoning("思考片段")
            tick()
            if (cancel) throw CancellationException("已停止") else throw IllegalStateException("网络中断")
        }

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse = error("unused")
        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    private class FakeTools(vararg handlers: Pair<String, String>) : ToolProvider {
        private val results = handlers.toMap()

        override fun getTool(name: String): Tool? = null
        override fun schemas(): JsonArray = JsonArray()
        override suspend fun executeTool(name: String, params: JsonObject): String =
            results[name] ?: "Error: 测试里没有为 $name 准备返回值"
    }

    private object FakePromptContext : PromptContext {
        override val device = FakeDeviceProfile
        override suspend fun memories(): List<Pair<String, String>> = emptyList()
        override suspend fun diaries(): List<Pair<String, String>> = emptyList()
        override suspend fun habits(): List<PromptHabit> = emptyList()
        override suspend fun workflows(): List<Pair<String, String>> = emptyList()
    }

    private object FakeDeviceProfile : DeviceProfile {
        override val agentName = "测试"
        override val deviceLabel = "测试机"
        override val personaLine = "- 测试"
        override val rules = "测试规则"
        override val visualRules = "测试图示规则"
        override val nodeRules = "测试节点规则"
        override suspend fun prepare(): String? = null
    }
}
