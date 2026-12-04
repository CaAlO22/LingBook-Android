package com.lingji.app.domain.workflow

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
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.lingji.agent.workflow.WorkflowRunner as SharedWorkflowRunner

/**
 * 中断后的消息必须是普通对话：不自动把运行置回 running，也不注入「继续节点」。
 * 恢复只能由模型显式调用 resume_workflow 触发。
 */
class WorkflowChatTest {

    private val workflow = Workflow("w1", "签到", "打开应用签到", 1L, 1L)
    private val nodes = listOf(
        WorkflowNode("n1", "w1", 0, "开始", "", 1L, 1L),
        WorkflowNode("n2", "w1", 1, "打开应用", "", 1L, 1L)
    )

    @Test
    fun chatAfterStopDoesNotResumeWorkflow() = runTest {
        val runs = FakeRuns(abortedRun())
        runs.insertMessage(systemMessage("■ 工作流「签到」已终止：用户终止执行"))
        val llm = FakeLlm(
            mutableListOf(
                ChatResponse(choices = listOf(Choice(ChatMessage("assistant", "工作流在第 2 步被终止了。"))))
            )
        )
        val runner = runner(llm, FakeStore(workflow, nodes), runs)

        assertTrue(runner.chat("r1", "刚才为什么停了？"))

        val logged = runs.messages.map { it.role to it.content }
        assertTrue(logged.contains("user" to "刚才为什么停了？"))
        assertTrue(logged.contains("agent" to "工作流在第 2 步被终止了。"))
        assertTrue(runs.progressStatuses.isEmpty())
        assertEquals("aborted", runs.run("r1")?.status)
        assertFalse(runner.isRunning("r1"))
    }

    @Test
    fun chatPromptCarriesInterruptedContextAndExplicitResumeTool() = runTest {
        val runs = FakeRuns(abortedRun())
        val llm = FakeLlm(
            mutableListOf(
                ChatResponse(choices = listOf(Choice(ChatMessage("assistant", "好的。"))))
            )
        )
        val runner = runner(llm, FakeStore(workflow, nodes), runs)

        assertTrue(runner.chat("r1", "现在到哪一步了？"))

        val system = (llm.captured.first().first().content as String)
        assertTrue(system.contains("工作流「签到」已在第 2 步「打开应用」被中断"))
        assertTrue(system.contains("不是继续操控设备的指令"))
        assertTrue(system.contains(SharedWorkflowRunner.RESUME_TOOL_NAME))
        val tools = llm.capturedTools.first().toString()
        assertTrue(tools.contains(SharedWorkflowRunner.RESUME_TOOL_NAME))
    }

    @Test
    fun explicitResumeToolStartsWorkflowAgain() = runTest {
        val runs = FakeRuns(abortedRun())
        val llm = FakeLlm(
            mutableListOf(
                ChatResponse(
                    choices = listOf(
                        Choice(
                            ChatMessage(
                                role = "assistant",
                                content = "好的，继续。",
                                tool_calls = listOf(
                                    ToolCall(
                                        id = "call1",
                                        function = ToolCallFunction(
                                            name = SharedWorkflowRunner.RESUME_TOOL_NAME,
                                            arguments = "{\"instruction\":\"从首页接着签到\"}"
                                        )
                                    )
                                )
                            )
                        )
                    )
                )
            )
        )
        // chat 首次取节点用于提示词；后台 executeRun 再取时返回空，快速结束、不打扰断言。
        val store = FakeStore(workflow, nodes, emptyAfterFirstNodesCall = true)
        val runner = runner(llm, store, runs)

        assertTrue(runner.chat("r1", "继续刚才的签到"))

        assertTrue(runs.progressStatuses.contains("running"))
        assertTrue(runs.messages.any { it.content.startsWith("▶ 用户与助手确认后恢复") })
        assertTrue(runs.messages.any { it.role == "agent" && it.content == "好的，继续。" })
    }

    @Test
    fun chatRejectsRunningOrPausedRun() = runTest {
        val runs = FakeRuns(abortedRun().copy(status = "paused"))
        val llm = FakeLlm(mutableListOf())
        val runner = runner(llm, FakeStore(workflow, nodes), runs)

        assertFalse(runner.chat("r1", "在吗"))
        assertTrue(runs.messages.isEmpty())
    }

