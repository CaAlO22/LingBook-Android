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
import com.lingji.agent.model.WorkflowNotebookEntry
import com.lingji.agent.model.WorkflowRun
import com.lingji.agent.model.WorkflowRunMessage
import com.lingji.agent.port.AgentLlm
import com.lingji.agent.port.DeviceProfile
import com.lingji.agent.port.NoticeSink
import com.lingji.agent.port.RunLogSink
import com.lingji.agent.port.RunStatusSink
import com.lingji.agent.port.SettingsSource
import com.lingji.agent.port.ToolProvider
import com.lingji.agent.port.WorkflowNotebookStore
import com.lingji.agent.port.WorkflowRunStore
import com.lingji.agent.port.WorkflowStore
import com.lingji.agent.tool.Tool
import com.lingji.agent.workflow.WorkflowCompletionSink
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.agent.workflow.WorkflowNotebookPolicy
import com.lingji.agent.workflow.WorkflowNotebookTools
import com.lingji.agent.workflow.WorkflowRunner
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * 运行记事本（Notebook）测试：工具读写、跨节点与子流程可见、暂停恢复后仍在、
 * 容量与保留策略、以及「没有装配记事本时工具不出现」。
 *
 * 记事本的持久化本身由各平台实现（安卓 Room / 桌面 SQLite），这里测的是共享层契约：
 * 编排器按 runId 注入工具、把已有条目放进提示词、并按保留策略触发清理。
 */
class WorkflowNotebookTest {

    private val main = Workflow("a", "主流程", "", 1L, 1L)
    private val child = Workflow("b", "子流程", "", 1L, 1L)

    // ---------- 跨节点可见 ----------

    @Test
    fun firstNodeSeesEmptyNotebookAndNextNodeSeesWhatWasWritten() = runBlocking {
        val notebooks = FakeNotebooks()
        val llm = ScriptLlm(
            listOf(
                toolReply("notebook_write", """{"key":"order.tracking","value":"SF123456，次日达"}"""),
                goNextReply("使用", "已记录快递单号"),
                goNextReply("结束", "已按单号查询完成")
            )
        )
        val harness = Harness(llm = llm, notebooks = notebooks)

        val runId = harness.runner.start("a")
        harness.awaitDone(runId)

        val systemPrompts = llm.turns.map { it.messages.systemPrompt() }
        assertFalse(
            systemPrompts.first().contains("【运行记事本】"),
            "记事本为空时不该出现该段落：${systemPrompts.first()}"
        )
        val lastNodePrompt = systemPrompts.last()
        assertTrue(
            lastNodePrompt.contains("【运行记事本】") && lastNodePrompt.contains("order.tracking") &&
                lastNodePrompt.contains("SF123456"),
            "后一个节点的提示词要带上前面写的条目：$lastNodePrompt"
        )
        assertTrue(
            lastNodePrompt.contains("记录）：") || lastNodePrompt.contains("记录写入）"),
            "提示词要标出写入节点便于溯源：$lastNodePrompt"
        )

        val entries = notebooks.snapshot(runId)
        assertEquals(1, entries.size, "一次运行同一 key 只应有一条：$entries")
        assertEquals("order.tracking", entries.single().key)
        assertEquals("记录", entries.single().nodeName, "条目要记住是哪个节点写的")
        assertEquals("a", entries.single().workflowId)
        assertTrue(
            harness.runs.messages.any { it.content.contains("记事本「order.tracking」已记录") },
            "写记事本要在运行日志留痕：${harness.runs.messages.map { it.content }}"
        )
    }

    @Test
    fun appendMergesLinesAndReadReturnsFullText() = runBlocking {
        val notebooks = FakeNotebooks()
        val llm = ScriptLlm(
            listOf(
                toolReply("notebook_write", """{"key":"list.items","value":"苹果"}"""),
                toolReply("notebook_append", """{"key":"list.items","value":"香蕉"}"""),
                toolReply("notebook_read", """{"key":"list.items"}"""),
                goNextReply("使用", "清单已齐"),
                goNextReply("结束", "已按清单核对")
            )
        )
        val harness = Harness(llm = llm, notebooks = notebooks)
        val runId = harness.runner.start("a")
        harness.awaitDone(runId)

        assertEquals("苹果\n香蕉", notebooks.snapshot(runId).single().value, "追加应按行累加")
        val toolResults = toolResults(llm)
        assertTrue(
            toolResults.any { it.contains("苹果") && it.contains("香蕉") },
            "notebook_read 要返回全文：$toolResults"
        )
    }

