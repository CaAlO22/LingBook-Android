package com.lingji.core.agent.workflow

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ChatResponse
import com.lingji.agent.llm.Choice
import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowNode
import com.lingji.agent.model.WorkflowRun
import com.lingji.agent.model.WorkflowRunMessage
import com.lingji.agent.port.AgentLlm
import com.lingji.agent.port.DeviceProfile
import com.lingji.agent.port.NoticeSink
import com.lingji.agent.port.RunLogSink
import com.lingji.agent.port.RunStatusSink
import com.lingji.agent.port.SettingsSource
import com.lingji.agent.port.ToolProvider
import com.lingji.agent.port.WorkflowRunStore
import com.lingji.agent.port.WorkflowStore
import com.lingji.agent.tool.Tool
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.agent.workflow.WorkflowRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.system.measureTimeMillis

/**
 * 「点了停止却没停下来」在编排层的回归。
 *
 * Bug 2 有三层原因，这里各覆盖一层：
 * 1. 运行状态点亮与协程登记的顺序——旧实现先点亮再登记，那一瞬间点「停止」在
 *    [WorkflowRunner] 里找不到任何活动运行，取消落空、工作流照旧跑完；
 * 2. 取消要能真正打断在飞的那一回合，而不是等它跑完才落终态
 *    （网络层那半边在 Android 侧 LLMServiceStreamCancelTest 里覆盖）；
 * 3. 取消收尾期间运行不能被判成僵尸——否则页面刷新把「用户终止」改写成
 *    「应用曾被系统终止」，用户以为按钮没反应。
 */
class WorkflowStopTest {

    /** 一回合慢慢吐 5 秒 token 的模型桩：模拟「流式响应正在飞」，取消必须打断它。 */
    private class SlowLlm(
        private val tokenDelayMs: Long = 50L,
        private val tokensPerTurn: Int = 100
    ) : AgentLlm {
        val turns = AtomicInteger()
        val emitted = AtomicInteger()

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
            turns.incrementAndGet()
            repeat(tokensPerTurn) {
                onToken("滴")
                emitted.incrementAndGet()
                delay(tokenDelayMs)
            }
            // 没有工具调用：编排层会再催一次，于是 turns 继续涨——正好用来验证取消后不再开新回合
            return ChatResponse(choices = listOf(Choice(ChatMessage("assistant", "还没说完"))))
        }

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse =
            error("unused")

        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    private class FakeRuns : WorkflowRunStore {
        @Volatile var current: WorkflowRun? = null
            private set

        /** 终态落库前的钩子：用来把「取消还没写完、库里仍是 running」的竞争窗口稳定下来。 */
        @Volatile var onBeforeFinish: (suspend (id: String, status: String) -> Unit)? = null
        private val messageList = CopyOnWriteArrayList<WorkflowRunMessage>()

        override suspend fun run(id: String) = current?.takeIf { it.id == id }
        override suspend fun active() = listOfNotNull(current).filter { it.status == "running" }
        override suspend fun recent(limit: Int) = listOfNotNull(current)
        override suspend fun insert(run: WorkflowRun) { current = run }
        override suspend fun updateProgress(
            id: String, nodeIndex: Int, nodeName: String, handoff: String, status: String, at: Long
        ) {
            current = current?.copy(
                currentNodeIndex = nodeIndex,
                currentNodeName = nodeName,
                handoff = handoff,
                status = status,
                updatedAt = at
            )
        }

        override suspend fun setPaused(id: String, question: String, image: String?, at: Long) {
            current = current?.copy(status = "paused", pendingQuestion = question, pendingImage = image)
        }

        override suspend fun updateVisitCount(id: String, count: Int, at: Long) {
            current = current?.copy(visitCount = count)
        }

        override suspend fun finish(id: String, status: String, at: Long) {
            onBeforeFinish?.invoke(id, status)
            current = current?.copy(status = status, updatedAt = at)
        }

        override suspend fun insertMessage(message: WorkflowRunMessage) { messageList += message }
        override suspend fun messages(runId: String) = messageList.toList()
    }

