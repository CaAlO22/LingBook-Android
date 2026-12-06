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
import com.lingji.agent.workflow.WorkflowExecutionLimits
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.agent.workflow.WorkflowReferences
import com.lingji.agent.workflow.WorkflowRunOrigin
import com.lingji.agent.workflow.WorkflowRunner
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * 子工作流（递归调用）的模型层与执行层测试：
 * 引用解析、环检测、深度限制、缺失目标、嵌套执行顺序、失败向上传播、暂停恢复、
 * 以及「只有顶层 agent 运行结束回传一次」。
 */
class WorkflowSubFlowTest {

    private val main = Workflow("a", "主流程", "", 1L, 1L)
    private val child = Workflow("b", "子流程", "", 1L, 1L)

    // ---------- 模型层 ----------

    @Test
    fun resolvesByIdThenBySnapshotNameAndReportsMissing() {
        val renamed = child.copy(name = "改名后的子流程")
        val byId = WorkflowMarkdown.SubWorkflowRef("b", "旧名称")
        val byName = WorkflowMarkdown.SubWorkflowRef("gone", "改名后的子流程")
        val missing = WorkflowMarkdown.SubWorkflowRef("gone", "不存在")

        assertEquals(renamed.id, WorkflowReferences.resolve(byId, listOf(main, renamed))?.id)
        assertEquals(renamed.id, WorkflowReferences.resolve(byName, listOf(main, renamed))?.id)
        assertNull(WorkflowReferences.resolve(missing, listOf(main, renamed)))
    }

    @Test
    fun detectsDirectIndirectAndSelfCycles() {
        val graph = mapOf(
            "a" to listOf(node("a", 0, "调B", subMd("b", "子流程"))),
            "b" to listOf(node("b", 0, "调C", subMd("c", "三级"))),
            "c" to listOf(node("c", 0, "调A", subMd("a", "主流程")))
        )
        assertTrue(WorkflowReferences.wouldCreateCycle("a", "a", graph))
        assertTrue(WorkflowReferences.wouldCreateCycle("c", "a", graph))
        assertTrue(WorkflowReferences.wouldCreateCycle("a", "c", graph))
        assertFalse(WorkflowReferences.wouldCreateCycle("a", "b", mapOf("b" to emptyList())))
    }

    @Test
    fun saveValidationRejectsCycleAndReportsMissingTarget() {
        val workflows = listOf(main, child)
        val nodes = mapOf<String, List<WorkflowNode>>(
            "b" to listOf(node("b", 0, "调A", subMd("a", "主流程")))
        )
        val cycle = WorkflowReferences.validateForSave(
            "a", listOf("调B" to subMd("b", "子流程")), nodes, workflows
        )
        assertTrue(cycle.any { it.contains("循环引用") }, "成环必须阻止保存：$cycle")

        val missing = WorkflowReferences.validateForSave(
            "a", listOf("调幽灵" to subMd("ghost", "幽灵")), nodes, workflows
        )
        assertTrue(missing.isEmpty(), "缺失目标允许保存，运行时会给出失败原因：$missing")

        val ok = WorkflowReferences.validateForSave(
            "a", listOf("调B" to subMd("b", "子流程")), emptyMap(), workflows
        )
        assertTrue(ok.isEmpty(), "无环引用应通过：$ok")
    }

    @Test
    fun referenceHelpersRewriteIdsAndPaths() {
        val markdown = subMd("old-id", "子流程")
        val rewritten = WorkflowReferences.rewriteRefIds(markdown, mapOf("old-id" to "new-id"))
        assertEquals("new-id|子流程", WorkflowMarkdown.parse(rewritten).subWorkflow?.encode(), rewritten)

        val path = WorkflowReferences.buildNodePath(listOf("调用子流程", "b", "填表单"))
        assertEquals(listOf("调用子流程", "b", "填表单"), WorkflowReferences.parseNodePath(path))
        assertEquals("调用子流程 › 填表单", WorkflowReferences.displayNodeName(path))
        assertEquals("调用子流程", WorkflowReferences.displayNodeName("调用子流程"))

        assertEquals("签到", WorkflowReferences.uniqueNodeName("签到", emptyList()))
        assertEquals("签到 (2)", WorkflowReferences.uniqueNodeName("签到", listOf("签到")))
        assertEquals("签到 (3)", WorkflowReferences.uniqueNodeName("签到", listOf("签到", "签到 (2)")))
    }