    @Test
    fun missingKeyAndOversizedValueReturnActionableErrors() = runBlocking {
        val notebooks = FakeNotebooks()
        val llm = ScriptLlm(
            listOf(
                toolReply("notebook_read", """{"key":"not.there"}"""),
                toolReply("notebook_write", """{"key":"big","value":"${"字".repeat(WorkflowNotebookPolicy.MAX_VALUE_CHARS + 1)}"}"""),
                toolReply("notebook_write", """{"key":"big","value":"${"字".repeat(WorkflowNotebookPolicy.MAX_VALUE_CHARS)}"}"""),
                goNextReply("使用", "已整理"),
                goNextReply("结束", "完成")
            )
        )
        val harness = Harness(llm = llm, notebooks = notebooks)
        val runId = harness.runner.start("a")
        harness.awaitDone(runId)

        val toolResults = toolResults(llm)
        assertTrue(toolResults.any { it.contains("记事本里没有「not.there」") }, "缺条目要给出键名线索：$toolResults")
        assertTrue(toolResults.any { it.contains("单条记事本最多") }, "超限要明确上限：$toolResults")
        assertEquals(1, notebooks.snapshot(runId).size, "超限的那次写入不应落库")
        assertEquals(WorkflowNotebookPolicy.MAX_VALUE_CHARS, notebooks.snapshot(runId).single().value.length)
    }

    @Test
    fun keyIsNormalizedAndEntryCountIsCapped() = runBlocking {
        val notebooks = FakeNotebooks()
        val tools = WorkflowNotebookTools(
            runId = "run-1", workflowId = "a", nodeName = "记录", nodeIndex = 0,
            store = notebooks, logs = InMemoryLogs
        ).tools()
        val write = tools.first { it.name == "notebook_write" }

        write.execute(params("key" to "  表单.手机号\n换行 ", "value" to "13800000000"))
        assertEquals("表单.手机号 换行", notebooks.snapshot("run-1").single().key, "键名要压成一行并去首尾空白")

        val longKey = "k".repeat(WorkflowNotebookPolicy.MAX_KEY_CHARS + 20)
        write.execute(params("key" to longKey, "value" to "v"))
        val truncated = notebooks.snapshot("run-1").first { it.value == "v" }.key
        assertEquals(WorkflowNotebookPolicy.MAX_KEY_CHARS, truncated.length, "超长键名应截断")

        val existing = notebooks.snapshot("run-1").size
        repeat(WorkflowNotebookPolicy.MAX_ENTRIES_PER_RUN - existing) { index ->
            val result = write.execute(params("key" to "auto.$index", "value" to "v"))
            assertFalse(result.contains("达到上限"), "未到上限就应写进去：$result")
        }
        assertEquals(WorkflowNotebookPolicy.MAX_ENTRIES_PER_RUN, notebooks.snapshot("run-1").size)
        val overflow = write.execute(params("key" to "one.more", "value" to "v"))
        assertTrue(overflow.contains("达到上限") && overflow.contains("notebook_read"), "超限要给出整理建议：$overflow")
        // 覆盖写不受条目数限制，否则模型无法整理压缩
        val overwrite = write.execute(params("key" to "auto.0", "value" to "压缩后的要点"))
        assertTrue(overwrite.contains("\"success\":true"), "整理已有条目不该被拒：$overwrite")
    }

    // ---------- 子流程共享 ----------

    @Test
    fun subWorkflowReadsAndWritesTheSameNotebook() = runBlocking {
        val notebooks = FakeNotebooks()
        val llm = ScriptLlm(
            listOf(
                // 父流程「记录」节点
                toolReply("notebook_write", """{"key":"target.account","value":"user@example.com"}"""),
                goNextReply("调用子流程", "交给子流程处理"),
                // 子流程「填表单」节点：读得到父节点写的条目，并留下自己的约定
                toolReply("notebook_read", """{"key":"target.account"}"""),
                toolReply("notebook_write", """{"key":"form.submitted","value":"已提交"}"""),
                goNextReply("结束", "子流程完成")
            )
        )
        val store = FakeStore(
            listOf(main, child),
            mapOf(
                "a" to listOf(
                    node("a", 0, "记录", normalMd("调用子流程")),
                    node("a", 1, "调用子流程", subMd("b", "子流程"))
                ),
                "b" to listOf(node("b", 0, "填表单", normalMd("结束")))
            )
        )
        val harness = Harness(llm = llm, notebooks = notebooks, store = store)
        val runId = harness.runner.start("a")
        harness.awaitDone(runId)

        val toolResults = toolResults(llm)
        assertTrue(
            toolResults.any { it.contains("user@example.com") },
            "子流程节点要能读到父流程写的条目：$toolResults"
        )
        val entries = notebooks.snapshot(runId)
        assertEquals(setOf("target.account", "form.submitted"), entries.map { it.key }.toSet(), "$entries")
        assertEquals("填表单", entries.first { it.key == "form.submitted" }.nodeName, "子节点写入要记子节点名")
        assertTrue(entries.all { it.runId == runId }, "父子流程共用同一本，作用域是同一次运行")
    }