    private class FakeStore(private val nodes: List<WorkflowNode>) : WorkflowStore {
        override suspend fun all() = listOf(Workflow("wf", "签到", "", 1L, 1L))
        override suspend fun byId(id: String) = Workflow("wf", "签到", "", 1L, 1L)
        override suspend fun byName(name: String) = null
        override suspend fun nodes(workflowId: String) = nodes
        override suspend fun nodeById(nodeId: String) = nodes.firstOrNull { it.id == nodeId }
        override suspend fun insert(workflow: Workflow) = Unit
        override suspend fun update(id: String, name: String, description: String, updatedAt: Long) = Unit
        override suspend fun delete(id: String) = Unit
        override suspend fun insertNode(node: WorkflowNode) = Unit
        override suspend fun updateNode(node: WorkflowNode) = Unit
        override suspend fun deleteNodes(workflowId: String) = Unit
    }

    private object FakeDevice : DeviceProfile {
        override val agentName = "手机操作"
        override val deviceLabel = "手机"
        override val personaLine = ""
        override val rules = "测试规则"
        override val visualRules = ""
        override val nodeRules = ""
        override suspend fun prepare(): String? = null
    }

    private object EmptyTools : ToolProvider {
        override fun getTool(name: String): Tool? = null
        override fun schemas() = JsonArray()
        override suspend fun executeTool(name: String, params: JsonObject) = "{}"
    }

    private fun node(index: Int, name: String) = WorkflowNode(
        id = "wf-n$index",
        workflowId = "wf",
        orderIndex = index,
        name = name,
        markdown = """
            #描述
            打开应用
            #代理者
            手机操作
            #操作与结束条件
            到达首页
            #下个节点名称
            ${WorkflowMarkdown.END}
        """.trimIndent(),
        createdAt = 1L,
        updatedAt = 1L
    )

    private fun runner(
        llm: AgentLlm,
        runs: FakeRuns,
        status: RunStatusSink
    ) = WorkflowRunner(
        llm = llm,
        settings = object : SettingsSource {
            override suspend fun isConfigured() = true
        },
        tools = EmptyTools,
        store = FakeStore(listOf(node(0, "开始"))),
        runs = runs,
        logs = object : RunLogSink {
            override suspend fun log(message: WorkflowRunMessage) = runs.insertMessage(message)
        },
        notices = object : NoticeSink {
            override suspend fun notifyResult(title: String, text: String) = Unit
        },
        status = status,
        images = InMemoryImageStore(),
        device = FakeDevice
    )

    private val silentStatus = object : RunStatusSink {
        override fun syncWorkflow(runId: String, running: Boolean, taskName: String, nodeName: String, detail: String) = Unit
        override fun syncWorkflowStream(runId: String, reasoningLine: String, outputLine: String) = Unit
    }

    /**
     * 取消要打断在飞的那一回合：模型这一轮本来还要吐 4 秒多，点停止后必须立刻收尾。
     * 旧实现里这段 join 会一直等到本轮流式响应读完才返回（Android 侧实测 46 秒）。
     */
    @Test
    fun cancelWhileNodeIsStreaming_finishesRunImmediately() = runBlocking {
        val llm = SlowLlm()
        val runs = FakeRuns()
        val runner = runner(llm, runs, silentStatus)
        val runId = runner.start("wf")
        withTimeout(3_000) { while (llm.emitted.get() < 3) delay(20) }
        assertTrue(llm.turns.get() >= 1, "模型这一轮没有跑起来，测不到取消")

        val waitMs = measureTimeMillis { runner.cancel(runId) }

        assertTrue(waitMs < 1_500, "cancel 用了 ${waitMs}ms，说明没打断在飞的回合")
        assertEquals("aborted", runs.current?.status)
        assertFalse(runner.isRunning(runId))
        val turnsAtCancel = llm.turns.get()
        delay(400)
        assertEquals(turnsAtCancel, llm.turns.get(), "取消之后又开了新的模型回合")
    }

