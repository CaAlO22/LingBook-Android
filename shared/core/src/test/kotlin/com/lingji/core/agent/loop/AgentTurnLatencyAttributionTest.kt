package com.lingji.core.agent.loop

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ChatResponse
import com.lingji.agent.llm.Choice
import com.lingji.agent.llm.ToolCall
import com.lingji.agent.llm.ToolCallFunction
import com.lingji.agent.loop.AgentCallbacks
import com.lingji.agent.loop.AgentLoop
import com.lingji.agent.loop.AgentRunConfig
import com.lingji.agent.loop.AgentTurnSummary
import com.lingji.agent.port.AgentLlm
import com.lingji.agent.port.DeviceProfile
import com.lingji.agent.port.PromptContext
import com.lingji.agent.port.PromptHabit
import com.lingji.agent.port.ToolProvider
import com.lingji.agent.prompt.SystemPromptBuilder
import com.lingji.agent.tool.Tool
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「一次回合到底慢在哪」的计时口径取证，对应现场反馈：
 * 同一个 `list_fragments` 连调 7 次，正文开始前累计到「思考 312 秒」。
 *
 * 用假钟把一个回合切成三段可控时间，看 [com.lingji.agent.loop.AgentTurnTrace] 把哪些算进思考用时：
 *
 * 1. **空档**（请求上传 + 服务端排队 + prefill，即首个推理增量之前）→ 不计入；
 * 2. **推理窗口**（首个推理增量 → 该轮流结束 / 正文首字）→ 计入；
 * 3. **工具执行** → 完全不计入（`AgentLoop` 在 `streamChat` 返回后先 `closeSegment()` 再跑工具）。
 *
 * 顺带盯两件事：每轮上送的报文是否只增不减（全量重发历史 + N 份同样的工具结果），
 * 以及 `keepReasoning`（MiMo 开思考时为 true）会不会把历史思考原文一起越叠越大。
 */
class AgentTurnLatencyAttributionTest {

    /** 每轮各阶段的时间预算（毫秒），凑出一个与现场同量级的回合。 */
    private class Budget(
        /** 调工具的那几轮，收尾还有一轮只出正文。 */
        val toolRounds: Int = 7,
        /** 请求发出 → 首个推理增量之前：上传 + 排队 + prefill。 */
        val gapMillis: Long = 4_000L,
        val reasoningDeltas: Int = 5,
        val reasoningStepMillis: Long = 7_000L,
        /** 最后一个推理增量之后、流结束之前（工具参数还在吐 token）：仍算在推理窗口内。 */
        val argTailMillis: Long = 0L,
        /** 正文首字之前的最后一段等待：这段是推理窗口的自然终点。 */
        val answerGapMillis: Long = 7_000L,
        val toolMillis: Long = 60L
    ) {
        /** 工具轮被计入思考的窗口：首个推理增量 → 整条流结束。 */
        val toolRoundWindow: Long get() = (reasoningDeltas - 1) * reasoningStepMillis + argTailMillis

        /** 收尾轮的窗口：首个推理增量 → 正文首字。 */
        val finalRoundWindow: Long get() = (reasoningDeltas - 1) * reasoningStepMillis + answerGapMillis

        val thinkingMillis: Long get() = toolRounds * toolRoundWindow + finalRoundWindow

        /** 推理段闭合时界面上会看到的累计值序列（每调完一次工具刷新一次）。 */
        val cumulativeAtToolCall: List<Long> get() = (1..toolRounds).map { toolRoundWindow * it }
    }

    @Test
    fun `thinking time counts reasoning windows only, not tool runs or first-token gaps`() = runBlocking {
        val budget = Budget()
        val clock = FakeClock()
        val llm = FragmentLoopLlm(budget = budget, clock = clock)
        val tools = SlowFragmentTool(result = fragmentPayload(), clock = clock, millis = budget.toolMillis)
        val elapsed = mutableListOf<Long>()
        val elapsedAtToolCall = mutableListOf<Long>()
        val summaries = mutableListOf<AgentTurnSummary>()

        AgentLoop(llm = llm, prompts = FakePromptContext, images = InMemoryImageStore(), nanoClock = clock::nanos)
            .run(
                question = "凌晨 4 到 6 点有没有大量碎片录入",
                priorMessages = emptyList(),
                tools = tools,
                config = AgentRunConfig(
                    scope = SystemPromptBuilder.Scope.GLOBAL,
                    maxIterations = 30,
                    maxTotalIterations = 80,
                    emitInterimText = true
                ),
                callbacks = AgentCallbacks(
                    onToken = { },
                    onThinkingElapsed = { elapsed.add(it) },
                    onToolCall = { _, _, _ -> elapsedAtToolCall.add(elapsed.lastOrNull() ?: 0L) },
                    onTurnSummary = { summaries.add(it) },
                    onComplete = { }
                )
            )

        val summary = summaries.single()
        assertEquals(budget.thinkingMillis, summary.thinkingMillis, "思考用时 = 各轮推理窗口之和")

        // 墙上时间 = 空档 + 推理窗口 + 工具执行，比展示出来的数字大。
        val wall = clock.totalMillis()
        val expectedWall = budget.gapMillis * (budget.toolRounds + 1) +
            budget.thinkingMillis +
            budget.toolMillis * budget.toolRounds
        assertEquals(expectedWall, wall, "回合墙钟还应包含没被记账的空档与工具时间")
        assertTrue(wall > summary.thinkingMillis)

        // 跨轮累计，且工具执行时间没有混进来：第 k 次工具调用带回的累计值正好是 k 个窗口。
        assertEquals(budget.cumulativeAtToolCall, elapsedAtToolCall)
        // 刷新值单调不减，收尾值等于最后一次流式刷新：平台落库与界面显示不会跳数。
        assertEquals(elapsed, elapsed.sorted())
        assertEquals(elapsed.last(), summary.thinkingMillis)
        println(
            "[latency] wall=${wall}ms thinking=${summary.thinkingMillis}ms " +
                "unbilled gap=${wall - summary.thinkingMillis}ms (upload+queue+prefill ${budget.gapMillis}x8, tools ${budget.toolMillis}x7)"
        )
        println("[latency] elapsed at each tool call = $elapsedAtToolCall")
    }