    // ---------- 中断恢复 ----------

    @Test
    fun entriesSurvivePauseAndAreVisibleAfterResume() = runBlocking {
        val notebooks = FakeNotebooks()
        val llm = ScriptLlm(
            listOf(
                toolReply("notebook_write", """{"key":"captcha","value":"已获取验证码 8899"}"""),
                askReply("请输入收到的验证码"),
                goNextReply("结束", "验证码已填")
            )
        )
        val harness = Harness(llm = llm, notebooks = notebooks, store = singleNodeStore())
        val runId = harness.runner.start("a")
        harness.await { harness.runs.run(runId)?.status == "paused" }

        assertEquals("已获取验证码 8899", notebooks.snapshot(runId).single().value, "暂停时条目必须已落库")
        val promptsBeforeResume = llm.turns.size

        harness.runner.resume(runId, "8899")
        harness.awaitDone(runId)

        assertEquals(1, notebooks.snapshot(runId).size, "恢复不该复制或丢失记事本条目")
        val resumedPrompt = llm.turns.drop(promptsBeforeResume)
            .map { it.messages.systemPrompt() }
            .first()
        assertTrue(
            resumedPrompt.contains("【运行记事本】") && resumedPrompt.contains("captcha"),
            "恢复进入节点时提示词要重新带上涨本内容：$resumedPrompt"
        )
    }

    // ---------- 清理策略 ----------

    @Test
    fun startingARunPrunesWithRetentionWindow() = runBlocking {
        val notebooks = FakeNotebooks()
        val harness = Harness(
            llm = ScriptLlm(listOf(goNextReply("结束", "完成"), goNextReply("结束", "完成"))),
            notebooks = notebooks,
            store = singleNodeStore()
        )
        val before = System.currentTimeMillis()
        harness.runner.start("a")
        harness.await { notebooks.pruneCutoffs.isNotEmpty() }

        val cutoff = notebooks.pruneCutoffs.single()
        val expected = before - WorkflowNotebookPolicy.RETENTION_DAYS * 86_400_000L
        assertTrue(
            cutoff in (expected - 60_000L)..(expected + 60_000L),
            "保留窗口应约为 ${WorkflowNotebookPolicy.RETENTION_DAYS} 天前，实际=$cutoff"
        )
        // 节流：同一进程内再次启动不应立刻重复清理
        val callsAfterFirst = notebooks.pruneCutoffs.size
        harness.runner.start("a")
        harness.await { harness.runs.current?.status == "done" }
        assertEquals(callsAfterFirst, notebooks.pruneCutoffs.size, "一小时内不该重复清理")
    }

    @Test
    fun promptIndexSummarizesAndPointsToReadForFullText() {
        val entries = (1..(WorkflowNotebookPolicy.INDEX_MAX_ENTRIES + 3)).map { index ->
            WorkflowNotebookEntry(
                runId = "run-1", workflowId = "a", key = "key.$index",
                value = "很长的内容".repeat(60), nodeName = "节点$index",
                createdAt = index.toLong(), updatedAt = index.toLong()
            )
        }
        val index = WorkflowNotebookTools.promptIndex(entries)
        assertTrue(index.contains("【运行记事本】") && index.contains("key.1"), index)
        assertTrue(index.contains("另有 3 条"), "超出展示上限要提示用 notebook_read：$index")
        assertFalse(index.contains("key.13（"), "只展示前 ${WorkflowNotebookPolicy.INDEX_MAX_ENTRIES} 条")
        assertTrue(
            index.lineSequence().count { it.startsWith("- key.") } == WorkflowNotebookPolicy.INDEX_MAX_ENTRIES,
            "索引行数应与展示上限一致"
        )
        val longLine = index.lineSequence().first { it.startsWith("- key.1（") }
        assertTrue(
            longLine.length <= WorkflowNotebookPolicy.INDEX_PREVIEW_CHARS + 60,
            "每条摘要要压住长度，避免放大 token：$longLine"
        )
        assertEquals("", WorkflowNotebookTools.promptIndex(emptyList()), "空记事本不应产生段落")
    }

    // ---------- 未装配记事本时不出现工具 ----------

