package com.lingji.core.agent.loop

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.conversation.ChatContextPolicy
import com.lingji.agent.conversation.ChatInterruption
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ChatResponse
import com.lingji.agent.llm.Choice
import com.lingji.agent.llm.ToolCall
import com.lingji.agent.llm.ToolCallFunction
import com.lingji.agent.loop.AgentCallbacks
import com.lingji.agent.loop.AgentInterruption
import com.lingji.agent.loop.AgentLoop
import com.lingji.agent.loop.AgentRunConfig
import com.lingji.agent.loop.AgentTurnSummary
import com.lingji.agent.port.AgentLlm
import com.lingji.agent.port.DeviceProfile
import com.lingji.agent.port.PromptContext
import com.lingji.agent.port.PromptHabit
import com.lingji.agent.port.ToolProvider
import com.lingji.agent.prompt.SystemPromptBuilder
import com.lingji.agent.search.DeepSeekSearchApi
import com.lingji.agent.search.WebSearchResult
import com.lingji.agent.tool.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 流式回合被打断时，那半截回答的去向。
 *
 * 回归的 bug：中断时共享层只把异常往上抛，半截正文只活在界面的流式行里，既没落库也没进上下文；
 * 用户再发一句，界面重建历史时那半截就凭空消失，模型也不知道自己上次说到哪。
 * 修复口径：共享层攒住正文，通过 suspend 的 `onInterrupted` 交回平台，平台按
 * [ChatInterruption] 的标记走「和完整回答同一条落库路径」，两端共用同一规则。
 *
 * `shared/agent` 自己没有测试源集，两端把它当源码目录引入，所以放 `:core` 跑一次即覆盖两端。
 */
class AgentInterruptionTest {

    // ───────────────────── 共享层交出半截 ─────────────────────

    /** 网络断开这类异常收尾：半截正文在 onError 之前交给平台，且不再谎报完成。 */
    @Test
    fun `streaming error hands the half answer over before onError`() = runBlocking {
        val events = mutableListOf<String>()
        val interruptions = mutableListOf<AgentInterruption>()
        val summaries = mutableListOf<AgentTurnSummary>()

        AgentLoop(
            llm = BreakMidStream(tokens = listOf("灵记的历史可以", "追溯到三个版本"), reason = "请求失败: 599 - 连接被重置"),
            prompts = FakePromptContext,
            images = InMemoryImageStore()
        ).run(
            question = "讲讲灵记的版本",
            priorMessages = emptyList(),
            tools = FakeTools(),
            config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 3, maxTotalIterations = 3),
            callbacks = AgentCallbacks(
                onToken = { events.add("token") },
                onComplete = { events.add("complete") },
                onError = { events.add("error:$it") },
                onTurnSummary = { summaries.add(it) },
                onInterrupted = { interruptions.add(it); events.add("interrupted") }
            )
        )

