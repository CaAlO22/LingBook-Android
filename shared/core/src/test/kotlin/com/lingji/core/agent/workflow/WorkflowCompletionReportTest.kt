package com.lingji.core.agent.workflow

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ChatResponse
import com.lingji.agent.llm.Choice
import com.lingji.agent.llm.ToolCall
import com.lingji.agent.llm.ToolCallFunction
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
import com.lingji.agent.workflow.WorkflowCompletionReport
import com.lingji.agent.workflow.WorkflowCompletionSink
import com.lingji.agent.workflow.WorkflowCompletionTracker
import com.lingji.agent.workflow.WorkflowRunOrigin
import com.lingji.agent.workflow.WorkflowRunner
import com.lingji.agent.workflow.WorkflowStepEvent
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * 工作流结束回执：来源判定（UI 不回传 / agent 回传一次）、各终止路径的内容、
 * 以及「停止回调与完成回调叠加」时的去重。
 *
 * 运行器内部使用自己的 IO scope，测试按条件轮询等待终态，不依赖真机。
 */
class WorkflowCompletionReportTest {

    private val workflow = Workflow("w1", "签到", "打开应用签到", 1L, 1L)
    private val nodes = listOf(
        WorkflowNode(
            id = "n1",
            workflowId = "w1",
            orderIndex = 0,
            name = "开始",
            markdown = """
                #描述
                打开应用
                #代理者
                手机操作
                #操作与结束条件
                完成后离开
                #下个节点名称
                结束
            """.trimIndent(),
            createdAt = 1L,
            updatedAt = 1L
        )
    )

    @Test
    fun uiOriginRunDoesNotReport() = runBlocking {
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(QueueLlm(goNextReplies("结束", "完成")), runs, reports)

        val runId = runner.start("w1", origin = WorkflowRunOrigin.UI)

        await { runs.run(runId)?.status == "done" }
        Thread.sleep(80)
        assertEquals(0, reports.size)
    }

    @Test
    fun agentRunReportsOnceOnSuccessWithStepsAndOriginRef() = runBlocking {
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(QueueLlm(goNextReplies("结束", "已打开签到页")), runs, reports)

        val runId = runner.start("w1", origin = WorkflowRunOrigin.AGENT, originRef = "conv-42")

        await { reports.isNotEmpty() }
        val report = reports.single()
        assertEquals(runId, report.runId)
        assertEquals("w1", report.workflowId)
        assertEquals("签到", report.workflowName)
        assertEquals(WorkflowRunOrigin.AGENT, report.origin)
        assertEquals("conv-42", report.originRef)
        assertEquals("done", report.status)
        assertEquals("开始", report.currentNodeName)
        assertTrue(report.steps.any { it.content.contains("节点完成") }, "步骤摘要应包含节点交接记录")
        val message = report.toAgentMessage()
        assertTrue(message.contains(WorkflowCompletionReport.HEADER))
        assertTrue(message.contains("已完成"))
        assertTrue(message.contains("最近步骤"))
    }

