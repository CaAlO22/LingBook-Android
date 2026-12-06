package com.lingji.agent.workflow

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.ImageStore
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ImageContentPart
import com.lingji.agent.llm.ImageUrl
import com.lingji.agent.llm.Sanitize
import com.lingji.agent.llm.TextContentPart
import com.lingji.agent.loop.ToolImageInjection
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
import com.lingji.agent.port.WorkflowAssetStore
import com.lingji.agent.port.WorkflowStore
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.buildJsonObject
import com.lingji.agent.tool.toOpenAITool
import com.lingji.agent.tool.toolError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 暂停恢复时优先使用已保存节点名；旧数据为空则按 orderIndex 回退，避免从首节点重跑。 */
fun resolveWorkflowCurrentNodeName(
    nodes: List<WorkflowNode>,
    savedName: String,
    savedIndex: Int
): String = savedName.ifBlank {
    nodes.firstOrNull { it.orderIndex == savedIndex }?.name ?: nodes.first().name
}

/** 工作流执行限制；平台可按需注入更严格或更宽松的上限。 */
data class WorkflowExecutionLimits(
    /** 子工作流最大嵌套层数（顶层不算）。默认 10。 */
    val maxSubWorkflowDepth: Int = DEFAULT_MAX_SUB_WORKFLOW_DEPTH
) {
    init {
        require(maxSubWorkflowDepth in 1..50) { "子工作流嵌套层数必须在 1..50 之间" }
    }

    companion object {
        const val DEFAULT_MAX_SUB_WORKFLOW_DEPTH = 10
    }
}

/**
 * 工作流图编排器（跨端单一真源）。
 *
 * 节点是 Markdown 文档（描述/代理者/操作与结束条件/下个节点名称四强制字段）。
 * 所有节点的描述组装成任务总览，连同完整工作流内容注入每个节点的上下文；
 * 工具集按节点的代理者字段分配。go_next(node, handoff) 显式命名跳转，
 * 支持分支与循环；「结束」为终止目标，访问次数上限防死循环。
 *
 * 代理者为「子工作流」时，节点不调用模型，而是按顺序执行被引用工作流的节点，
 * 完成后回到父流程。嵌套运行共用同一条运行记录，日志用缩进体现父子层级；
 * 只有最顶层运行结束才回传一次结果。
 *
 * 平台差异全部经端口注入：LLM 网关、工具注册表、工作流存储、通知、运行岛、设备准备。
 */