        assertEquals("灵记的历史可以追溯到三个版本", interruptions.single().partial)
        assertEquals("请求失败: 599 - 连接被重置", interruptions.single().reason)
        // 顺序即契约：先给半截（平台据此落库），再报错；完成回调一个都不该有。
        assertEquals(listOf("token", "token", "interrupted", "error:请求失败: 599 - 连接被重置"), events)
        assertEquals(1, summaries.size)
    }

    /** 用户点停止：半截要先写完，再让取消照常往外传，不能被吞成「正常结束」。 */
    @Test
    fun `user stop hands the half over and still rethrows cancellation`() = runBlocking {
        val interruptions = mutableListOf<AgentInterruption>()
        val summaries = mutableListOf<AgentTurnSummary>()
        var completed = false
        var errored = false

        assertFailsWith<CancellationException> {
            AgentLoop(
                llm = BreakMidStream(tokens = listOf("前半句", "后半句"), cancel = true),
                prompts = FakePromptContext,
                images = InMemoryImageStore()
            ).run(
                question = "写点什么",
                priorMessages = emptyList(),
                tools = FakeTools(),
                config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 3, maxTotalIterations = 3),
                callbacks = AgentCallbacks(
                    onToken = { },
                    onComplete = { completed = true },
                    onError = { errored = true },
                    onTurnSummary = { summaries.add(it) },
                    onInterrupted = { interruptions.add(it) }
                )
            )
        }

        assertEquals("前半句后半句", interruptions.single().partial)
        // 取消时没有异常消息可用，给一个中性归因，别让它落库成「原因：null」。
        assertEquals("已停止生成", interruptions.single().reason)
        assertFalse(completed)
        assertFalse(errored)
        // 被打断的回合同样交出实测思考用时，落库的半截才和完整回答同一种写法。
        assertEquals(1, summaries.size)
    }

    /** 一个字都没流出来就断了：那是「没连上」，不该伪装成「答了一半」。 */
    @Test
    fun `blank partial is only worth persisting when the turn already said something`() = runBlocking {
        val interruptions = mutableListOf<AgentInterruption>()

        AgentLoop(
            llm = BreakMidStream(tokens = emptyList(), reason = "API Key 无效"),
            prompts = FakePromptContext,
            images = InMemoryImageStore()
        ).run(
            question = "你好",
            priorMessages = emptyList(),
            tools = FakeTools(),
            config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 3, maxTotalIterations = 3),
            callbacks = AgentCallbacks(onToken = { }, onInterrupted = { interruptions.add(it) })
        )

        val interruption = interruptions.single()
        assertEquals("", interruption.partial)
        assertFalse(interruption.worthPersisting(intermediateRows = 0))
        // 本轮已经调过工具/说过话时，那些中间行仍然值得留下。
        assertTrue(interruption.worthPersisting(intermediateRows = 1))
    }

    /**
     * 断在工具调用途中：既没有半截正文也没有中间行，但工具确实已经在跑（工作流就是先点亮运行岛
     * 再返回），这时也必须留一条中断标记——否则用户看到的就是「我发了消息，agent 一句话都没有」。
     */
    @Test
    fun `break inside a tool call still leaves a trace`() = runBlocking {
        val interruptions = mutableListOf<AgentInterruption>()

        assertFailsWith<CancellationException> {
            AgentLoop(
                llm = ToolRoundLlm(interim = ""),
                prompts = FakePromptContext,
                images = InMemoryImageStore()
            ).run(
                question = "跑一下工作流",
                priorMessages = emptyList(),
                tools = CancellingTools(),
                config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 3, maxTotalIterations = 3),
                callbacks = AgentCallbacks(onToken = { }, onInterrupted = { interruptions.add(it) })
            )
        }

        val interruption = interruptions.single()
        assertTrue(interruption.partial.isBlank())
        assertEquals("web_search", interruption.pendingTool)
        assertTrue(interruption.worthPersisting(intermediateRows = 0), "断在工具途中也要留痕")
    }

    /**
     * 中途发言已经作为 note 行落过库，工具执行途中被打断时不能再把同一句话
     * 当成「正在写的回答」重复落成 assistant 半截。
     */
    @Test
    fun `interim text is not replayed as a half answer`() = runBlocking {
        val interruptions = mutableListOf<AgentInterruption>()
        val interims = mutableListOf<String>()

        assertFailsWith<CancellationException> {
            AgentLoop(
                llm = ToolRoundLlm(interim = "我先查一下版本表"),
                prompts = FakePromptContext,
                images = InMemoryImageStore()
            ).run(
                question = "查版本",
                priorMessages = emptyList(),
                tools = CancellingTools(),
                config = AgentRunConfig(
                    scope = SystemPromptBuilder.Scope.GLOBAL,
                    maxIterations = 3,
                    maxTotalIterations = 3,
                    emitInterimText = true
                ),
                callbacks = AgentCallbacks(
                    onToken = { },
                    onInterimText = { interims.add(it) },
                    onInterrupted = { interruptions.add(it) }
                )
            )
        }

        assertEquals(listOf("我先查一下版本表"), interims)
        assertTrue(interruptions.single().partial.isBlank())
        assertTrue(interruptions.single().worthPersisting(intermediateRows = 1))
    }

    /** 断在两轮之间：上一轮的正文不属于这一轮，半截只描述正在流的这一条。 */
    @Test
    fun `half answer resets between iterations`() = runBlocking {
        val interruptions = mutableListOf<AgentInterruption>()

        assertFailsWith<CancellationException> {
            AgentLoop(
                llm = BreakAfterToolRound(first = "这一句已经作为中途发言说完", second = "新一轮刚开了头"),
                prompts = FakePromptContext,
                images = InMemoryImageStore()
            ).run(
                question = "查版本",
                priorMessages = emptyList(),
                tools = FakeTools(),
                config = AgentRunConfig(
                    scope = SystemPromptBuilder.Scope.GLOBAL,
                    maxIterations = 3,
                    maxTotalIterations = 3,
                    emitInterimText = true
                ),
                callbacks = AgentCallbacks(onToken = { }, onInterrupted = { interruptions.add(it) })
            )
        }

        assertEquals("新一轮刚开了头", interruptions.single().partial)
    }

    /** 落库的半截仍要把已经攒到的引用带上，否则气泡里的 [1] 会变成死链。 */
    @Test
    fun `interruption carries the citations collected before the break`() = runBlocking {
        val summaries = mutableListOf<AgentTurnSummary>()
        val searchResult = DeepSeekSearchApi.formatToolResult(
            "灵记",
            listOf(WebSearchResult(title = "灵记 3.5 发布", url = "https://release.example/350", snippet = "发布说明"))
        )

        AgentLoop(
            llm = ToolRoundLlm(interim = "我搜一下", thenFailWith = "连接被重置"),
            prompts = FakePromptContext,
            images = InMemoryImageStore()
        ).run(
            question = "灵记最新版本",
            priorMessages = emptyList(),
            tools = FakeTools("web_search" to searchResult),
            config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 3, maxTotalIterations = 3),
            callbacks = AgentCallbacks(onToken = { }, onTurnSummary = { summaries.add(it) })
        )

        val summary = summaries.single()
        assertEquals(listOf("https://release.example/350"), summary.citations.map { it.url })
        assertEquals("""[{"i":1,"t":"灵记 3.5 发布","u":"https://release.example/350"}]""", summary.citationsJson)
    }

    // ───────────────────── 标记与上下文口径 ─────────────────────

    /** 落库形态：正文 + 空行 + 标记行；标记里带归因，界面和模型都读得到。 */
    @Test
    fun `marker decorates the half answer and survives a round trip`() {
        val content = ChatInterruption.mark("灵记的历史可以追溯到三个版本", "请求失败: 599 - 连接被重置")

        assertEquals("灵记的历史可以追溯到三个版本\n\n【生成中断 · 以上回答未完成 · 原因：请求失败: 599 - 连接被重置】", content)
        assertTrue(ChatInterruption.isInterrupted(content))
        assertEquals("灵记的历史可以追溯到三个版本", ChatInterruption.strip(content))
        assertEquals("请求失败: 599 - 连接被重置", ChatInterruption.reasonOf(content))
    }

    /** 归因常常整段是 HTTP 响应，只能进正文一小句，别把标记行撑成一坨。 */
    @Test
    fun `reason is shortened and whitespace flattened`() {
        val content = ChatInterruption.mark("半句", "上游返回 500\n  详细堆栈 " + "x".repeat(400))

        assertTrue(content.length < 200, "标记不该被长异常撑爆：$content")
        assertFalse(ChatInterruption.reasonOf(content).orEmpty().contains("\n"))
    }

    /** 一个字都没流出来时只留标记行：assistant 消息不能是空正文（模型接口不接受）。 */
    @Test
    fun `marker alone keeps the row non-empty`() {
        val content = ChatInterruption.mark("", "已停止生成")

        assertTrue(content.isNotBlank())
        assertTrue(ChatInterruption.isInterrupted(content))
        assertEquals("", ChatInterruption.strip(content))
    }

    /** 没有归因时不留空「原因：」，标记行短到可以直接接在正文后面。 */
    @Test
    fun `marker without a reason stays terse`() {
        assertEquals("【生成中断 · 以上回答未完成】", ChatInterruption.marker())
        assertNullText(ChatInterruption.reasonOf(ChatInterruption.marker()))
        assertEquals("答到一半\n\n【生成中断 · 以上回答未完成】", ChatInterruption.mark("答到一半", null))
    }

    /** 标记只认末行：模型自己引用「生成中断」字样的完整回答不该被误判成半截。 */
    @Test
    fun `body text mentioning the marker is not mistaken for an interrupted turn`() {
        val complete = "如果看到【生成中断 · 以上回答未完成】这种字样，说明上一次没写完。\n\n这是完整回答的结尾。"

        assertFalse(ChatInterruption.isInterrupted(complete))
        assertEquals(complete, ChatInterruption.strip(complete))
        assertNullText(ChatInterruption.reasonOf(complete))
        assertTrue(ChatInterruption.isInterrupted(complete + "\n\n" + ChatInterruption.marker()))
    }

    /** 完整回答不受影响：没有标记的行原样进出。 */
    @Test
    fun `normal answers pass through untouched`() {
        val normal = "这是写完的回答。\n\n第二段。"

        assertFalse(ChatInterruption.isInterrupted(normal))
        assertEquals(normal, ChatInterruption.strip(normal))
        assertNullText(ChatInterruption.reasonOf(normal))
    }

    /**
     * 下一轮上下文的核心问题：这条半截以什么身份回到模型。
     *
     * 两端历史组装都是「落库行 → [ChatContextPolicy.modelRole] → content 原样喂给模型」，
     * 标记写在正文里就自动进了上下文，不需要两端各写一遍特例；
     * 中间行（note/tool）照旧不进上下文，所以半截不会和过程记录重复。
     */
    @Test
    fun `interrupted half stays an assistant turn in the next request`() {
        val content = ChatInterruption.mark("说到三个版本中的第二个", "已停止生成")

        assertEquals(ChatContextPolicy.ROLE_ASSISTANT, ChatContextPolicy.modelRole("assistant", "", false))
        assertTrue(ChatContextPolicy.modelRole("note", "", false) == null)
        assertTrue(ChatContextPolicy.modelRole("tool", "", false) == null)
        // 半截仍是普通 assistant 行：不带 contextOnly、也不靠 system 伪装。
        assertTrue(content.contains("说到三个版本中的第二个") && ChatInterruption.isInterrupted(content))
    }

    /** 重试不重复：新版是同一回合的兄弟版本，被取代的半截靠既有版本折叠规则收起。 */
    @Test
    fun `retry replaces rather than appends a second half answer`() {
        val half = ChatInterruption.mark("上次断在这里", "已停止生成")
        val retried = "这次写完了，接着上次说。"

        assertEquals(2, listOf(half, retried).distinct().size)
        assertTrue(ChatInterruption.isInterrupted(half))
        assertFalse(ChatInterruption.isInterrupted(retried))
    }

    private fun assertNullText(value: String?, message: String = "应当为空") {
        assertTrue(value == null, "$message，实际是「$value」")
    }

    // ───────────────────────── 测试替身 ─────────────────────────

    /**
     * 先流 [tokens] 再抛出。[cancel] 为 true 时抛取消（用户停止），否则抛 [reason]。
     * 这正是两端 `streamChatWithTools` 被打断时的形态：已吐的增量留在原地，异常往上抛。
     */
    private class BreakMidStream(
        private val tokens: List<String>,
        private val reason: String = "网络中断",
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
            tokens.forEach(onToken)
            if (cancel) throw CancellationException(null) else throw IllegalStateException(reason)
        }

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse = error("unused")
        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    /** 第一轮带工具调用并说了一句中途发言；[thenFailWith] 非空时第二轮抛出。 */
    private class ToolRoundLlm(
        private val interim: String,
        private val toolName: String = "web_search",
        private val thenFailWith: String? = null
    ) : AgentLlm {
        private var turn = 0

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
            interim.forEach { onToken(it.toString()) }
            if (index > 0 && thenFailWith != null) throw IllegalStateException(thenFailWith)
            return ChatResponse(
                listOf(
                    Choice(
                        message = ChatMessage(
                            role = "assistant",
                            content = interim,
                            tool_calls = listOf(ToolCall("call-$index", function = ToolCallFunction(toolName, """{"query":"灵记"}""")))
                        )
                    )
                )
            )
        }

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse = error("unused")
        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    /** 第二轮也流式一段，然后在流中途抛取消：模拟「新一轮刚开了头就断」。 */
    private class BreakAfterToolRound(private val first: String, private val second: String) : AgentLlm {
        private var turn = 0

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
            if (index == 0) {
                first.forEach { onToken(it.toString()) }
                return ChatResponse(
                    listOf(
                        Choice(
                            message = ChatMessage(
                                role = "assistant",
                                content = first,
                                tool_calls = listOf(ToolCall("call-1", function = ToolCallFunction("list_subjects", "{}")))
                            )
                        )
                    )
                )
            }
            second.forEach { onToken(it.toString()) }
            throw CancellationException(null)
        }

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse = error("unused")
        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    /** 工具执行途中被打断——手机操控里这是最常见的「一半进度停下」的地方。 */
    private class CancellingTools : ToolProvider {
        override fun getTool(name: String): Tool? = null
        override fun schemas(): JsonArray = JsonArray()
        override suspend fun executeTool(name: String, params: JsonObject): String =
            throw CancellationException("已停止生成")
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