    @Test
    fun notebookToolsAbsentWhenStoreNotWired() = runBlocking {
        val llm = ScriptLlm(listOf(goNextReply("结束", "完成")))
        val harness = Harness(llm = llm, notebooks = null, store = singleNodeStore())
        val runId = harness.runner.start("a")
        harness.awaitDone(runId)

        val schemas = llm.turns.single().tools.toString()
        assertFalse(schemas.contains("notebook_"), "没有记事本存储时不该暴露工具：$schemas")
        val systemPrompt = llm.turns.single().messages.systemPrompt()
        assertFalse(systemPrompt.contains("notebook_write"), "提示词也不该提到记事本：$systemPrompt")
    }

    // ---------- harness ----------

    /** 一次运行的装配：记事本可给可不给，便于对比两端行为。 */
    private inner class Harness(
        llm: ScriptLlm,
        notebooks: WorkflowNotebookStore?,
        store: FakeStore = FakeStore(
            listOf(main),
            mapOf("a" to listOf(node("a", 0, "记录", normalMd("使用")), node("a", 1, "使用", normalMd("结束"))))
        )
    ) {
        val runs = FakeRuns()
        val runner = WorkflowRunner(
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
            completions = WorkflowCompletionSink { },
            notebooks = notebooks
        )

        suspend fun awaitDone(runId: String) {
            await { runs.run(runId)?.status == "done" }
            // 终态回传与最后一条提示词是异步落地的，等一下再断言
            delay(40)
        }

        suspend fun await(timeoutMs: Long = 5_000, condition: suspend () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!condition() && System.currentTimeMillis() < deadline) delay(10)
            assertTrue(condition(), "等待超时（${timeoutMs}ms）")
        }
    }

    /** 记录每一轮模型请求（含工具 schema），并按脚本回复。 */
    private class ScriptLlm(replies: List<ChatResponse>) : AgentLlm {
        data class Turn(val messages: List<ChatMessage>, val tools: JsonArray)

        private val pending = ArrayDeque(replies)
        val turns = CopyOnWriteArrayList<Turn>()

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
            turns += Turn(messages.toList(), tools)
            return pending.removeFirst()
        }

        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse = error("unused")
        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    /** 内存版记事本存储，顺带记录 prune 调用，行为对齐两端真实实现。 */
    private class FakeNotebooks : WorkflowNotebookStore {
        private val rows = CopyOnWriteArrayList<WorkflowNotebookEntry>()
        val pruneCutoffs = CopyOnWriteArrayList<Long>()

        /** 快照：按最近更新倒排，和两端真实实现的读取顺序一致。 */
        fun snapshot(runId: String): List<WorkflowNotebookEntry> =
            rows.filter { it.runId == runId }.sortedByDescending { it.updatedAt }

        override suspend fun entries(runId: String) = snapshot(runId)
        override suspend fun entry(runId: String, key: String) =
            rows.firstOrNull { it.runId == runId && it.key == key }

        override suspend fun put(entry: WorkflowNotebookEntry) {
            val index = rows.indexOfFirst { it.runId == entry.runId && it.key == entry.key }
            if (index < 0) {
                rows += entry
            } else {
                rows[index] = entry.copy(createdAt = rows[index].createdAt)
            }
        }

        override suspend fun prune(before: Long) {
            pruneCutoffs += before
            rows.removeAll { it.updatedAt < before }
        }
    }

    private object InMemoryLogs : RunLogSink {
        override suspend fun log(message: WorkflowRunMessage) = Unit
    }

    /** ChatMessage.content 是 Any?（多模态分块），测试里只关心文本。 */
    private fun ChatMessage.text(): String = (content as? String).orEmpty()

    private fun List<ChatMessage>.systemPrompt(): String = first { it.role == "system" }.text()

    /**
     * 模型看到的工具返回。每个节点都是独立的会话，所以要把各轮请求里出现过的
     * tool 消息合起来看，不能只看最后一轮。
     */
    private fun toolResults(llm: ScriptLlm): List<String> =
        llm.turns.flatMap { it.messages }.filter { it.role == "tool" }.map { it.text() }.distinct()

    private fun params(vararg pairs: Pair<String, String>): JsonObject = JsonObject().apply {
        pairs.forEach { (key, value) -> addProperty(key, value) }
    }

    private fun goNextReply(target: String, handoff: String) =
        toolReply("go_next", """{"node":"$target","handoff":"$handoff"}""")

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

    /** 单节点流程：只验证「一次运行」级别的行为时用，免得为节点跳转多准备脚本。 */
    private fun singleNodeStore() = FakeStore(
        listOf(main),
        mapOf("a" to listOf(node("a", 0, "记录", normalMd(WorkflowMarkdown.END))))
    )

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
        @Volatile var current: WorkflowRun? = null
            private set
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