    @Test
    fun `token streaming after the last reasoning delta is billed as thinking`() = runBlocking {
        // 工具轮的响应没有正文增量，闭合点是整条流结束：模型「想完之后」把 tool_call
        // 参数一个个 token 吐出来的时间也记在思考账上。给 3 秒尾巴看它是否被算进去。
        val budget = Budget(argTailMillis = 3_000L)
        val clock = FakeClock()
        val summaries = mutableListOf<AgentTurnSummary>()

        AgentLoop(
            llm = FragmentLoopLlm(budget = budget, clock = clock),
            prompts = FakePromptContext,
            images = InMemoryImageStore(),
            nanoClock = clock::nanos
        ).run(
            question = "凌晨 4 到 6 点有没有大量碎片录入",
            priorMessages = emptyList(),
            tools = SlowFragmentTool(result = "{}", clock = clock, millis = budget.toolMillis),
            config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 30, maxTotalIterations = 80),
            callbacks = AgentCallbacks(onToken = { }, onTurnSummary = { summaries.add(it) })
        )

        val expected = budget.toolRounds * budget.toolRoundWindow + budget.finalRoundWindow
        assertEquals(expected, summaries.single().thinkingMillis)
        // 与 argTail=0 的基线相比，思考用时正好多出 7×3 秒：这段其实是出参数，不是在想。
        assertEquals(budget.toolRounds * 3_000L, expected - Budget().thinkingMillis)
    }

    @Test
    fun `every round resends the whole history and every earlier tool result`() = runBlocking {
        val budget = Budget()
        val clock = FakeClock()
        val payload = fragmentPayload()
        val llm = FragmentLoopLlm(budget = budget, clock = clock)

        AgentLoop(
            llm = llm, prompts = FakePromptContext, images = InMemoryImageStore(), nanoClock = clock::nanos
        ).run(
            question = "凌晨 4 到 6 点有没有大量碎片录入",
            priorMessages = emptyList(),
            tools = SlowFragmentTool(result = payload, clock = clock, millis = budget.toolMillis),
            config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 30, maxTotalIterations = 80),
            callbacks = AgentCallbacks(onToken = { })
        )

        val sizes = llm.requestBytes
        assertEquals(budget.toolRounds + 1, sizes.size)
        for (i in 1 until sizes.size) {
            assertTrue(sizes[i] > sizes[i - 1], "第 ${i + 1} 轮请求比上一轮更大：历史只增不减")
        }
        // 末轮请求里同时装着 7 份完全相同的碎片清单（同参重调，结果不折叠、不去重）。
        val lastRound = Gson().toJson(llm.receivedMessages.last())
        val copies = Regex("frag-0").findAll(lastRound).count()
        assertEquals(budget.toolRounds, copies)
        assertTrue(
            sizes.last() > payload.length * budget.toolRounds,
            "末轮请求至少被同一份工具结果撑到 ${payload.length * budget.toolRounds} 字节以上"
        )
        println("[latency] fragment payload per call = ${payload.toByteArray(Charsets.UTF_8).size} bytes")
        println("[latency] request bytes per round = $sizes")
        println("[latency] last round / first round = ${sizes.last() / sizes.first()}x")
    }

    @Test
    fun `keepReasoning makes the resent history grow far faster`() = runBlocking {
        val budget = Budget()

        suspend fun runOnce(keepReasoning: Boolean): Pair<Int, Int> {
            val clock = FakeClock()
            val llm = FragmentLoopLlm(budget = budget, clock = clock, keepReasoning = keepReasoning)
            AgentLoop(
                llm = llm, prompts = FakePromptContext, images = InMemoryImageStore(), nanoClock = clock::nanos
            ).run(
                question = "凌晨 4 到 6 点有没有大量碎片录入",
                priorMessages = emptyList(),
                tools = SlowFragmentTool(result = fragmentPayload(), clock = clock, millis = budget.toolMillis),
                config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 30, maxTotalIterations = 80),
                callbacks = AgentCallbacks(onToken = { })
            )
            return llm.requestBytes.first() to llm.requestBytes.last()
        }

        val (stripFirst, stripLast) = runOnce(keepReasoning = false)
        val (keepFirst, keepLast) = runOnce(keepReasoning = true)

        // 首轮请求一模一样：历史里还没有思考原文。
        assertEquals(stripFirst, keepFirst)
        // 末轮多出来的字节 ≈ 7 条 assistant 消息各自带的思考原文。
        val extra = keepLast - stripLast
        assertEquals(budget.toolRounds * reasoningBytesPerMessage(), extra, "回传的思考原文按条累加进每一轮请求")
        assertTrue(extra > budget.toolRounds * REASONING_STORED_CHARS)
    }

    // ───────────────────── 测试脚手架 ─────────────────────

    private class FakeClock {
        private var millis = 0L
        fun nanos(): Long = millis * 1_000_000L
        fun advance(value: Long) {
            millis += value
        }

        fun totalMillis(): Long = millis
    }

    /**
     * 按现场形态脚本化的模型：前 [Budget.toolRounds] 轮只推理 + 发一个 `list_fragments`，
     * 最后一轮推理后开始出正文。所有时间都走 [FakeClock]，所以断言里的毫秒数可精确核算。
     */
    private class FragmentLoopLlm(
        private val budget: Budget,
        private val clock: FakeClock,
        private val keepReasoning: Boolean = false
    ) : AgentLlm {
        private var turn = 0
        val receivedMessages = mutableListOf<List<ChatMessage>>()
        val requestBytes = mutableListOf<Int>()

        override suspend fun hasAssistant() = false
        override suspend fun keepReasoning() = keepReasoning
        override suspend fun keepAssistantReasoning() = keepReasoning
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
            requestBytes += Gson().toJson(messages).toByteArray(Charsets.UTF_8).size

            // ① 请求上传 + 服务端排队 + prefill：发生在首个增量之前。
            clock.advance(budget.gapMillis)
            // ② 推理窗口。
            onReasoning("推理增量$index")
            repeat(budget.reasoningDeltas - 1) {
                clock.advance(budget.reasoningStepMillis)
                onReasoning("推理增量$index-$it")
            }
            if (index >= budget.toolRounds) {
                clock.advance(budget.answerGapMillis)
                val answer = "4 点到 6 点之间共录入 12 条碎片。"
                onToken(answer)
                return ChatResponse(listOf(Choice(message = ChatMessage(role = "assistant", content = answer))))
            }
            // ③ 想完了还在吐 tool_call 参数：这段仍落在未闭合的推理窗口里。
            if (budget.argTailMillis > 0) clock.advance(budget.argTailMillis)
            return ChatResponse(
                listOf(
                    Choice(
                        message = ChatMessage(
                            role = "assistant",
                            content = "",
                            reasoning_content = "R".repeat(REASONING_STORED_CHARS),
                            tool_calls = listOf(
                                ToolCall(
                                    id = "call-$index",
                                    function = ToolCallFunction(
                                        name = "list_fragments",
                                        arguments = """{"subject_id":"s1"}"""
                                    )
                                )
                            )
                        )
                    )
                )
            )
        }

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse =
            error("unused")

        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    /** 工具执行：真实路径要跑 Room 查询 + JSON 序列化，这里用假钟记一段时间。 */
    private class SlowFragmentTool(
        private val result: String,
        private val clock: FakeClock,
        private val millis: Long
    ) : ToolProvider {
        val callArgs = mutableListOf<String>()

        override fun getTool(name: String): Tool? = null
        override fun schemas(): JsonArray = JsonArray()
        override suspend fun executeTool(name: String, params: JsonObject): String {
            callArgs += "$name$params"
            clock.advance(millis)
            return result
        }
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

    /** 与 `FragmentTools.ListFragments` 同字段形态的合成返回体：400 条 × 60 字正文。 */
    private fun fragmentPayload(count: Int = 400, contentChars: Int = 60): String {
        val body = "碎片".repeat(contentChars / 2)
        return buildString {
            append('[')
            for (i in 0 until count) {
                if (i > 0) append(',')
                append(
                    """{"id":"frag-$i","content":"记录$body",""" +
                        """"timestamp":1733400000000,"is_merged":false,"orphaned":false}"""
                )
            }
            append(']')
        }
    }

    /** 一条 assistant 消息带上思考原文后，Gson 序列化多出多少字节（含字段名与转义）。 */
    private fun reasoningBytesPerMessage(): Int {
        val probe = ChatMessage(
            role = "assistant",
            content = "",
            tool_calls = listOf(ToolCall("call-1", function = ToolCallFunction("list_fragments", "{}")))
        )
        val with = Gson().toJson(probe.copy(reasoning_content = "R".repeat(REASONING_STORED_CHARS)))
            .toByteArray(Charsets.UTF_8).size
        val without = Gson().toJson(probe).toByteArray(Charsets.UTF_8).size
        return with - without
    }

    companion object {
        /** 每条 assistant 消息回传的思考原文字符数（纯 ASCII，1 字符 = 1 字节）。 */
        const val REASONING_STORED_CHARS = 200
    }
}