    private fun abortedRun() = WorkflowRun(
        id = "r1",
        workflowId = "w1",
        currentNodeIndex = 1,
        currentNodeName = "打开应用",
        status = "aborted",
        handoff = "",
        pendingQuestion = null,
        pendingImage = null,
        input = "",
        inputImagesJson = "[]",
        visitCount = 2,
        createdAt = 1L,
        updatedAt = 2L
    )

    private fun systemMessage(content: String) = WorkflowRunMessage(
        id = "m-${System.nanoTime()}",
        runId = "r1",
        nodeIndex = 1,
        role = "system",
        content = content,
        imageUri = null,
        timestamp = 3L
    )

    private fun runner(llm: AgentLlm, store: WorkflowStore, runs: FakeRuns) = SharedWorkflowRunner(
        llm = llm,
        settings = object : SettingsSource {
            override suspend fun isConfigured() = true
        },
        tools = FakeTools,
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
        device = FakeDevice
    )

    private class FakeLlm(
        private val replies: MutableList<ChatResponse>
    ) : AgentLlm {
        val captured = mutableListOf<List<ChatMessage>>()
        val capturedTools = mutableListOf<JsonArray>()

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
            captured.add(messages.toList())
            capturedTools.add(tools)
            val reply = if (replies.isEmpty()) {
                ChatResponse(choices = listOf(Choice(ChatMessage("assistant", "好的。"))))
            } else {
                replies.removeAt(0)
            }
            (reply.choices?.firstOrNull()?.message?.content as? String)?.let(onToken)
            return reply
        }

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse =
            error("unused")

        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    private class FakeStore(
        private val workflow: Workflow,
        private val nodes: List<WorkflowNode>,
        private val emptyAfterFirstNodesCall: Boolean = false
    ) : WorkflowStore {
        private var nodesCalls = 0

        override suspend fun all() = listOf(workflow)
        override suspend fun byId(id: String) = if (id == workflow.id) workflow else null
        override suspend fun byName(name: String) = workflow.takeIf { it.name == name }
        override suspend fun nodes(workflowId: String): List<WorkflowNode> {
            nodesCalls++
            return if (emptyAfterFirstNodesCall && nodesCalls > 1) emptyList() else nodes
        }
        override suspend fun nodeById(nodeId: String) = nodes.firstOrNull { it.id == nodeId }
        override suspend fun insert(workflow: Workflow) = Unit
        override suspend fun update(id: String, name: String, description: String, updatedAt: Long) = Unit
        override suspend fun delete(id: String) = Unit
        override suspend fun insertNode(node: WorkflowNode) = Unit
        override suspend fun updateNode(node: WorkflowNode) = Unit
        override suspend fun deleteNodes(workflowId: String) = Unit
    }

    private class FakeRuns(run: WorkflowRun) : WorkflowRunStore {
        private var current = run
        val messages = mutableListOf<WorkflowRunMessage>()
        val progressStatuses = mutableListOf<String>()

        override suspend fun run(id: String) = current.takeIf { it.id == id }
        override suspend fun active() = listOf(current).filter { it.status == "running" }
        override suspend fun recent(limit: Int) = listOf(current)
        override suspend fun insert(run: WorkflowRun) { current = run }
        override suspend fun updateProgress(
            id: String, nodeIndex: Int, nodeName: String, handoff: String, status: String, at: Long
        ) {
            progressStatuses += status
            current = current.copy(
                currentNodeIndex = nodeIndex,
                currentNodeName = nodeName,
                handoff = handoff,
                status = status,
                updatedAt = at
            )
        }
        override suspend fun setPaused(id: String, question: String, image: String?, at: Long) {
            current = current.copy(status = "paused", pendingQuestion = question, pendingImage = image)
        }
        override suspend fun updateVisitCount(id: String, count: Int, at: Long) {
            current = current.copy(visitCount = count)
        }
        override suspend fun finish(id: String, status: String, at: Long) {
            current = current.copy(status = status, updatedAt = at)
        }
        override suspend fun insertMessage(message: WorkflowRunMessage) { messages += message }
        override suspend fun messages(runId: String) = messages.toList()
    }

    private object FakeTools : ToolProvider {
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