    @Test
    fun agentRunReportsFailureReason() = runBlocking {
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(QueueLlm(), runs, reports, configured = false)

        runner.start("w1", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")

        await { reports.isNotEmpty() }
        val report = reports.single()
        assertEquals("failed", report.status)
        assertTrue(report.summary.contains("AI 未配置"), "失败回执必须包含具体原因")
        val message = report.toAgentMessage()
        assertTrue(message.contains("执行失败"))
        assertTrue(message.contains("失败原因"))
    }

    @Test
    fun agentRunReportsAbortToolReason() = runBlocking {
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(QueueLlm(listOf(abortReply("登录被拦，无法推进"))), runs, reports)

        runner.start("w1", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")

        await { reports.isNotEmpty() }
        val report = reports.single()
        assertEquals("aborted", report.status)
        assertTrue(report.summary.contains("登录被拦"))
        assertTrue(report.toAgentMessage().contains("终止原因"))
    }

    @Test
    fun userStopWhileRunningReportsAbortedExactlyOnce() = runBlocking {
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(BlockingLlm(), runs, reports)

        val runId = runner.start("w1", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")
        await { runner.isRunning(runId) && runs.messages.any { it.content.contains("节点「开始」") } }

        runner.cancel(runId)

        assertEquals("aborted", runs.run(runId)?.status)
        assertEquals(1, reports.size, "停止回调与完成回调叠加时只能回传一次")
        assertEquals("aborted", reports.single().status)
        assertTrue(reports.single().summary.isNotBlank())
    }

    @Test
    fun userStopWhenPausedReportsAborted() = runBlocking {
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(QueueLlm(listOf(askUserReply("请输入验证码"))), runs, reports)

        val runId = runner.start("w1", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")
        await { runs.run(runId)?.status == "paused" && !runner.isRunning(runId) }
        assertTrue(reports.isEmpty(), "暂停不是终态，不应提前回传")

        runner.cancel(runId)

        assertEquals("aborted", runs.run(runId)?.status)
        assertEquals(1, reports.size)
        assertEquals("aborted", reports.single().status)
    }

    @Test
    fun cancelAfterDoneDoesNotReportAgain() = runBlocking {
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(QueueLlm(goNextReplies("结束", "完成")), runs, reports)

        val runId = runner.start("w1", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")
        await { reports.isNotEmpty() }

        runner.cancel(runId)
        Thread.sleep(80)
        assertEquals(1, reports.size)
        assertEquals("done", runs.run(runId)?.status)
    }

    @Test
    fun trackerFiltersUiOriginAndDeduplicatesWithinAttempt() {
        val tracker = WorkflowCompletionTracker()
        tracker.remember("agent", WorkflowRunOrigin.AGENT, "conv-1")
        tracker.remember("ui", WorkflowRunOrigin.UI)

        assertNull(tracker.claim("ui"), "UI 发起的运行永远不领取回执")
        assertEquals("conv-1", tracker.claim("agent")?.originRef)
        assertNull(tracker.claim("agent"), "同一回合只能领取一次")
        assertNull(tracker.claim("missing"))

        tracker.beginAttempt("agent")
        assertNotNull(tracker.claim("agent"), "恢复执行属于新一回合，允许再回传一次")
        tracker.forget("agent")
        assertNull(tracker.claim("agent"))
    }

    @Test
    fun reportMessageCarriesStatusPositionAndRoleLabels() {
        val report = WorkflowCompletionReport(
            runId = "r1",
            workflowId = "w1",
            workflowName = "签到",
            origin = WorkflowRunOrigin.AGENT,
            originRef = "conv-1",
            status = "failed",
            summary = "节点「打开应用」超过 30 步仍未跳转",
            currentNodeIndex = 2,
            currentNodeName = "打开应用",
            steps = listOf(
                WorkflowStepEvent("system", 0, "▶ 开始工作流"),
                WorkflowStepEvent("agent", 2, "屏幕截图 #3"),
                WorkflowStepEvent("user", 2, "请输入验证码")
            ),
            finishedAt = 1L
        )
        val message = report.toAgentMessage()
        assertTrue(message.contains(WorkflowCompletionReport.HEADER))
        assertTrue(message.contains("签到"))
        assertTrue(message.contains("执行失败"))
        assertTrue(message.contains("失败原因：节点「打开应用」超过 30 步仍未跳转"))
        assertTrue(message.contains("第 3 步「打开应用」"))
        assertTrue(message.contains("助手") && message.contains("用户") && message.contains("系统"))
    }

    @Test
    fun workflowReceiptIsContextOnlyButStillInjectedAsUserInput() {
        val receipt = WorkflowCompletionReport(
            runId = "r1",
            workflowId = "w1",
            workflowName = "签到",
            origin = WorkflowRunOrigin.AGENT,
            originRef = "conv-1",
            status = "done",
            summary = "正常结束",
            currentNodeIndex = 1,
            currentNodeName = "结束",
            steps = emptyList(),
            finishedAt = 1L
        ).toAgentMessage()

        assertTrue(WorkflowCompletionReport.isContextMessage(WorkflowCompletionReport.CONTEXT_ONLY_ROLE, receipt))
        assertEquals("user", WorkflowCompletionReport.contextRole(WorkflowCompletionReport.CONTEXT_ONLY_ROLE, receipt))
        // 旧版本以 system + HEADER 落库的历史回执同样隐藏，并继续进入上下文。
        assertTrue(WorkflowCompletionReport.isContextMessage("system", receipt))
        assertEquals("user", WorkflowCompletionReport.contextRole("system", receipt))
    }

    @Test
    fun receiptStaysInContextButIsFilteredFromVisibleTimeline() {
        val receipt = WorkflowCompletionReport(
            runId = "r1",
            workflowId = "w1",
            workflowName = "签到",
            origin = WorkflowRunOrigin.AGENT,
            originRef = "conv-1",
            status = "done",
            summary = "正常结束",
            currentNodeIndex = 1,
            currentNodeName = "结束",
            steps = emptyList(),
            finishedAt = 1L
        ).toAgentMessage()
        val timeline = listOf(
            Triple("user", "帮我签到", "u1"),
            Triple(WorkflowCompletionReport.CONTEXT_ONLY_ROLE, receipt, "r1"),
            Triple("assistant", "签到完成", "a1")
        )

        val visible = timeline.filter { WorkflowCompletionReport.isVisibleMessage(it.first, it.second) }
        assertEquals(listOf("u1", "a1"), visible.map { it.third })

        val context = timeline.map { (role, content, id) ->
            id to (WorkflowCompletionReport.contextRole(role, content) ?: role)
        }
        assertEquals(listOf("u1" to "user", "r1" to "user", "a1" to "assistant"), context)
    }

    @Test
    fun ordinaryMessagesAreNotTreatedAsContextOnly() {
        assertTrue(!WorkflowCompletionReport.isContextMessage("user", "今天做了什么"))
        assertTrue(!WorkflowCompletionReport.isContextMessage("assistant", "整理好了"))
        assertTrue(!WorkflowCompletionReport.isContextMessage("system", "设置已更新"))
        assertNull(WorkflowCompletionReport.contextRole("assistant", "整理好了"))
    }

    // ---------- fakes ----------

    private fun runner(
        llm: AgentLlm,
        runs: FakeRuns,
        reports: MutableList<WorkflowCompletionReport>,
        configured: Boolean = true
    ) = WorkflowRunner(
        llm = llm,
        settings = object : SettingsSource {
            override suspend fun isConfigured() = configured
        },
        tools = EmptyTools,
        store = FakeStore(workflow, nodes),
        runs = runs,
        logs = object : RunLogSink {
            override suspend fun log(message: WorkflowRunMessage) = runs.insertMessage(message)
        },
        notices = object : NoticeSink {
            override suspend fun notifyResult(title: String, text: String) = Unit
        },
        status = object : RunStatusSink {
            override fun syncWorkflow(runId: String, running: Boolean, taskName: String, nodeName: String, detail: String) = Unit
            override fun syncWorkflowStream(runId: String, reasoningLine: String, outputLine: String) = Unit
        },
        images = InMemoryImageStore(),
        device = FakeDevice,
        completions = WorkflowCompletionSink { reports += it }
    )

    private suspend fun await(timeoutMs: Long = 5_000, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) delay(10)
        assertTrue(condition(), "等待超时（${timeoutMs}ms）")
    }

    private fun goNextReplies(target: String, handoff: String) = listOf(toolReply("go_next", """{"node":"$target","handoff":"$handoff"}"""))
    private fun abortReply(reason: String) = toolReply("abort", """{"reason":"$reason"}""")
    private fun askUserReply(question: String) = toolReply("ask_user", """{"question":"$question"}""")

    private fun toolReply(name: String, arguments: String) = ChatResponse(
        choices = listOf(
            Choice(
                ChatMessage(
                    role = "assistant",
                    content = null,
                    tool_calls = listOf(ToolCall("call-1", function = ToolCallFunction(name, arguments)))
                )
            )
        )
    )

    private class QueueLlm(initial: List<ChatResponse> = emptyList()) : AgentLlm {
        private val replies = ConcurrentLinkedQueue(initial)

        override suspend fun hasAssistant() = false
        override suspend fun keepReasoning() = false
        override suspend fun keepAssistantReasoning() = false
        override suspend fun supportsVision() = false

        override suspend fun streamChat(
            messages: List<ChatMessage>,
            tools: JsonArray,
            onToken: (String) -> Unit,
            onReasoning: (String) -> Unit
        ): ChatResponse = replies.poll()
            ?: error("测试脚本没有更多模型回复")

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse = error("unused")
        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    /** 模拟模型长时间工作，让测试在运行中点击停止。 */
    private class BlockingLlm : AgentLlm {
        override suspend fun hasAssistant() = false
        override suspend fun keepReasoning() = false
        override suspend fun keepAssistantReasoning() = false
        override suspend fun supportsVision() = false
        override suspend fun streamChat(
            messages: List<ChatMessage>,
            tools: JsonArray,
            onToken: (String) -> Unit,
            onReasoning: (String) -> Unit
        ): ChatResponse = awaitCancellation()
        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse = error("unused")
        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    private class FakeStore(private val workflow: Workflow, private val nodes: List<WorkflowNode>) : WorkflowStore {
        override suspend fun all() = listOf(workflow)
        override suspend fun byId(id: String) = workflow.takeIf { it.id == id }
        override suspend fun byName(name: String) = workflow.takeIf { it.name == name }
        override suspend fun nodes(workflowId: String) = nodes
        override suspend fun nodeById(nodeId: String) = nodes.firstOrNull { it.id == nodeId }
        override suspend fun insert(workflow: Workflow) = Unit
        override suspend fun update(id: String, name: String, description: String, updatedAt: Long) = Unit
        override suspend fun delete(id: String) = Unit
        override suspend fun insertNode(node: WorkflowNode) = Unit
        override suspend fun updateNode(node: WorkflowNode) = Unit
        override suspend fun deleteNodes(workflowId: String) = Unit
    }

    private class FakeRuns : WorkflowRunStore {
        @Volatile private var current: WorkflowRun? = null
        private val messageList = CopyOnWriteArrayList<WorkflowRunMessage>()
        val messages: List<WorkflowRunMessage> get() = messageList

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
            current = current?.copy(status = status, updatedAt = at)
        }
        override suspend fun insertMessage(message: WorkflowRunMessage) { messageList += message }
        override suspend fun messages(runId: String) = messageList.toList()
    }

    private object EmptyTools : ToolProvider {
        override fun getTool(name: String): Tool? = null
        override fun schemas() = JsonArray()
        override suspend fun executeTool(name: String, params: JsonObject) = "{}"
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
}