    @Test
    fun subWorkflowMarkdownRoundTripsAndValidatesReference() {
        val md = WorkflowMarkdown.subWorkflowMarkdown(WorkflowMarkdown.SubWorkflowRef("b", "子流程"))
        val parsed = WorkflowMarkdown.parse(md)
        assertTrue(parsed.isSubWorkflow)
        assertEquals("b", parsed.subWorkflow?.workflowId)
        assertEquals("子流程", parsed.subWorkflow?.name)
        assertTrue(WorkflowMarkdown.validate(listOf("调用子流程" to md)).isEmpty())

        val broken = md.replace("#子工作流\nb|子流程", "#子工作流\n")
        assertTrue(
            WorkflowMarkdown.validate(listOf("调用子流程" to broken))
                .any { it.contains("缺少 #子工作流") }
        )
    }

    // ---------- 执行层 ----------

    @Test
    fun executesNestedNodesInOrderThenReturnsToParent() = runBlocking {
        val store = FakeStore(
            listOf(main, child),
            mapOf(
                "a" to listOf(
                    node("a", 0, "准备", normalMd("调用子流程")),
                    node("a", 1, "调用子流程", subMd("b", "子流程"))
                ),
                "b" to listOf(
                    node("b", 0, "填表单", normalMd("提交")),
                    node("b", 1, "提交", normalMd("结束"))
                )
            )
        )
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val llm = QueueLlm(
            listOf(
                goNextReply("调用子流程", "已打开首页"),
                goNextReply("提交", "表单已填好"),
                goNextReply("结束", "已提交")
            )
        )
        val runner = runner(store, runs, reports, llm)

        val runId = runner.start("a", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")

        await { runs.run(runId)?.status == "done" }
        Thread.sleep(80)
        assertEquals(1, reports.size)
        val report = reports.single()
        assertEquals("done", report.status)
        assertTrue(report.summary.contains("子流程"), "顶层回执应含子流程结果：${report.summary}")
        assertTrue(report.steps.any { it.content.contains("已提交") }, "步骤摘要应保留子流程交接：${report.steps}")

        val logs = runs.messages.map { it.content }
        val order = listOf(
            "▶ 节点「准备」",
            "▶ 子工作流「子流程」开始",
            "▶ 节点「填表单」",
            "▶ 节点「提交」",
            "■ 子工作流「子流程」完成"
        ).map { marker -> logs.indexOfFirst { it.contains(marker) } }
        assertTrue(order.all { it >= 0 }, "缺少期望日志：$logs")
        assertEquals(order.sorted(), order, "父子节点日志顺序错误：$logs")
        assertTrue(
            logs.first { it.contains("▶ 节点「填表单」") }.startsWith("↳"),
            "子流程日志应有缩进层级"
        )
    }

    /** 编辑器生成的子流程节点默认写「结束」，父流程后面仍有节点时必须续跑而不是收尾。 */
    @Test
    fun endTargetAfterSubWorkflowContinuesToFollowingParentNode() = runBlocking {
        val store = FakeStore(
            listOf(main, child),
            mapOf(
                "a" to listOf(
                    node("a", 0, "调用子流程", subMd("b", "子流程")),
                    node("a", 1, "收尾", normalMd("结束"))
                ),
                "b" to listOf(node("b", 0, "填表单", normalMd("结束")))
            )
        )
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(
            store, runs, reports,
            QueueLlm(listOf(goNextReply("结束", "已提交"), goNextReply("结束", "收尾完成")))
        )

        val runId = runner.start("a", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")

        await { runs.run(runId)?.status == "done" }
        Thread.sleep(80)
        assertEquals(1, reports.size)
        val logs = runs.messages.map { it.content }
        assertTrue(logs.any { it.contains("按顺序进入「收尾」") }, "应记录「结束」按顺序续跑：$logs")
        assertTrue(logs.any { it.contains("▶ 节点「收尾」") }, "子流程之后的节点应继续执行：$logs")
        assertTrue(logs.none { it.contains("工作流在节点「调用子流程」后正常结束") }, "不应提前收尾：$logs")
        assertTrue(reports.single().summary.contains("工作流在节点「收尾」后正常结束"), reports.single().summary)
        assertTrue(reports.single().summary.contains("子流程"), "回执仍应保留子流程结果：${reports.single().summary}")
    }

    /**
     * 顶层节点自己写「结束」= 整个运行结束，即使后面还有节点；
     * 只有「子工作流跑完返回」才按父节点的下个节点名称顺位继续（见上一条测试）。
     */
    @Test
    fun endTargetOnTopLevelNodeEndsWholeRun() = runBlocking {
        val store = FakeStore(
            listOf(main),
            mapOf(
                "a" to listOf(
                    node("a", 0, "第一段", normalMd("结束")),
                    node("a", 1, "第二段", normalMd("结束"))
                )
            )
        )
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(
            store, runs, reports,
            QueueLlm(listOf(goNextReply("结束", "第一段完成")))
        )

        val runId = runner.start("a", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")

        await { runs.run(runId)?.status == "done" }
        Thread.sleep(80)
        val logs = runs.messages.map { it.content }
        assertTrue(logs.none { it.contains("▶ 节点「第二段」") }, "顶层「结束」不应续跑后续节点：$logs")
        assertEquals(1, reports.size)
        assertTrue(
            reports.single().summary.contains("工作流在节点「第一段」后正常结束"),
            reports.single().summary
        )
    }

    /** 显式命名的跳转目标优先于顺序，续跑逻辑不得把它改成相邻节点。 */
    @Test
    fun explicitTargetAfterSubWorkflowStillJump() = runBlocking {
        val store = FakeStore(
            listOf(main, child),
            mapOf(
                "a" to listOf(
                    node("a", 0, "调用子流程", subMd("b", "子流程", next = "收尾")),
                    node("a", 1, "中间", normalMd("收尾")),
                    node("a", 2, "收尾", normalMd("结束"))
                ),
                "b" to listOf(node("b", 0, "填表单", normalMd("结束")))
            )
        )
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(
            store, runs, reports,
            QueueLlm(listOf(goNextReply("结束", "已提交"), goNextReply("结束", "收尾完成")))
        )

        val runId = runner.start("a", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")

        await { runs.run(runId)?.status == "done" }
        Thread.sleep(80)
        val logs = runs.messages.map { it.content }
        assertTrue(logs.any { it.contains("▶ 节点「收尾」") }, "应跳到显式目标：$logs")
        assertTrue(logs.none { it.contains("▶ 节点「中间」") }, "显式目标不应按顺序执行相邻节点：$logs")
    }

    @Test
    fun childFailurePropagatesAsTopLevelFailure() = runBlocking {        val store = FakeStore(
            listOf(main, child),
            mapOf(
                "a" to listOf(node("a", 0, "调用子流程", subMd("b", "子流程"))),
                "b" to listOf(node("b", 0, "填表单", normalMd("提交")))
            )
        )
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(store, runs, reports, QueueLlm(listOf(abortReply("登录被拦，无法继续"))))

        val runId = runner.start("a", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")

        await { reports.isNotEmpty() }
        assertEquals("aborted", runs.run(runId)?.status)
        assertEquals(1, reports.size, "子流程终止不应单独回执")
        assertTrue(reports.single().summary.contains("子工作流「子流程」在节点「填表单」终止"))

        val commit = reports.single().toAgentMessage()
        assertTrue(commit.contains("子工作流"), "回执步骤应包含子流程层级信息")
    }

    @Test
    fun missingReferencedWorkflowFailsWithReadableReason() = runBlocking {
        val store = FakeStore(
            listOf(main),
            mapOf("a" to listOf(node("a", 0, "调用幽灵", subMd("ghost", "幽灵流程"))))
        )
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(store, runs, reports, QueueLlm())

        runner.start("a", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")

        await { reports.isNotEmpty() }
        val report = reports.single()
        assertEquals("failed", report.status)
        assertTrue(report.summary.contains("幽灵流程") && report.summary.contains("不存在"))
        assertTrue(report.summary.contains("ghost"))
    }

    @Test
    fun runtimeCycleIsBlockedBeforeExecutingRepeatedWorkflow() = runBlocking {
        val store = FakeStore(
            listOf(main, child),
            mapOf(
                "a" to listOf(node("a", 0, "调用子流程", subMd("b", "子流程"))),
                "b" to listOf(node("b", 0, "调回主流程", subMd("a", "主流程")))
            )
        )
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(store, runs, reports, QueueLlm())

        runner.start("a", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")

        await { reports.isNotEmpty() }
        assertEquals("failed", reports.single().status)
        assertTrue(reports.single().summary.contains("循环引用"))
        assertTrue(reports.single().summary.contains("主流程") && reports.single().summary.contains("子流程"))
    }

    @Test
    fun exceedsConfigurableNestingDepth() = runBlocking {
        val w1 = Workflow("w1", "一层", "", 1L, 1L)
        val w2 = Workflow("w2", "二层", "", 1L, 1L)
        val w3 = Workflow("w3", "三层", "", 1L, 1L)
        val w4 = Workflow("w4", "四层", "", 1L, 1L)
        val store = FakeStore(
            listOf(w1, w2, w3, w4),
            mapOf(
                "w1" to listOf(node("w1", 0, "调二层", subMd("w2", "二层"))),
                "w2" to listOf(node("w2", 0, "调三层", subMd("w3", "三层"))),
                "w3" to listOf(node("w3", 0, "调四层", subMd("w4", "四层"))),
                "w4" to listOf(node("w4", 0, "结束", normalMd("结束")))
            )
        )
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(
            store, runs, reports, QueueLlm(),
            limits = WorkflowExecutionLimits(maxSubWorkflowDepth = 2)
        )

        runner.start("w1", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")

        await { reports.isNotEmpty() }
        val summary = reports.single().summary
        assertTrue(summary.contains("嵌套超过 2 层"), summary)
        assertTrue(summary.contains("四层"))
    }

    @Test
    fun pauseInsideChildResumesAtSameChildNodeAndReportsOnce() = runBlocking {
        val store = FakeStore(
            listOf(main, child),
            mapOf(
                "a" to listOf(node("a", 0, "调用子流程", subMd("b", "子流程"))),
                "b" to listOf(
                    node("b", 0, "填表单", normalMd("提交")),
                    node("b", 1, "提交", normalMd("结束"))
                )
            )
        )
        val runs = FakeRuns()
        val reports = CopyOnWriteArrayList<WorkflowCompletionReport>()
        val runner = runner(
            store, runs, reports,
            QueueLlm(
                listOf(
                    askReply("请输入验证码"),
                    goNextReply("提交", "验证码已填"),
                    goNextReply("结束", "已提交")
                )
            )
        )

        val runId = runner.start("a", origin = WorkflowRunOrigin.AGENT, originRef = "conv-1")
        await { runs.run(runId)?.status == "paused" }
        assertEquals(
            WorkflowReferences.buildNodePath(listOf("调用子流程", "b", "填表单")),
            runs.run(runId)?.currentNodeName
        )
        assertTrue(reports.isEmpty(), "暂停不是终态，不应提前回执")

        runner.resume(runId, "123456")

        await { runs.run(runId)?.status == "done" }
        Thread.sleep(80)
        assertEquals(1, reports.size)
        assertEquals(1, runs.messages.count { it.role == "agent" && it.content.contains("请输入验证码") },
            "恢复后不应重新执行已完成的提问")
        assertTrue(
            runs.messages.any { it.content.contains("✓ 节点完成 → 提交，交接：验证码已填") },
            "恢复应从暂停的子节点带着用户回答继续：${runs.messages.map { it.content }}"
        )
        assertTrue(reports.single().summary.contains("子流程"))
    }

    // ---------- fakes ----------

    private fun runner(
        store: FakeStore,
        runs: FakeRuns,
        reports: MutableList<WorkflowCompletionReport>,
        llm: AgentLlm = QueueLlm(),
        limits: WorkflowExecutionLimits = WorkflowExecutionLimits()
    ) = WorkflowRunner(
        llm = llm,
        settings = object : SettingsSource {
            override suspend fun isConfigured() = true
        },
        tools = EmptyTools,
        store = store,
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
        completions = WorkflowCompletionSink { reports += it },
        limits = limits
    )

    private suspend fun await(timeoutMs: Long = 5_000, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) delay(10)
        assertTrue(condition(), "等待超时（${timeoutMs}ms）")
    }

    private fun normalMd(next: String, description: String = "执行当前步骤") =
        """
        #描述
        $description
        #代理者
        手机操作
        #操作与结束条件
        完成后进入下一个节点
        #下个节点名称
        $next
        """.trimIndent()

    private fun subMd(childId: String, childName: String, next: String = WorkflowMarkdown.END) =
        WorkflowMarkdown.subWorkflowMarkdown(WorkflowMarkdown.SubWorkflowRef(childId, childName), next)

    private fun node(workflowId: String, index: Int, name: String, markdown: String) = WorkflowNode(
        id = "$workflowId-n$index",
        workflowId = workflowId,
        orderIndex = index,
        name = name,
        markdown = markdown,
        createdAt = 1L,
        updatedAt = 1L
    )

    private fun goNextReply(target: String, handoff: String) =
        toolReply("go_next", """{"node":"$target","handoff":"$handoff"}""")

    private fun abortReply(reason: String) = toolReply("abort", """{"reason":"$reason"}""")

    private fun askReply(question: String) = toolReply("ask_user", """{"question":"$question"}""")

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
        ): ChatResponse = replies.poll() ?: error("测试脚本没有更多模型回复")

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse = error("unused")
        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    private class FakeStore(
        private val workflows: List<Workflow>,
        private val nodesByWorkflow: Map<String, List<WorkflowNode>>
    ) : WorkflowStore {
        override suspend fun all() = workflows
        override suspend fun byId(id: String) = workflows.firstOrNull { it.id == id }
        override suspend fun byName(name: String) = workflows.firstOrNull { it.name == name }
        override suspend fun nodes(workflowId: String) = nodesByWorkflow[workflowId].orEmpty()
        override suspend fun nodeById(nodeId: String) = nodesByWorkflow.values.flatten().firstOrNull { it.id == nodeId }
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
