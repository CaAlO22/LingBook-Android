package com.lingji.app.domain.workflow

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.app.data.agent.AgentRunStatusStore
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity
import com.lingji.app.data.db.entities.WorkflowRunEntity
import com.lingji.app.data.db.entities.WorkflowRunMessageEntity
import com.lingji.app.data.remote.LLMService
import com.lingji.app.data.remote.ToolImageInjection
import com.lingji.app.data.remote.models.ChatMessage
import com.lingji.app.data.remote.models.ImageContentPart
import com.lingji.app.data.remote.models.ImageUrl
import com.lingji.app.data.remote.models.TextContentPart
import com.lingji.app.data.reminder.NoticeScheduler
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.tool.ToolRegistry
import com.lingji.app.domain.tool.image.ConversationImageStore
import com.lingji.app.domain.tool.toOpenAITool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 工作流图编排器。
 *
 * 节点是 Markdown 文档（描述/代理者/操作与结束条件/下个节点名称四强制字段）。
 * 所有节点的描述组装成任务总览，连同完整工作流内容注入每个节点的上下文；
 * 工具集按节点的代理者字段分配。go_next(node, handoff) 显式命名跳转，
 * 支持分支与循环；「结束」为终止目标，访问次数上限防死循环。
 */
@Singleton
class WorkflowRunner @Inject constructor(
    private val llmService: LLMService,
    private val settingsRepository: SettingsRepository,
    private val toolRegistry: ToolRegistry,
    private val workflowDao: WorkflowDao,
    private val runDao: WorkflowRunDao,
    private val noticeScheduler: NoticeScheduler,
    private val agentRunStatusStore: AgentRunStatusStore
) {
    companion object {
        private const val NODE_MAX_ITERATIONS = 16
    }

    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeRuns = ConcurrentHashMap<String, Job>()

    /** 启动工作流，立即返回 runId；执行在后台进行。 */
    suspend fun start(workflowId: String): String {
        val workflow = workflowDao.getByIdOnce(workflowId)
            ?: throw IllegalArgumentException("工作流不存在：$workflowId")
        val nodes = workflowDao.getNodesOnce(workflowId)
        require(nodes.isNotEmpty()) { "工作流没有节点" }
        val errors = WorkflowMarkdown.validate(nodes.map { it.name to it.markdown })
        require(errors.isEmpty()) { "工作流校验未通过：${errors.first()}" }
        val now = System.currentTimeMillis()
        val runId = UUID.randomUUID().toString()
        runDao.insert(
            WorkflowRunEntity(
                id = runId,
                workflowId = workflowId,
                currentNodeIndex = nodes.first().orderIndex,
                currentNodeName = nodes.first().name,
                status = "running",
                handoff = "",
                pendingQuestion = null,
                pendingImage = null,
                createdAt = now,
                updatedAt = now
            )
        )
        log(runId, 0, "system", "▶ 开始工作流「${workflow.name}」（${nodes.size} 个节点，入口：${nodes.first().name}）")
        agentRunStatusStore.syncWorkflow(true, workflow.name, nodes.first().name)
        activeRuns[runId] = scope.launch { executeRun(runId, resumeAnswer = null) }
        return runId
    }

    /** 回答 ask_user 后恢复暂停的运行。 */
    suspend fun resume(runId: String, answer: String): Boolean {
        val run = runDao.getByIdOnce(runId) ?: return false
        if (run.status != "paused" || activeRuns.containsKey(runId)) return false
        log(runId, run.currentNodeIndex, "user", answer)
        runDao.updateProgress(runId, run.currentNodeIndex, run.currentNodeName, run.handoff, "running", System.currentTimeMillis())
        val workflowName = workflowDao.getByIdOnce(run.workflowId)?.name ?: "手机操控"
        agentRunStatusStore.syncWorkflow(true, workflowName, run.currentNodeName)
        activeRuns[runId] = scope.launch { executeRun(runId, resumeAnswer = answer) }
        return true
    }

    fun isRunning(runId: String): Boolean = activeRuns.containsKey(runId)

    /** 用户在执行页终止运行（running 取消协程，paused 直接落库）。 */
    suspend fun cancel(runId: String) {
        val job = activeRuns[runId]
        if (job != null) {
            job.cancel()
            return
        }
        val run = runDao.getByIdOnce(runId) ?: return
        if (run.status == "running" || run.status == "paused") {
            runDao.finish(runId, "aborted", System.currentTimeMillis())
            log(runId, run.currentNodeIndex, "system", "⏹ 用户终止了执行")
            agentRunStatusStore.syncWorkflow(false)
        }
    }

    /** 应用被杀后遗留的 running 记录标记为失败，避免执行页永远转圈。 */
    suspend fun recoverStaleRuns() {
        runDao.getActiveOnce().forEach { run ->
            if (run.status == "running" && !activeRuns.containsKey(run.id)) {
                runDao.finish(run.id, "failed", System.currentTimeMillis())
                log(run.id, run.currentNodeIndex, "system", "⚠ 应用曾被系统终止，本次执行中断，可重新运行")
            }
        }
    }

    private suspend fun executeRun(runId: String, resumeAnswer: String?) {
        try {
            val run = runDao.getByIdOnce(runId) ?: return
            val workflow = workflowDao.getByIdOnce(run.workflowId)
            val nodes = workflowDao.getNodesOnce(run.workflowId)
            if (workflow == null || nodes.isEmpty()) {
                finish(runId, "failed", "工作流或节点不存在")
                return
            }
            val settings = settingsRepository.getSettingsOnce()
            if (settings.apiKey.isBlank() || settings.baseUrl.isBlank() || settings.modelName.isBlank()) {
                finish(runId, "failed", "AI 未配置，无法执行工作流")
                return
            }
            val parsedByName = nodes.associate { it.name to WorkflowMarkdown.parse(it.markdown) }
            var currentName = run.currentNodeName.ifBlank { nodes.first().name }
            var handoff = run.handoff
            var answer = resumeAnswer
            var visits = 0
            val visitCap = (nodes.size * 5).coerceAtLeast(30)
            while (true) {
                val node = nodes.find { it.name == currentName }
                val parsed = parsedByName[currentName]
                if (node == null || parsed == null) {
                    finish(runId, "failed", "节点「$currentName」不存在")
                    return
                }
                visits++
                if (visits > visitCap) {
                    finish(runId, "failed", "节点跳转超过 $visitCap 次，疑似死循环，已停止")
                    return
                }
                runDao.updateProgress(runId, node.orderIndex, currentName, handoff, "running", System.currentTimeMillis())
                log(runId, node.orderIndex, "system", "▶ 节点「$currentName」（第 $visits 次进入）")
                agentRunStatusStore.syncWorkflow(true, workflow.name, currentName)
                when (val outcome = runNode(runId, workflow, nodes, parsedByName, node, parsed, handoff, answer)) {
                    is NodeSignal.Next -> {
                        handoff = outcome.handoff
                        answer = null
                        if (outcome.target == WorkflowMarkdown.END) {
                            finish(runId, "done", "工作流在节点「$currentName」后正常结束")
                            return
                        }
                        currentName = outcome.target
                    }
                    is NodeSignal.Paused -> {
                        runDao.setPaused(runId, outcome.question, outcome.image, System.currentTimeMillis())
                        agentRunStatusStore.syncWorkflow(false)
                        return
                    }
                    is NodeSignal.Aborted -> {
                        finish(runId, "aborted", outcome.reason)
                        return
                    }
                    null -> {
                        finish(runId, "failed", "节点「$currentName」超过 $NODE_MAX_ITERATIONS 步仍未跳转")
                        return
                    }
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { finish(runId, "aborted", "用户终止执行") }
        } catch (t: Throwable) {
            finish(runId, "failed", t.message ?: "未知错误")
        } finally {
            activeRuns.remove(runId)
        }
    }

    /** 跑单个节点；返回控制信号，null 表示步数耗尽。 */
    private suspend fun runNode(
        runId: String,
        workflow: AgentWorkflowEntity,
        nodes: List<WorkflowNodeEntity>,
        parsedByName: Map<String, WorkflowMarkdown.Parsed>,
        node: WorkflowNodeEntity,
        parsed: WorkflowMarkdown.Parsed,
        handoff: String,
        resumeAnswer: String?
    ): NodeSignal? {
        val settings = settingsRepository.getSettingsOnce()
        val imageStore = ConversationImageStore()
        val control = NodeControlTools(runId, node.orderIndex, runDao, imageStore, parsed.nextTargets)
        val controlTools = control.tools()

        val agentTools = WorkflowAgents.toolsFor(parsed.agent) ?: WorkflowAgents.known.getValue(WorkflowAgents.PHONE)
        val tools = JsonArray().apply {
            agentTools.forEach { name -> toolRegistry.getTool(name)?.let { add(it.toOpenAITool()) } }
            controlTools.forEach { add(it.toOpenAITool()) }
        }

        val messages = mutableListOf<ChatMessage>(
            ChatMessage("system", buildNodePrompt(workflow, nodes, parsedByName, node, parsed, handoff))
        )
        val kickoff = buildString {
            if (resumeAnswer != null) {
                append("用户已回答你之前的提问：「").append(resumeAnswer).append("」。请据此继续当前节点。\n")
            }
            append("开始执行当前节点「").append(node.name).append("」。先了解屏幕状态，再按指示操作。")
        }
        if (parsed.images.isNotEmpty()) {
            val parts = mutableListOf<Any>(TextContentPart(text = "当前节点图示（参考图片，以当前屏幕实际状态为准）："))
            parsed.images.forEach { parts.add(ImageContentPart(imageUrl = ImageUrl(it))) }
            parts.add(TextContentPart(text = kickoff))
            messages.add(ChatMessage("user", parts))
        } else {
            messages.add(ChatMessage("user", kickoff))
        }

        var budget = NODE_MAX_ITERATIONS
        while (budget > 0 && control.signal == null) {
            budget--
            val response = llmService.streamChatWithTools(messages, tools, settings, {}, {})
            val message = response.choices?.firstOrNull()?.message
            val toolCalls = message?.tool_calls
            if (toolCalls.isNullOrEmpty()) {
                val content = LLMService.sanitizeOutput(message?.content?.let { it as? String } ?: "")
                if (content.isNotBlank()) {
                    messages.add(ChatMessage("assistant", content))
                    log(runId, node.orderIndex, "agent", content)
                }
                messages.add(ChatMessage("user", "请用工具继续操作；达成结束条件调 go_next 指明目标节点，无法推进调 abort，需要用户输入调 ask_user。"))
                continue
            }
            messages.add(ChatMessage("assistant", message.content, tool_calls = toolCalls))
            for (tc in toolCalls) {
                val name = tc.function.name
                val params = runCatching {
                    gson.fromJson(tc.function.arguments, JsonObject::class.java) ?: JsonObject()
                }.getOrDefault(JsonObject())
                val result = controlTools.find { it.name == name }?.execute(params)
                    ?: toolRegistry.executeTool(name, params)
                messages.add(ChatMessage("tool", result, toolCallId = tc.id))
                ToolImageInjection.maybeInject(result, imageStore, gson, messages)
                if (name == "screenshot") {
                    parseImageNumber(result)?.let { n ->
                        imageStore.getImage(n)?.let { log(runId, node.orderIndex, "agent", "屏幕截图 #$n", it) }
                    }
                }
                if (control.signal != null) break
            }
        }
        return control.signal
    }

    private fun buildNodePrompt(
        workflow: AgentWorkflowEntity,
        nodes: List<WorkflowNodeEntity>,
        parsedByName: Map<String, WorkflowMarkdown.Parsed>,
        node: WorkflowNodeEntity,
        parsed: WorkflowMarkdown.Parsed,
        handoff: String
    ): String = buildString {
        append("你是灵记的工作流执行器，正在执行工作流「").append(workflow.name).append("」。\n\n")
        append("【任务总览】\n")
        nodes.forEach { n ->
            append("- ").append(n.name).append("：").append(parsedByName[n.name]?.description.orEmpty()).append('\n')
        }
        append("\n【完整工作流】\n")
        nodes.forEach { n ->
            append("## 节点：").append(n.name).append('\n')
            append(parsedByName[n.name]?.plainMarkdown.orEmpty()).append("\n\n")
        }
        append("【当前节点】").append(node.name).append("（代理者：").append(parsed.agent).append("）\n")
        if (handoff.isNotBlank()) {
            append("【上一节点交接】").append(handoff).append('\n')
        }
        append(
            """

【规则】
- 节点指示是经验提示，不是脚本：每步以当前屏幕实际状态为准，先 get_screen（控件树不够用时 screenshot）再操作。
- 涉及付款、发送消息、删除数据等不可逆动作，必须先 ask_user 征得用户同意。
- 达成当前节点的结束条件后调用 go_next，node 必须取自本节点「下个节点名称」（${parsed.nextTargets.joinToString(" / ")}），handoff 写清屏幕状态与目标节点需知事实；「结束」表示完成工作流。未达成条件禁止跳转。
- 同一动作失败两次就换策略；仍无望则 abort 说明原因，不要空转。
- 需要用户决策或信息时 ask_user（可附截图编号），流程会暂停等待回答。
- 点击、滑动、返回可能触发界面切换或加载：需要确认跳转结果时，截图必须带 wait_ms=1000~2000 延时；仍是旧画面就加大 wait_ms 重拍，确认画面确实未变化前不要补点同一位置。
- 页面加载/应用启动用 wait 等待，不要连续空点。
- 游戏、画布等没有控件树的界面，先用 screenshot 定位，再用 swipe 的坐标模式滑动；需要慢速拖动时加大 duration_ms。""".trimIndent()
        )
    }

    private suspend fun finish(runId: String, status: String, summary: String) {
        agentRunStatusStore.syncWorkflow(false)
        runDao.finish(runId, status, System.currentTimeMillis())
        val run = runDao.getByIdOnce(runId)
        val workflowName = run?.let { workflowDao.getByIdOnce(it.workflowId)?.name } ?: "工作流"
        val (title, text) = when (status) {
            "done" -> "工作流「$workflowName」已完成" to summary
            "aborted" -> "工作流「$workflowName」已终止" to summary
            else -> "工作流「$workflowName」执行失败" to summary
        }
        log(runId, run?.currentNodeIndex ?: 0, "system", "■ $title：$summary")
        noticeScheduler.notifyResult(title, text)
    }

    private suspend fun log(runId: String, nodeIndex: Int, role: String, content: String, image: String? = null) {
        runDao.insertMessage(
            WorkflowRunMessageEntity(
                id = UUID.randomUUID().toString(),
                runId = runId,
                nodeIndex = nodeIndex,
                role = role,
                content = content,
                imageUri = image,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    private fun parseImageNumber(result: String): Int? = runCatching {
        gson.fromJson(result, JsonObject::class.java)?.get("image_number")?.asInt
    }.getOrNull()
}