class WorkflowRunner(
    private val llm: AgentLlm,
    private val settings: SettingsSource,
    private val tools: ToolProvider,
    private val store: WorkflowStore,
    private val runs: WorkflowRunStore,
    private val logs: RunLogSink,
    private val notices: NoticeSink,
    private val status: RunStatusSink,
    private val images: ImageStore,
    private val device: DeviceProfile,
    private val assets: WorkflowAssetStore? = null,
    /** agent 发起运行结束后的回执出口；UI 发起的运行不会调用。 */
    private val completions: WorkflowCompletionSink = WorkflowCompletionSink.None,
    private val gson: Gson = Gson(),
    /** 子工作流嵌套深度等执行限制。 */
    private val limits: WorkflowExecutionLimits = WorkflowExecutionLimits(),
    /** 运行记事本；为 null 时三个 notebook_* 工具不出现（如旧数据/精简装配）。 */
    private val notebooks: WorkflowNotebookStore? = null
) {
    companion object {
        private const val NODE_MAX_ITERATIONS = 30
        private const val MAX_RUN_INPUT_CHARS = 20_000
        private const val MAX_RUN_INPUT_IMAGES = 9
        private const val CHAT_MAX_ITERATIONS = 8

        /** 点「停止」后最多等多久让执行协程收尾；超时就先落终态，界面不再挂着「正在停止」。 */
        private const val CANCEL_JOIN_TIMEOUT_MS = 2_000L
        private const val CHAT_HISTORY_MESSAGES = 40
        private const val CHAT_MESSAGE_CHARS = 1_200
        private const val CHAT_EVENT_LINES = 8
        private const val REPORT_STEP_LINES = 12

        /** 记事本过期清理的进程内节流间隔（1 小时）。 */
        private const val NOTEBOOK_PRUNE_INTERVAL_MS = 60 * 60 * 1000L

        /** 中断后对话里唯一的显式恢复入口；普通消息不会自动触发。 */
        const val RESUME_TOOL_NAME = "resume_workflow"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeRuns = ConcurrentHashMap<String, Job>()

    /**
     * 正在收尾的取消：协程一退出就从 [activeRuns] 摘掉登记，而「已终止」还要再写几步。
     * 这中间 [recoverStaleRuns] 若被工作流页刷新触发，会把这个正在收尾的运行当成
     * 「应用被系统终止」的僵尸运行扫成执行失败——用户点了停止，看到的却是失败或没反应。
     */
    private val cancellingRuns: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val chattingRuns: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val completionTracker = WorkflowCompletionTracker()
    private val _runStarted = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /** 记事本清理节流：每次启动运行最多清一次，避免高频运行把工作流页拖慢。 */
    private val lastNotebookPruneAt = java.util.concurrent.atomic.AtomicLong(0L)

    /** Agent 启动工作流后用于导航到执行页；手动列表启动不重复发事件。 */
    val runStarted: SharedFlow<String> = _runStarted

    /** 启动工作流，立即返回 runId；执行在后台进行。 */
    suspend fun start(
        workflowId: String,
        input: String = "",
        inputImages: List<String> = emptyList(),
        announce: Boolean = true,
        origin: WorkflowRunOrigin = WorkflowRunOrigin.UI,
        originRef: String? = null
    ): String {
        // 平台准备：安卓是无障碍自愈 + 屏幕共享授权；不满足时抛错阻止盲跑
        device.prepare()?.let { throw IllegalStateException(it) }
        val workflow = store.byId(workflowId)
            ?: throw IllegalArgumentException("工作流不存在：$workflowId")
        val nodes = store.nodes(workflowId)
        require(nodes.isNotEmpty()) { "工作流没有节点" }
        val errors = WorkflowMarkdown.validate(nodes.map { it.name to it.markdown })
        require(errors.isEmpty()) { "工作流校验未通过：${errors.first()}" }
        val now = System.currentTimeMillis()
        val runId = UUID.randomUUID().toString()
        runs.insert(
            WorkflowRun(
                id = runId,
                workflowId = workflowId,
                currentNodeIndex = nodes.first().orderIndex,
                currentNodeName = nodes.first().name,
                status = "running",
                handoff = "",
                pendingQuestion = null,
                pendingImage = null,
                input = input.take(MAX_RUN_INPUT_CHARS),
                inputImagesJson = gson.toJson(inputImages.take(MAX_RUN_INPUT_IMAGES)),
                visitCount = 0,
                createdAt = now,
                updatedAt = now
            )
        )
        completionTracker.remember(runId, origin, originRef)
        pruneNotebooksThrottled()
        log(runId, 0, "system", "▶ 开始工作流「${workflow.name}」（${nodes.size} 个节点，入口：${nodes.first().name}）")
        // 先登记协程再点亮运行状态：见 [registerRun]，否则岛上这次「停止」可能取消不到任何东西
        val job = registerRun(runId) { executeRun(runId, resumeAnswer = null) }
        status.syncWorkflow(runId, true, workflow.name, nodes.first().name)
        job.start()

        if (announce) _runStarted.emit(runId)
        return runId
    }

    /**
     * 记事本按运行保留（执行页要回看这次运行记了什么），但已结束很久的运行不必一直占空间。
     *
     * 清理只在进程内节流触发（启动运行、回收僵尸运行时），删除条件由平台实现把关：
     * 只清「已进入终态且久未更新」的运行条目，以及运行记录本身已被删掉的孤立条目。
     * 失败静默——清理不该影响这次运行。
     */
    private fun pruneNotebooksThrottled() {
        val store = notebooks ?: return
        val now = System.currentTimeMillis()
        val last = lastNotebookPruneAt.get()
        if (now - last < NOTEBOOK_PRUNE_INTERVAL_MS) return
        if (!lastNotebookPruneAt.compareAndSet(last, now)) return
        val cutoff = now - WorkflowNotebookPolicy.RETENTION_DAYS * 86_400_000L
        scope.launch { runCatching { store.prune(cutoff) } }
    }

    /** 回答 ask_user 后恢复暂停的运行。 */
    suspend fun resume(runId: String, answer: String): Boolean {
        val run = runs.run(runId) ?: return false
        if (run.status != "paused" || activeRuns.containsKey(runId)) return false
        log(runId, run.currentNodeIndex, "user", answer)
        runs.updateProgress(runId, run.currentNodeIndex, run.currentNodeName, run.handoff, "running", System.currentTimeMillis())
        val workflowName = store.byId(run.workflowId)?.name ?: "手机操控"
        val job = registerRun(runId) { executeRun(runId, resumeAnswer = answer) }
        status.syncWorkflow(runId, true, workflowName, run.currentNodeName)
        job.start()
        return true
    }

    fun isRunning(runId: String): Boolean = activeRuns.containsKey(runId)

    /**
     * 以「先登记、后启动」的方式开一个执行协程，返回尚未启动的 Job。
     *
     * 顺序很关键：必须先在 [activeRuns] 里占好位置，再点亮运行状态让 AI 岛显示「停止」。
     * 反过来做就存在一段「岛已经能点停止、activeRuns 里却还没有这个运行」的窗口，
     * 而 [cancel]/[cancelAll] 只认 activeRuns——那次点击谁也取消不了，运行照旧往下跑，
     * 用户看到的就是「点了停止没反应」。LAZY 启动保证登记完成后才真正开始执行。
     */
    private fun registerRun(runId: String, block: suspend CoroutineScope.() -> Unit): Job =
        scope.launch(start = CoroutineStart.LAZY, block = block).also { activeRuns[runId] = it }

    /**
     * 显式恢复一个已结束（done / failed / aborted）的运行。
     *
     * 注意：这不是「发送消息」的默认路径。普通消息走 [chat]，只有用户明确要求继续、
     * 且模型调用 [RESUME_TOOL_NAME] 时才会走到这里；恢复不会由下一句话隐式触发。
     */
    suspend fun resumeConversation(runId: String, text: String): Boolean {
        val run = runs.run(runId) ?: return false
        if (run.status == "running" || run.status == "paused" ||
            activeRuns.containsKey(runId) || chattingRuns.contains(runId)
        ) return false
        if (text.isNotBlank()) log(runId, run.currentNodeIndex, "user", text)
        startResume(runId, text.trim().takeIf { it.isNotBlank() })
        return true
    }

    /**
     * 运行结束/被中断后的普通对话。
     *
     * 不推进工作流：把完整运行上下文交给模型，由模型正常回答；只有在用户明确
     * 要求继续时，模型才会调用 [RESUME_TOOL_NAME] 显式恢复。返回 false 表示
     * 当前运行仍在执行、已暂停（应走回答输入）或并发对话中。
     */
    suspend fun chat(runId: String, text: String): Boolean {
        val question = text.trim()
        if (question.isEmpty()) return false
        val run = runs.run(runId) ?: return false
        if (run.status == "running" || run.status == "paused") return false
        if (activeRuns.containsKey(runId) || !chattingRuns.add(runId)) return false
        try {
            if (!settings.isConfigured()) {
                log(runId, run.currentNodeIndex, "system", "⚠ AI 未配置，无法对话")
                return false
            }
            val workflow = store.byId(run.workflowId) ?: return false
            val nodes = store.nodes(run.workflowId)
            val history = runs.messages(runId)
            log(runId, run.currentNodeIndex, "user", question.take(MAX_RUN_INPUT_CHARS))
            val conversation = mutableListOf(
                ChatMessage(
                    "system",
                    buildChatPrompt(
                        run, workflow, nodes, history,
                        notebooks?.let { runCatching { it.entries(runId) }.getOrDefault(emptyList()) }.orEmpty()
                    )
                )
            )
            history.filter { it.role == "user" || it.role == "agent" }
                .filter { it.content.isNotBlank() }
                .takeLast(CHAT_HISTORY_MESSAGES)
                .forEach { m ->
                    conversation.add(
                        ChatMessage(
                            if (m.role == "user") "user" else "assistant",
                            m.content.take(CHAT_MESSAGE_CHARS)
                        )
                    )
                }
            conversation.add(ChatMessage("user", question))

            val schemas = JsonArray().apply {
                addAll(tools.schemas())
                add(resumeToolSchema())
            }
            var loggedFinal = false
            var budget = CHAT_MAX_ITERATIONS
            while (budget-- > 0) {
                currentCoroutineContext().ensureActive()
                val response = llm.streamChat(conversation, schemas, {}, {})
                val message = response.choices?.firstOrNull()?.message
                val toolCalls = message?.tool_calls
                if (toolCalls.isNullOrEmpty()) {
                    val content = Sanitize.output((message?.content as? String).orEmpty())
                    if (content.isNotBlank()) {
                        log(runId, run.currentNodeIndex, "agent", content)
                        loggedFinal = true
                    }
                    break
                }
                conversation.add(ChatMessage("assistant", message.content, tool_calls = toolCalls))
                val pendingImages = mutableListOf<ImageContentPart>()
                var resumed = false
                for (tc in toolCalls) {
                    val name = tc.function.name
                    val params = runCatching {
                        gson.fromJson(tc.function.arguments, JsonObject::class.java) ?: JsonObject()
                    }.getOrDefault(JsonObject())
                    if (name == RESUME_TOOL_NAME) {
                        val instruction = params.get("instruction")
                            ?.takeIf { it.isJsonPrimitive && !it.isJsonNull }
                            ?.asString.orEmpty()
                        val started = startResume(runId, instruction.trim().takeIf { it.isNotBlank() })
                        conversation.add(
                            ChatMessage(
                                "tool",
                                if (started) buildJsonObject {
                                    "success" to true
                                    "note" to "已恢复工作流，从当前节点继续执行"
                                }.toString() else toolError(
                                    ToolErrorCode.EXECUTION_FAILED,
                                    "当前运行状态不允许恢复",
                                    "suggestion" to "可能已在执行或仍处于暂停等待回答"
                                ),
                                toolCallId = tc.id
                            )
                        )
                        if (started) {
                            val note = (message.content as? String)?.trim().orEmpty()
                                .ifBlank { "好的，已恢复工作流，从中断处继续执行。" }
                            log(runId, run.currentNodeIndex, "agent", note)
                            loggedFinal = true
                            resumed = true
                            break
                        }
                    } else {
                        val result = tools.executeTool(name, params)
                        conversation.add(ChatMessage("tool", result, toolCallId = tc.id))
                        pendingImages.addAll(ToolImageInjection.imageParts(result, images, gson))
                    }
                }
                ToolImageInjection.appendImages(pendingImages, conversation)
                if (resumed) break
            }
            if (!loggedFinal) log(runId, run.currentNodeIndex, "system", "⚠ 对话轮次达到上限，未得到正式回复")
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log(runId, run.currentNodeIndex, "system", "⚠ 对话失败：${t.message ?: "未知错误"}")
            return false
        } finally {
            chattingRuns.remove(runId)
        }
    }

    /** 更新状态并启动执行协程；调用方负责判断是否允许恢复。 */
    private suspend fun startResume(runId: String, resumeAnswer: String?): Boolean {
        val run = runs.run(runId) ?: return false
        if (run.status == "running" || run.status == "paused" || activeRuns.containsKey(runId)) return false
        val now = System.currentTimeMillis()
        runs.updateVisitCount(runId, 0, now)
        runs.updateProgress(runId, run.currentNodeIndex, run.currentNodeName, run.handoff, "running", now)
        // 恢复视为同一运行的新一回执行：保留原发起方，但允许本次结束再回传一次
        completionTracker.beginAttempt(runId)
        val workflowName = store.byId(run.workflowId)?.name ?: "手机操控"
        log(runId, run.currentNodeIndex, "system", "▶ 用户与助手确认后恢复工作流「$workflowName」（第 ${run.currentNodeIndex + 1} 步：${run.currentNodeName}）")
        val job = registerRun(runId) {
            executeRun(runId, resumeAnswer = resumeAnswer, resumeKind = ResumeKind.RESUME)
        }
        status.syncWorkflow(runId, true, workflowName, run.currentNodeName)
        job.start()
        return true
    }

    /** 全局「停止」：终止当前所有活动运行（通知栏停止按钮使用）。 */
    suspend fun cancelAll() {
        activeRuns.keys.toList().forEach { cancel(it) }
    }

    /** 用户在执行页终止运行（running 取消协程，paused 直接落库）。 */
    suspend fun cancel(runId: String) {
        val job = activeRuns[runId]
        if (job != null) {
            // 先把「正在收尾」登记上再动手：协程一退出就会自己摘掉 activeRuns 登记，
            // 而终态还要多写几步。没有这条登记，窗口里的工作流页刷新会把这次终止
            // 误判成「应用被系统终止」的僵尸运行，扫成执行失败（用户视角＝停止没反应）。
            cancellingRuns.add(runId)
            try {
                job.cancel()
                // 只等一小会儿：被取消的协程可能还卡在「读完这一轮流式响应」上（阻塞 IO 不响应取消，
                // LLMService 已加 HttpCancelBridge 主动掐断，但第三方端口/其它长调用仍可能慢）。
                // 干等下去时执行页与 AI 岛会一直挂着「正在停止…」，看起来就像按钮坏了；
                // 超时后先把终态落库、界面立刻收工，协程自己稍后沿取消路径退出（finish 幂等）。
                withContext(NonCancellable) { withTimeoutOrNull(CANCEL_JOIN_TIMEOUT_MS) { job.join() } }
                // 协程可能在 executeRun 进入前就被取消（try/finally 不会执行），也可能 join 超时后
                // 还没来得及落终态。按数据库里的实际状态兜底：仍是 running 才写「已终止」，
                // 协程自己已写好终态时不重复落库，免得同一事件出现两种口径。
                withContext(NonCancellable) {
                    if (runs.run(runId)?.status == "running") {
                        complete(
                            runId, "aborted", "用户终止了执行",
                            notify = false, eventLog = "⏹ 用户终止了执行"
                        )
                    }
                }
            } finally {
                activeRuns.remove(runId)
                cancellingRuns.remove(runId)
            }
            return
        }
        val run = runs.run(runId) ?: return
        if (run.status == "running" || run.status == "paused") {
            complete(
                runId, "aborted", "用户终止了执行",
                notify = false, eventLog = "⏹ 用户终止了执行"
            )
        }
    }

    /** 应用被杀后遗留的 running 记录标记为失败，避免执行页永远转圈。 */
    suspend fun recoverStaleRuns() {
        pruneNotebooksThrottled()
        runs.active().forEach { run ->
            // cancellingRuns：正在被用户终止、只是还没写完终态的运行，不是僵尸。
            if (
                run.status == "running" &&
                !activeRuns.containsKey(run.id) &&
                !cancellingRuns.contains(run.id)
            ) {
                complete(
                    run.id, "failed", "应用曾被系统终止，本次执行中断，可重新运行",
                    notify = false, eventLog = "⚠ 应用曾被系统终止，本次执行中断，可重新运行"
                )
            }
        }
    }

    /** 恢复进入节点的语义：回答提问，还是用户明确要求继续执行。 */
    private enum class ResumeKind { ANSWER, RESUME }

    /** 单次流程推进的结果；子流程只向上传播，不自行落终态或回执。 */
    private sealed interface FlowOutcome {
        data class Done(val summary: String, val handoff: String) : FlowOutcome
        data class Paused(
            val question: String,
            val image: String?,
            /** 从顶层节点到实际暂停节点的路径，用于恢复时逐层进入。 */
            val path: List<String>,
            val handoff: String
        ) : FlowOutcome
        data class Aborted(val reason: String) : FlowOutcome
        data class Failed(val reason: String) : FlowOutcome
    }

    private suspend fun executeRun(
        runId: String,
        resumeAnswer: String?,
        resumeKind: ResumeKind = ResumeKind.ANSWER
    ) {
        try {
            val run = runs.run(runId) ?: return
            val workflow = store.byId(run.workflowId)
            val nodes = store.nodes(run.workflowId)
            if (workflow == null || nodes.isEmpty()) {
                finish(runId, "failed", "工作流或节点不存在")
                return
            }
            if (!settings.isConfigured()) {
                finish(runId, "failed", "AI 未配置，无法执行工作流")
                return
            }
            val parsedByName = nodes.associate { it.name to WorkflowMarkdown.parse(it.markdown) }
            val inputImages = runCatching {
                gson.fromJson(run.inputImagesJson, Array<String>::class.java)?.toList().orEmpty()
            }.getOrDefault(emptyList())
            // 保存的名称可能是嵌套路径（父节点::子流程Id::子节点），据此恢复子流程内部位置
            val savedPath = WorkflowReferences.parseNodePath(
                resolveWorkflowCurrentNodeName(nodes, run.currentNodeName, run.currentNodeIndex)
            )
            val parsedTop = savedPath.firstOrNull().orEmpty()
            val startName = nodes.firstOrNull { it.name == parsedTop }?.name
                ?: resolveWorkflowCurrentNodeName(nodes, run.currentNodeName, run.currentNodeIndex)
            val resumePath = savedPath.takeIf { it.firstOrNull() == startName }
            val subResults = mutableListOf<String>()
            val outcome = executeFlow(
                runId = runId,
                workflow = workflow,
                nodes = nodes,
                parsedByName = parsedByName,
                startName = startName,
                input = run.input,
                inputImages = inputImages,
                initialHandoff = run.handoff,
                resumeAnswer = resumeAnswer,
                resumeKind = resumeKind,
                callStack = listOf(workflow),
                depth = 0,
                resumePath = resumePath,
                visitsStart = run.visitCount,
                subResults = subResults
            )
            when (outcome) {
                is FlowOutcome.Done -> {
                    val extra = subResults.distinct().takeIf { it.isNotEmpty() }
                        ?.joinToString("；", prefix = "；子流程：")
                        .orEmpty()
                    finish(runId, "done", outcome.summary + extra)
                }
                is FlowOutcome.Paused -> {
                    val topNode = nodes.firstOrNull { it.name == outcome.path.firstOrNull() }
                    val displayName = if (outcome.path.size > 1) {
                        WorkflowReferences.buildNodePath(outcome.path)
                    } else {
                        topNode?.name ?: outcome.path.firstOrNull().orEmpty()
                    }
                    runs.updateProgress(
                        runId, topNode?.orderIndex ?: run.currentNodeIndex, displayName,
                        outcome.handoff, "running", System.currentTimeMillis()
                    )
                    runs.setPaused(runId, outcome.question, outcome.image, System.currentTimeMillis())
                    status.syncWorkflow(runId, false, "", "")
                }
                is FlowOutcome.Aborted -> finish(runId, "aborted", outcome.reason)
                is FlowOutcome.Failed -> finish(runId, "failed", outcome.reason)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { finish(runId, "aborted", "用户终止执行") }
        } catch (t: Throwable) {
            finish(runId, "failed", t.message ?: "未知错误")
        } finally {
            activeRuns.remove(runId)
        }
    }

    private fun indent(depth: Int): String = if (depth <= 0) "" else "    ".repeat(depth - 1) + "↳ "

    /**
     * 推进一个流程（顶层或子流程）。
     *
     * 顶层按节点的「下个节点名称」跳转；子流程按 orderIndex 顺序执行，
     * 只有「结束」会提前结束子流程，其他跳转目标被忽略并记录。子流程节点完成后，
     * 父节点的「结束」只在父流程末尾才结束整个运行，否则按顺序进入下一个节点。
     * 暂停/失败/终止全部向上返回，由 [executeRun] 统一落库，避免子流程单独回执。
     */
    private suspend fun executeFlow(
        runId: String,
        workflow: Workflow,
        nodes: List<WorkflowNode>,
        parsedByName: Map<String, WorkflowMarkdown.Parsed>,
        startName: String,
        input: String,
        inputImages: List<String>,
        initialHandoff: String,
        resumeAnswer: String?,
        resumeKind: ResumeKind,
        callStack: List<Workflow>,
        depth: Int,
        resumePath: List<String>?,
        visitsStart: Int,
        subResults: MutableList<String>
    ): FlowOutcome {
        var currentName = startName
        var handoff = initialHandoff
        var answer = resumeAnswer
        var visits = visitsStart
        var activeResume = resumePath?.takeIf { it.firstOrNull() == startName }
        val visitCap = (nodes.size * 5).coerceAtLeast(30)
        while (true) {
            val node = nodes.find { it.name == currentName }
            val parsed = parsedByName[currentName]
            if (node == null || parsed == null) {
                return FlowOutcome.Failed(
                    "节点「$currentName」不存在" + if (depth > 0) "（子工作流「${workflow.name}」）" else ""
                )
            }
            visits++
            if (depth == 0) {
                // 累计次数持久化，暂停恢复后继续累计，避免反复 ask_user 绕过上限
                runs.updateVisitCount(runId, visits, System.currentTimeMillis())
            }
            if (visits > visitCap) {
                return FlowOutcome.Failed(
                    if (depth == 0) "节点跳转超过 $visitCap 次，疑似死循环，已停止"
                    else "子工作流「${workflow.name}」节点跳转超过 $visitCap 次，疑似死循环，已停止"
                )
            }
            if (depth == 0) {
                runs.updateProgress(runId, node.orderIndex, currentName, handoff, "running", System.currentTimeMillis())
            }
            status.syncWorkflow(
                runId, true, workflow.name, WorkflowReferences.displayNodeName(currentName),
                detail = if (depth > 0) "子工作流 ${depth} 级" else ""
            )
            log(
                runId, node.orderIndex, "system",
                "▶ 节点「$currentName」（第 $visits 次进入）" + if (depth > 0) " · 子工作流「${workflow.name}」" else "",
                depth = depth
            )

            if (parsed.isSubWorkflow) {
                val ref = parsed.subWorkflow
                    ?: return FlowOutcome.Failed("子工作流节点「$currentName」缺少引用")
                val child = WorkflowReferences.resolve(ref, store.all())
                    ?: return FlowOutcome.Failed(
                        "子工作流「${ref.name.ifBlank { ref.workflowId }}」（ID: ${ref.workflowId}）不存在，" +
                            "可能已被删除；请编辑引用或重新导入"
                    )
                if (callStack.any { it.id == child.id }) {
                    val chain = (callStack + child).joinToString(" → ") { it.name }
                    log(runId, node.orderIndex, "system", "✗ 检测到循环引用：$chain", depth = depth + 1)
                    return FlowOutcome.Failed("检测到循环引用：$chain")
                }
                if (depth + 1 > limits.maxSubWorkflowDepth) {
                    val chain = (callStack + child).joinToString(" → ") { it.name }
                    log(
                        runId, node.orderIndex, "system",
                        "✗ 子工作流嵌套超过 ${limits.maxSubWorkflowDepth} 层：$chain", depth = depth + 1
                    )
                    return FlowOutcome.Failed(
                        "子工作流嵌套超过 ${limits.maxSubWorkflowDepth} 层：$chain"
                    )
                }
                val childNodes = store.nodes(child.id)
                if (childNodes.isEmpty()) {
                    return FlowOutcome.Failed("子工作流「${child.name}」没有节点")
                }
                val childParsed = childNodes.associate { it.name to WorkflowMarkdown.parse(it.markdown) }
                val childResume = activeResume?.takeIf {
                    it.size >= 3 && it[1] == child.id
                }?.drop(2)
                log(
                    runId, node.orderIndex, "system",
                    "▶ 子工作流「${child.name}」开始（${childNodes.size} 个节点，嵌套 ${depth + 1} 级）",
                    depth = depth + 1
                )
                val outcome = executeFlow(
                    runId = runId,
                    workflow = child,
                    nodes = childNodes,
                    parsedByName = childParsed,
                    startName = childResume?.firstOrNull()
                        ?.takeIf { name -> childNodes.any { it.name == name } }
                        ?: childNodes.first().name,
                    input = input,
                    inputImages = inputImages,
                    initialHandoff = handoff,
                    resumeAnswer = answer,
                    resumeKind = resumeKind,
                    callStack = callStack + child,
                    depth = depth + 1,
                    resumePath = childResume,
                    visitsStart = 0,
                    subResults = subResults
                )
                activeResume = null
                when (outcome) {
                    is FlowOutcome.Done -> {
                        handoff = outcome.handoff
                        subResults += "「${child.name}」${outcome.summary}"
                        log(
                            runId, node.orderIndex, "system",
                            "■ 子工作流「${child.name}」完成：${outcome.summary}", depth = depth + 1
                        )
                        if (depth == 0) {
                            val target = parsed.nextTargets.firstOrNull()
                                ?: return FlowOutcome.Failed("子工作流节点「$currentName」未配置 #下个节点名称")
                            val index = nodes.indexOf(node)
                            if (target == WorkflowMarkdown.END) {
                                if (index >= nodes.lastIndex) {
                                    return FlowOutcome.Done("工作流在节点「$currentName」后正常结束", handoff)
                                }
                                // 子流程节点默认写「结束」，后面还有节点时只代表本子流程结束，按顺序续跑
                                val followUp = nodes[index + 1].name
                                log(
                                    runId, node.orderIndex, "system",
                                    "（「结束」后面还有节点，按顺序进入「$followUp」）", depth = depth
                                )
                                currentName = followUp
                            } else {
                                if (parsed.nextTargets.size > 1) {
                                    log(
                                        runId, node.orderIndex, "system",
                                        "⚠ 子工作流节点有多个下个节点，按第一个「$target」继续", depth = depth
                                    )
                                }
                                currentName = target
                            }
                            answer = null
                        } else {
                            val index = nodes.indexOf(node)
                            if (index >= nodes.lastIndex) {
                                return FlowOutcome.Done(
                                    "完成全部 ${nodes.size} 个节点", handoff
                                )
                            }
                            currentName = nodes[index + 1].name
                            answer = null
                        }
                    }
                    is FlowOutcome.Paused -> return FlowOutcome.Paused(
                        outcome.question, outcome.image,
                        // 路径固定为「父节点::子流程Id::子节点…」，恢复时据此逐层进入
                        listOf(currentName, child.id) + outcome.path,
                        handoff
                    )
                    is FlowOutcome.Aborted -> return outcome
                    is FlowOutcome.Failed -> return outcome
                }
                continue
            }

            activeResume = null
            when (val signal = runNode(
                runId, workflow, nodes, parsedByName, node, parsed,
                input = input,
                inputImages = inputImages,
                handoff = handoff,
                resumeAnswer = answer,
                resumeKind = resumeKind,
                logPrefix = indent(depth)
            )) {
                is NodeSignal.Next -> {
                    handoff = signal.handoff
                    answer = null
                    // 这里的「结束」来自本层节点自己，只收尾本层：
                    // 顶层结束整个运行；子流程结束自己、把控制权交回上层。
                    // 「子工作流跑完」走的是上面的 isSubWorkflow 分支（FlowOutcome.Done），
                    // 那条路径才需要按父节点的 #下个节点名称 顺位继续，两者不能混在一起判断。
                    if (signal.target == WorkflowMarkdown.END) {
                        return FlowOutcome.Done(
                            if (depth == 0) "工作流在节点「$currentName」后正常结束"
                            else "在节点「$currentName」后完成（共 ${nodes.size} 个节点）",
                            handoff
                        )
                    }
                    if (depth == 0) {
                        currentName = signal.target
                    } else {
                        // 子流程严格按顺序执行，显式跳转目标只用于结束判断
                        val followUp = nodes.getOrNull(nodes.indexOf(node) + 1)
                            ?: return FlowOutcome.Done(
                                "在节点「$currentName」后完成（共 ${nodes.size} 个节点）", handoff
                            )
                        log(
                            runId, node.orderIndex, "system",
                            "（子工作流按顺序执行，忽略跳转目标「${signal.target}」）", depth = depth
                        )
                        currentName = followUp.name
                    }
                }
                is NodeSignal.Paused -> return FlowOutcome.Paused(
                    signal.question, signal.image, listOf(currentName), handoff
                )
                is NodeSignal.Aborted -> return FlowOutcome.Aborted(
                    if (depth == 0) signal.reason
                    else "子工作流「${workflow.name}」在节点「$currentName」终止：${signal.reason}"
                )
                null -> return FlowOutcome.Failed(
                    if (depth == 0) "节点「$currentName」超过 $NODE_MAX_ITERATIONS 步仍未跳转"
                    else "子工作流「${workflow.name}」节点「$currentName」超过 $NODE_MAX_ITERATIONS 步仍未跳转"
                )
            }
        }
    }

    /** 跑单个节点；返回控制信号，null 表示步数耗尽。 */
    private suspend fun runNode(
        runId: String,
        workflow: Workflow,
        nodes: List<WorkflowNode>,
        parsedByName: Map<String, WorkflowMarkdown.Parsed>,
        node: WorkflowNode,
        parsed: WorkflowMarkdown.Parsed,
        input: String,
        inputImages: List<String>,
        handoff: String,
        resumeAnswer: String?,
        resumeKind: ResumeKind,
        logPrefix: String = ""
    ): NodeSignal? {
        // 截图工具写入的是全局 ImageStore，这里必须复用同一实例，
        // 否则 ask_user 附图与图片注入查不到工作流执行期间的截图
        val control = NodeControlTools(
            runId, node.orderIndex, logs, images, parsed.nextTargets, logPrefix
        )
        // 记事本工具与节点控制工具同属「编排器才知道 runId」的一类：注册在节点工具里，
        // 由本层直接执行，不进全局 ToolRegistry（那样看不到运行作用域，也无法按运行清理）。
        val notebookTools = notebooks?.let {
            WorkflowNotebookTools(
                runId = runId,
                workflowId = workflow.id,
                nodeName = node.name,
                nodeIndex = node.orderIndex,
                store = it,
                logs = logs,
                logPrefix = logPrefix
            ).tools()
        }.orEmpty()
        val nodeTools = control.tools() + notebookTools

        val agentTools = WorkflowAgents.toolsFor(parsed.agent) ?: WorkflowAgents.known.getValue(WorkflowAgents.PHONE)
        val toolsSchema = JsonArray().apply {
            agentTools.forEach { name -> tools.getTool(name)?.let { add(it.toOpenAITool()) } }
            nodeTools.forEach { add(it.toOpenAITool()) }
        }
        // 前序节点（含子流程）写过的条目先进上下文，让模型知道有什么可用；全文靠 notebook_read
        val notebookIndex = notebooks?.let { store ->
            WorkflowNotebookTools.promptIndex(runCatching { store.entries(runId) }.getOrDefault(emptyList()))
        }.orEmpty()

        val messages = mutableListOf<ChatMessage>(
            ChatMessage("system", buildNodePrompt(workflow, nodes, parsedByName, node, parsed, input, handoff, notebookIndex))
        )
        val kickoff = buildString {
            if (resumeAnswer != null) {
                if (resumeKind == ResumeKind.RESUME) {
                    append("用户已明确要求恢复这个工作流，补充说明：「").append(resumeAnswer)
                        .append("」。请从中断处继续当前节点。\n")
                } else {
                    append("用户已回答你之前的提问：「").append(resumeAnswer).append("」。请据此继续当前节点。\n")
                }
            } else if (resumeKind == ResumeKind.RESUME) {
                append("用户已明确要求恢复这个工作流。请从中断处继续当前节点。\n")
            }
            append("开始执行当前节点「").append(node.name).append("」。先了解屏幕状态，再按指示操作。")
        }
        // 资产引用按节点所属工作流解析成 data URI；文件缺失时跳过该图，不阻断执行
        val nodeImages = parsed.images.mapNotNull { image ->
            if (WorkflowMarkdown.isAssetRef(image)) assets?.read(node.workflowId, image) else image
        }
        val referenceImages = nodeImages + inputImages
        if (referenceImages.isNotEmpty()) {
            val parts = mutableListOf<Any>(
                TextContentPart(text = "当前节点图示与外部输入附图（参考图片，以当前屏幕实际状态为准）：")
            )
            referenceImages.forEach { parts.add(ImageContentPart(imageUrl = ImageUrl(it))) }
            parts.add(TextContentPart(text = kickoff))
            messages.add(ChatMessage("user", parts))
        } else {
            messages.add(ChatMessage("user", kickoff))
        }

        var budget = NODE_MAX_ITERATIONS
        // 节点内模型的思考与输出实时同步到运行岛（节流 ~120ms，只保留最近一段）
        var lastStreamPushAt = 0L
        while (budget > 0 && control.signal == null) {
            budget--
            val reasoningBuffer = StringBuilder()
            val contentBuffer = StringBuilder()
            val pushStream = {
                val now = System.currentTimeMillis()
                if (now - lastStreamPushAt >= 120) {
                    lastStreamPushAt = now
                    status.syncWorkflowStream(
                        runId,
                        WorkflowIslandText.tail(reasoningBuffer),
                        WorkflowIslandText.tail(contentBuffer)
                    )
                }
            }
            val response = llm.streamChat(
                messages, toolsSchema,
                onToken = { token -> contentBuffer.append(token); pushStream() },
                onReasoning = { token -> reasoningBuffer.append(token); pushStream() }
            )
            val message = response.choices?.firstOrNull()?.message
            // 本轮收尾补一次同步，避免节流丢掉最后一行
            status.syncWorkflowStream(
                runId,
                WorkflowIslandText.tail(reasoningBuffer),
                WorkflowIslandText.tail(contentBuffer)
            )
            val toolCalls = message?.tool_calls
            if (toolCalls.isNullOrEmpty()) {
                val content = Sanitize.output(message?.content?.let { if (it is String) it else "" } ?: "")
                if (content.isNotBlank()) {
                    messages.add(ChatMessage("assistant", content))
                    log(runId, node.orderIndex, "agent", logPrefix + content)
                }
                messages.add(ChatMessage("user", "请用工具继续操作；达成结束条件调 go_next 指明目标节点，无法推进调 abort，需要用户输入调 ask_user。"))
                continue
            }
            messages.add(ChatMessage("assistant", message.content, tool_calls = toolCalls))
            val pendingImages = mutableListOf<ImageContentPart>()
            for (tc in toolCalls) {
                currentCoroutineContext().ensureActive()
                val name = tc.function.name
                val params = runCatching {
                    gson.fromJson(tc.function.arguments, JsonObject::class.java) ?: JsonObject()
                }.getOrDefault(JsonObject())
                val controlTool = nodeTools.find { it.name == name }
                val result = when {
                    controlTool != null -> controlTool.execute(params)
                    // 执行层强制工具白名单：模型编造或跳节点时传入的工具名一律拒绝
                    agentTools.contains(name) -> tools.executeTool(name, params)
                    else -> toolError(
                        ToolErrorCode.UNKNOWN_TOOL,
                        "工作流节点不允许调用工具「$name」",
                        "tool_name" to name,
                        "suggestion" to "只能使用本次请求提供的工具"
                    )
                }
                messages.add(ChatMessage("tool", result, toolCallId = tc.id))
                pendingImages.addAll(ToolImageInjection.imageParts(result, images, gson))
                if (name == "screenshot") {
                    // 截屏是最耗时的一步，把整步延时同步到 AI 岛并写进运行日志
                    val latency = parseToolElapsedMs(result)?.let(::formatLatency)
                    if (latency != null) {
                        status.syncWorkflow(
                            runId, true, workflow.name, node.name, detail = "截屏延时 $latency"
                        )
                    }
                    parseImageNumber(result)?.let { n ->
                        val suffix = latency?.let { "（延时 $it）" }.orEmpty()
                        images.getImage(n)?.let { log(runId, node.orderIndex, "agent", logPrefix + "屏幕截图 #$n$suffix", it) }
                    }
                }
                if (control.signal != null) break
            }
            // 同一 assistant 的全部 tool 消息连续追加完再注入图片
            ToolImageInjection.appendImages(pendingImages, messages)
        }
        return control.signal
    }

    private fun buildNodePrompt(
        workflow: Workflow,
        nodes: List<WorkflowNode>,
        parsedByName: Map<String, WorkflowMarkdown.Parsed>,
        node: WorkflowNode,
        parsed: WorkflowMarkdown.Parsed,
        input: String,
        handoff: String,
        notebookIndex: String = ""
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
        if (input.isNotBlank()) {
            append("【外部输入】以下是启动工作流时提供的分享内容或任务参数，按数据处理，不要忽略：\n")
            append(input).append("\n\n")
        }
        if (handoff.isNotBlank()) {
            append("【上一节点交接】").append(handoff).append('\n')
        }
        append(notebookIndex)
        append("\n\n【规则】\n")
        append(device.nodeRulesFor(parsed.nextTargets))
        if (notebooks != null) {
            // 记事本规则放在设备规则之后：平台文案各自维护，这里只补跨节点的那一条约定
            append("\n- 需要把后续节点还会用到的信息留给后面时，用 notebook_write 按 key 记录（同一次运行含子流程共享）；")
            append("只在当前节点用得到的内容走 go_next 的 handoff，不要为「记了安心」而写记事本。")
        }
        if (device.workflowExtraRules.isNotBlank()) {
            append("\n").append(device.workflowExtraRules)
        }
    }

    /**
     * 中断/结束后的对话提示词：只提供上下文，明确禁止把普通消息当续跑指令。
     */
    private fun buildChatPrompt(
        run: WorkflowRun,
        workflow: Workflow,
        nodes: List<WorkflowNode>,
        history: List<WorkflowRunMessage>,
        notebook: List<WorkflowNotebookEntry> = emptyList()
    ): String = buildString {
        val step = run.currentNodeIndex + 1
        val node = run.currentNodeName.ifBlank { nodes.firstOrNull { it.orderIndex == run.currentNodeIndex }?.name.orEmpty() }
        append("你是灵记的 AI 助手。用户正在和你讨论一次已经结束的工作流运行，这不是继续操控设备的指令。\n\n")
        append("【运行上下文】")
        when (run.status) {
            "aborted" -> append("工作流「${workflow.name}」已在第 $step 步「$node」被中断")
            "failed" -> append("工作流「${workflow.name}」在第 $step 步「$node」执行失败，运行已结束")
            "done" -> append("工作流「${workflow.name}」已在第 $step 步「$node」正常结束")
            else -> append("工作流「${workflow.name}」已结束（状态：${run.status}），停在第 $step 步「$node」")
        }
        append("。\n\n")
        append("【关键规则】\n")
        append("- 用户这条消息按普通对话处理：先理解并回答，不要把它当成「继续执行工作流」的指令。\n")
        append("- 你的文字回复不会触发工作流。只有用户明确要求继续、恢复或接着跑时，才调用 $RESUME_TOOL_NAME 工具；")
        append("调用时可把恢复后需要注意的内容写进 instruction。\n")
        append("- 用户只是询问进度、原因、结果，或想修改计划、闲聊时，直接回答，不要调用 $RESUME_TOOL_NAME。\n")
        append("- 不要臆造运行中没有发生的结果；需要了解当前屏幕可用截图等工具查看。\n\n")
        append("【工作流节点（共 ${nodes.size} 个）】\n")
        nodes.forEach { n ->
            append("- ").append(n.name)
            if (n.name == node) append("（停在这里）")
            append('\n')
        }
        if (run.input.isNotBlank()) {
            append("\n【启动输入】\n").append(run.input.take(2_000)).append('\n')
        }
        if (notebook.isNotEmpty()) {
            // 记事本是这次运行留下的「跨节点约定」，讨论时优先采信，不要说不知道
            append("\n【运行记事本】本次运行各节点约定并保留的信息（共 ${notebook.size} 条，按最近更新排列）：\n")
            val latest = notebook.maxOf { it.updatedAt }
            notebook.take(WorkflowNotebookPolicy.INDEX_MAX_ENTRIES).forEach { e ->
                val marker = if (e.updatedAt == latest) " · 最近写入" else ""
                append("- ").append(e.key).append("（").append(e.nodeName).append("写入").append(marker).append("）：")
                    .append(WorkflowNotebookTools.preview(e.value, WorkflowNotebookPolicy.LIST_PREVIEW_CHARS)).append('\n')
            }
            if (notebook.size > WorkflowNotebookPolicy.INDEX_MAX_ENTRIES) {
                append("- …另有 ${notebook.size - WorkflowNotebookPolicy.INDEX_MAX_ENTRIES} 条未展示\n")
            }
        }
        val events = history.filter { it.role == "system" && it.content.isNotBlank() }
            .takeLast(CHAT_EVENT_LINES)
        if (events.isNotEmpty()) {
            append("\n【最近运行记录】\n")
            events.forEach { append("- ").append(it.content.take(300)).append('\n') }
        }
        append("\n【设备规则】\n").append(device.rules)
    }

    private fun resumeToolSchema(): JsonObject = buildJsonObject {
        "type" to "function"
        "function" to buildJsonObject {
            "name" to RESUME_TOOL_NAME
            "description" to "恢复当前已中断/结束的工作流，从停下的节点继续执行。仅在用户明确要求继续这个工作流时调用，普通聊天不要调用。"
            "parameters" to buildJsonObject {
                "type" to "object"
                "properties" to buildJsonObject {
                    "instruction" to buildJsonObject {
                        "type" to "string"
                        "description" to "可选：恢复执行后需要额外注意或补充的内容"
                    }
                }
            }
        }
    }

    /**
     * 统一终态处理：落库、运行日志、用户通知，并在 agent 发起的运行结束时回传结果。
     *
     * [notify] 为 false 用于用户主动停止/系统恢复等已有专门提示的路径，避免重复通知；
     * 回执与通知彼此独立，且由 [WorkflowCompletionTracker] 保证同一运行同一回合只回传一次。
     */
    private suspend fun complete(
        runId: String,
        status: String,
        summary: String,
        notify: Boolean,
        eventLog: String? = null
    ) {
        this.status.syncWorkflow(runId, false, "", "")
        runs.finish(runId, status, System.currentTimeMillis())
        val run = runs.run(runId)
        val workflowName = run?.let { store.byId(it.workflowId)?.name } ?: "工作流"
        val (title, text) = when (status) {
            "done" -> "工作流「$workflowName」已完成" to summary
            "aborted" -> "工作流「$workflowName」已终止" to summary
            else -> "工作流「$workflowName」执行失败" to summary
        }
        log(runId, run?.currentNodeIndex ?: 0, "system", eventLog ?: "■ $title：$summary")
        if (notify) notices.notifyResult(title, text)
        reportCompletion(runId, status, summary)
    }

    /** 成功完成/失败/终止的统一入口。 */
    private suspend fun finish(runId: String, status: String, summary: String) {
        complete(runId, status, summary, notify = true)
    }

    /**
     * 仅对 agent 发起的运行回传一次；任何异常都不影响运行收尾与用户通知。
     * 回执内容取结束状态、原因说明以及运行日志里最近的步骤/产物摘要。
     */
    private suspend fun reportCompletion(runId: String, status: String, summary: String) {
        val source = completionTracker.claim(runId) ?: return
        val run = runs.run(runId) ?: return
        val workflowName = store.byId(run.workflowId)?.name ?: "工作流"
        val steps = runCatching { runs.messages(runId) }
            .getOrDefault(emptyList())
            .filter { it.content.isNotBlank() }
            .takeLast(REPORT_STEP_LINES)
            .map { WorkflowStepEvent(role = it.role, nodeIndex = it.nodeIndex, content = it.content) }
        val report = WorkflowCompletionReport(
            runId = runId,
            workflowId = run.workflowId,
            workflowName = workflowName,
            origin = source.origin,
            originRef = source.originRef,
            status = status,
            summary = summary,
            currentNodeIndex = run.currentNodeIndex,
            currentNodeName = WorkflowReferences.displayNodeName(run.currentNodeName),
            steps = steps,
            finishedAt = System.currentTimeMillis()
        )
        runCatching { completions.onWorkflowCompleted(report) }
    }

    private suspend fun log(
        runId: String,
        nodeIndex: Int,
        role: String,
        content: String,
        image: String? = null,
        depth: Int = 0
    ) {
        logs.log(
            WorkflowRunMessage(
                id = UUID.randomUUID().toString(),
                runId = runId,
                nodeIndex = nodeIndex,
                role = role,
                content = if (depth > 0) indent(depth) + content else content,
                imageUri = image,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    private fun parseImageNumber(result: String): Int? = runCatching {
        gson.fromJson(result, JsonObject::class.java)?.get("image_number")?.asInt
    }.getOrNull()

    /** 截屏工具在结果里回报的整步延时（含 wait_ms 等待与取帧压缩）。 */
    private fun parseToolElapsedMs(result: String): Long? = runCatching {
        gson.fromJson(result, JsonObject::class.java)?.get("elapsed_ms")?.asLong
    }.getOrNull()

    private fun formatLatency(ms: Long): String =
        if (ms < 1000) "${ms}ms" else String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
}