    /**
     * 回归主案：**岛刚点亮「停止」、执行协程还没真正开跑**这一刻点停止。
     *
     * 旧实现先 `status.syncWorkflow(running = true)` 再 `activeRuns[runId] = scope.launch { }`，
     * 于是这次取消在 [WorkflowRunner] 里找不到活动运行（`activeRuns` 还是空的），
     * 只能把库里的状态改成 aborted，而协程照旧跑完整个工作流——用户看到的就是「点了没反应」。
     * 现在先以 LAZY 登记、再点亮状态、最后才 start，取消一定生效。
     */
    @Test
    fun stopTheMomentRunBecomesVisible_preventsFirstModelCall() = runBlocking {
        val llm = SlowLlm()
        val runs = FakeRuns()
        val stopScope = CoroutineScope(Dispatchers.Unconfined)
        lateinit var workflowRunner: WorkflowRunner
        var registeredWhenLit: Boolean? = null
        val status = object : RunStatusSink {
            override fun syncWorkflow(
                runId: String,
                running: Boolean,
                taskName: String,
                nodeName: String,
                detail: String
            ) {
                if (!running || registeredWhenLit != null) return
                // 这一刻用户已经能看到并点击「停止」
                registeredWhenLit = workflowRunner.isRunning(runId)
                stopScope.launch { workflowRunner.cancelAll() }
            }

            override fun syncWorkflowStream(runId: String, reasoningLine: String, outputLine: String) = Unit
        }
        workflowRunner = runner(llm, runs, status)

        val runId = workflowRunner.start("wf")

        assertEquals(true, registeredWhenLit, "点亮运行状态时活动运行还没登记，那次停止会取消不到任何东西")
        assertEquals("aborted", runs.current?.status)
        assertFalse(workflowRunner.isRunning(runId))
        delay(500)
        assertEquals(0, llm.turns.get(), "取消之后工作流仍然开始执行，模型被叫醒了")
    }

    /** 完全不响应取消的端口桩：真实的阻塞 IO（OkHttp 的 execute）就是这个样子。 */
    private class BlockingLlm(private val blockMs: Long) : AgentLlm {
        val entered = AtomicBoolean(false)
        val turns = AtomicInteger()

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
            turns.incrementAndGet()
            entered.set(true)
            Thread.sleep(blockMs)
            return ChatResponse(choices = listOf(Choice(ChatMessage("assistant", "终于说完了"))))
        }

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse =
            error("unused")

        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    /**
     * 端口卡住时也不能把用户挂在「正在停止…」上：join 只等有限时间，随后直接落终态。
     * 旧实现无条件 `job.join()`，这一等就是端口阻塞的整段时间。
     */
    @Test
    fun cancelDoesNotWaitForever_whenPortIgnoresCancellation() = runBlocking {
        val llm = BlockingLlm(blockMs = 8_000L)
        val runs = FakeRuns()
        val runner = runner(llm, runs, silentStatus)
        val runId = runner.start("wf")
        withTimeout(3_000) { while (!llm.entered.get()) delay(20) }

        val waitMs = measureTimeMillis { runner.cancel(runId) }

        assertTrue(waitMs < 4_000, "cancel 等了 ${waitMs}ms，跟着阻塞的端口一起干等")
        assertEquals("aborted", runs.current?.status)
        assertFalse(runner.isRunning(runId))
    }

    /**
     * 回归第三层原因：**取消收尾与列表刷新的竞争窗口**。
     *
     * 执行页点「终止执行」后，ViewModel 紧接着刷新（`loadWorkflows` → [WorkflowRunner.recoverStaleRuns]）。
     * 旧实现先把运行从活动表里摘掉、再去写终态，中间那一瞬刷新看到的是一条
     * 「库里还在 running、进程里却没有登记」的记录——正是僵尸运行的判定特征，
     * 于是这次用户终止被扫成「⚠ 应用曾被系统终止」（真机 logcat 复现过），
     * 而 cancel 自己的兜底写又因登记已被自己清空而跳过，用户看到的就只剩「没反应/报错误导」。
     * 现在取消期间运行始终算「有人管」，僵尸扫描不得插手。
     */
    @Test
    fun stopInFlight_listRefreshDoesNotMarkItKilledBySystem() = runBlocking {
        val llm = BlockingLlm(blockMs = 6_000L)
        val runs = FakeRuns()
        val runner = runner(llm, runs, silentStatus)
        val runId = runner.start("wf")
        withTimeout(3_000) { while (!llm.entered.get()) delay(20) }

        // 在「取消正要写终态、库里仍是 running」的那一刻插一次页面刷新
        var swept = false
        runs.onBeforeFinish = { _, _ ->
            if (!swept) {
                swept = true
                runner.recoverStaleRuns()
            }
        }

        runner.cancel(runId)
        runs.onBeforeFinish = null

        assertEquals("aborted", runs.current?.status)
        val events = runs.messages(runId).map { it.content }
        assertTrue(events.any { it.contains("用户终止") }, "终止事件没落库：$events")
        assertFalse(
            events.any { it.contains("应用曾被系统终止") },
            "用户点了停止，却被页面刷新扫成「应用曾被系统终止」：$events"
        )
    }
}
