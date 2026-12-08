package com.lingji.app.data.agent

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.ImageStore
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ChatResponse
import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowNode
import com.lingji.agent.model.WorkflowNotebookEntry
import com.lingji.agent.model.WorkflowRun
import com.lingji.agent.model.WorkflowRunMessage
import com.lingji.agent.port.AgentLlm
import com.lingji.agent.port.DeviceProfile
import com.lingji.agent.port.NoticeSink
import com.lingji.agent.port.PromptContext
import com.lingji.agent.port.PromptHabit
import com.lingji.agent.port.RunLogSink
import com.lingji.agent.port.RunStatusSink
import com.lingji.agent.port.SettingsSource
import com.lingji.agent.port.ToolProvider
import com.lingji.agent.port.WorkflowNotebookStore
import com.lingji.agent.port.WorkflowRunStore
import com.lingji.agent.port.WorkflowStore
import com.lingji.agent.workflow.WorkflowCompletionReport
import com.lingji.agent.workflow.WorkflowCompletionSink
import com.lingji.agent.workflow.WorkflowRunOrigin
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.dao.WorkflowNotebookDao
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity
import com.lingji.app.data.db.entities.WorkflowNotebookEntryEntity
import com.lingji.app.data.db.entities.WorkflowRunEntity
import com.lingji.app.data.db.entities.WorkflowRunMessageEntity
import com.lingji.app.data.phone.CaptureAvailabilityPolicy
import com.lingji.app.data.phone.CaptureNoticeRelay
import com.lingji.app.data.remote.LLMService
import com.lingji.app.data.reminder.NoticeScheduler
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.dream.HabitPolicy
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.ThinkingLevel
import com.lingji.app.domain.model.toAISettings
import com.lingji.app.domain.provider.ProviderRegistry
import com.lingji.app.domain.tool.ScopedToolRegistry
import com.lingji.app.domain.tool.ToolRegistry
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 安卓侧对共享 agent 内核（com.lingji.agent）的端口实现。
 *
 * 共享层只依赖接口；这里把 Room、ToolRegistry、LLMService、通知/运行岛/会话图片
 * 等平台能力适配进去，避免在共享代码里出现任何 Android 依赖。
 */

// ───────────────────────── 数据模型映射 ─────────────────────────

internal fun AgentWorkflowEntity.toModel() = Workflow(
    id = id,
    name = name,
    description = description,
    createdAt = createdAt,
    updatedAt = updatedAt
)

internal fun WorkflowNodeEntity.toModel() = WorkflowNode(
    id = id,
    workflowId = workflowId,
    orderIndex = orderIndex,
    name = name,
    markdown = markdown,
    createdAt = createdAt,
    updatedAt = updatedAt
)

internal fun WorkflowNode.toEntity() = WorkflowNodeEntity(
    id = id,
    workflowId = workflowId,
    orderIndex = orderIndex,
    name = name,
    markdown = markdown,
    createdAt = createdAt,
    updatedAt = updatedAt
)

internal fun WorkflowRunEntity.toModel() = WorkflowRun(
    id = id,
    workflowId = workflowId,
    currentNodeIndex = currentNodeIndex,
    currentNodeName = currentNodeName,
    status = status,
    handoff = handoff,
    pendingQuestion = pendingQuestion,
    pendingImage = pendingImage,
    input = input,
    inputImagesJson = inputImagesJson,
    visitCount = visitCount,
    createdAt = createdAt,
    updatedAt = updatedAt
)

internal fun WorkflowRun.toEntity() = WorkflowRunEntity(
    id = id,
    workflowId = workflowId,
    currentNodeIndex = currentNodeIndex,
    currentNodeName = currentNodeName,
    status = status,
    handoff = handoff,
    pendingQuestion = pendingQuestion,
    pendingImage = pendingImage,
    input = input,
    inputImagesJson = inputImagesJson,
    visitCount = visitCount,
    createdAt = createdAt,
    updatedAt = updatedAt
)

internal fun WorkflowRunMessageEntity.toModel() = WorkflowRunMessage(
    id = id,
    runId = runId,
    nodeIndex = nodeIndex,
    role = role,
    content = content,
    imageUri = imageUri,
    timestamp = timestamp
)

// ───────────────────────── 存储 / 日志 / 状态 ─────────────────────────

class RoomWorkflowStore(private val dao: WorkflowDao) : WorkflowStore {
    override suspend fun all(): List<Workflow> = dao.getAllOnce().map { it.toModel() }

    override suspend fun byId(id: String): Workflow? = dao.getByIdOnce(id)?.toModel()

    override suspend fun byName(name: String): Workflow? = dao.getByNameOnce(name)?.toModel()

    override suspend fun nodes(workflowId: String): List<WorkflowNode> =
        dao.getNodesOnce(workflowId).map { it.toModel() }

    override suspend fun nodeById(nodeId: String): WorkflowNode? =
        dao.getNodeByIdOnce(nodeId)?.toModel()

    override suspend fun insert(workflow: Workflow) = dao.insert(
        AgentWorkflowEntity(
            id = workflow.id,
            name = workflow.name,
            description = workflow.description,
            createdAt = workflow.createdAt,
            updatedAt = workflow.updatedAt
        )
    )

    override suspend fun update(id: String, name: String, description: String, updatedAt: Long) =
        dao.update(id, name, description, updatedAt)

    override suspend fun delete(id: String) = dao.deleteById(id)

    override suspend fun insertNode(node: WorkflowNode) = dao.insertNode(node.toEntity())

    override suspend fun updateNode(node: WorkflowNode) =
        dao.updateNode(node.id, node.name, node.orderIndex, node.markdown, node.updatedAt)

    override suspend fun deleteNodes(workflowId: String) = dao.deleteNodesByWorkflow(workflowId)
}

class RoomWorkflowRunStore(private val dao: WorkflowRunDao) : WorkflowRunStore {
    override suspend fun run(id: String): WorkflowRun? = dao.getByIdOnce(id)?.toModel()

    override suspend fun active(): List<WorkflowRun> = dao.getActiveOnce().map { it.toModel() }

    override suspend fun recent(limit: Int): List<WorkflowRun> =
        dao.getRecentOnce(limit).map { it.toModel() }

    override suspend fun insert(run: WorkflowRun) = dao.insert(run.toEntity())

    override suspend fun updateProgress(
        id: String,
        nodeIndex: Int,
        nodeName: String,
        handoff: String,
        status: String,
        at: Long
    ) = dao.updateProgress(id, nodeIndex, nodeName, handoff, status, at)

    override suspend fun setPaused(id: String, question: String, image: String?, at: Long) =
        dao.setPaused(id, question, image, at)

    override suspend fun updateVisitCount(id: String, count: Int, at: Long) =
        dao.updateVisitCount(id, count, at)

    override suspend fun finish(id: String, status: String, at: Long) = dao.finish(id, status, at)

    override suspend fun insertMessage(message: WorkflowRunMessage) = dao.insertMessage(
        WorkflowRunMessageEntity(
            id = message.id,
            runId = message.runId,
            nodeIndex = message.nodeIndex,
            role = message.role,
            content = message.content,
            imageUri = message.imageUri,
            timestamp = message.timestamp
        )
    )

    override suspend fun messages(runId: String): List<WorkflowRunMessage> =
        dao.getMessagesOnce(runId).map { it.toModel() }
}

/**
 * 运行记事本落 Room：主键 (runId, entryKey)，覆盖写保留首次 createdAt。
 *
 * 清理交给 DAO 的 prune：只删终态且超期的条目与孤立条目，正在运行/暂停的不动。
 */
class RoomWorkflowNotebookStore(private val dao: WorkflowNotebookDao) : WorkflowNotebookStore {

    override suspend fun entries(runId: String): List<WorkflowNotebookEntry> =
        dao.entriesForRun(runId).map { it.toModel() }

    override suspend fun entry(runId: String, key: String): WorkflowNotebookEntry? =
        dao.find(runId, key)?.toModel()

    override suspend fun put(entry: WorkflowNotebookEntry) {
        val createdAt = dao.find(entry.runId, entry.key)?.createdAt ?: entry.createdAt
        dao.insert(
            WorkflowNotebookEntryEntity(
                runId = entry.runId,
                entryKey = entry.key,
                value = entry.value,
                workflowId = entry.workflowId,
                nodeName = entry.nodeName,
                createdAt = createdAt,
                updatedAt = entry.updatedAt
            )
        )
    }

    override suspend fun prune(before: Long) = dao.prune(before)

    private fun WorkflowNotebookEntryEntity.toModel() = WorkflowNotebookEntry(
        runId = runId,
        workflowId = workflowId,
        key = entryKey,
        value = value,
        nodeName = nodeName,
        createdAt = createdAt,
        updatedAt = updatedAt
    )
}

/** 节点/执行器日志写入 workflow_run_messages。 */
class AndroidRunLogSink(private val dao: WorkflowRunDao) : RunLogSink {
    override suspend fun log(message: WorkflowRunMessage) {
        dao.insertMessage(
            WorkflowRunMessageEntity(
                id = message.id.ifBlank { UUID.randomUUID().toString() },
                runId = message.runId,
                nodeIndex = message.nodeIndex,
                role = message.role,
                content = message.content,
                imageUri = message.imageUri,
                timestamp = message.timestamp
            )
        )
    }
}

class AndroidRunStatusSink(private val store: AgentRunStatusStore) : RunStatusSink {
    override fun syncWorkflow(runId: String, running: Boolean, taskName: String, nodeName: String, detail: String) =
        store.syncWorkflow(runId, running, taskName, nodeName, detail)

    override fun syncWorkflowStream(runId: String, reasoningLine: String, outputLine: String) =
        store.syncWorkflowStream(runId, reasoningLine, outputLine)
}

class AndroidNoticeSink(private val scheduler: NoticeScheduler) : NoticeSink {
    override suspend fun notifyResult(title: String, text: String) = scheduler.notifyResult(title, text)
}

/**
 * 首页 agent 运行所在会话。run_workflow 工具在执行时通过协程上下文带回会话 id，
 * 工作流结束时据此把回执写回发起它的那次对话（而不是当前碰巧打开的会话）。
 */
class AgentConversation(val conversationId: String) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AgentConversation>
}

/**
 * 工作流结束回执写入发起方对话。
 *
 * 共享层只对 agent 发起的运行调用；这里再校验 origin 与 originRef，
 * 会话已被删除或缺少定位信息时安全跳过，不影响运行收尾。
 * 使用 context_only 角色落库：只进入下一轮 agent 上下文，不渲染成用户可见气泡。
 */
class AndroidWorkflowCompletionSink(
    private val homeChatDao: HomeChatDao,
    /** 回执成功落库后通知进程内队列，由会话页在空闲时自动触发汇报。 */
    private val onReportReady: (WorkflowReportEvent) -> Unit = {}
) : WorkflowCompletionSink {

    override suspend fun onWorkflowCompleted(report: WorkflowCompletionReport) {
        if (report.origin != WorkflowRunOrigin.AGENT) return
        val conversationId = report.originRef?.takeIf { it.isNotBlank() } ?: return
        val conversation = runCatching { homeChatDao.getConversationById(conversationId) }
            .getOrNull() ?: return
        val now = System.currentTimeMillis()
        val receiptId = UUID.randomUUID().toString()
        // leaf 为空时不能直接写成新根：那会把整段历史变成兄弟分支，界面与导出只剩回执之后的内容。
        val parentId = conversation.active_leaf_id
            ?: runCatching { homeChatDao.getLastMessageId(conversationId) }.getOrNull()
        val inserted = runCatching {
            homeChatDao.insertMessageAndAdvanceLeaf(
                HomeMessageEntity(
                    id = receiptId,
                    conversation_id = conversationId,
                    role = WorkflowCompletionReport.CONTEXT_ONLY_ROLE,
                    content = report.toAgentMessage(),
                    tool_calls_json = null,
                    timestamp = now,
                    updatedAt = now,
                    parent_id = parentId
                )
            )
        }.isSuccess
        if (inserted) {
            onReportReady(
                WorkflowReportEvent(
                    conversationId = conversationId,
                    runId = report.runId,
                    receiptId = receiptId,
                    status = report.status
                )
            )
        }
    }
}

class AndroidSettingsSource(
    private val settingsRepository: SettingsRepository,
    private val fixedSettings: AISettings? = null
) : SettingsSource {
    override suspend fun isConfigured(): Boolean {
        val settings = fixedSettings ?: settingsRepository.getSettingsOnce()
        return settings.apiKey.isNotBlank() && settings.baseUrl.isNotBlank() && settings.modelName.isNotBlank()
    }
}

// ───────────────────────── 工具 ─────────────────────────

class AndroidToolProvider(
    private val registry: ToolRegistry,
    private val scoped: ScopedToolRegistry? = null
) : ToolProvider {

    override fun getTool(name: String): com.lingji.agent.tool.Tool? = registry.getTool(name)

    override fun schemas(): JsonArray = scoped?.toOpenAITools() ?: registry.toOpenAITools()

    /**
     * 这里是 agent / 子代理 / 工作流节点工具执行的共同入口，所以设备操作状态在此登记。
     * 非设备类工具（笔记、记忆、检索、wait、mcp__）由 [DeviceOperationTracker] 直接忽略，
     * 不会把普通问答写成「正在操作手机」。
     */
    override suspend fun executeTool(name: String, params: JsonObject): String {
        DeviceOperationTracker.begin(name)
        val result = try {
            scoped?.executeTool(name, params) ?: registry.executeTool(name, params)
        } finally {
            DeviceOperationTracker.end(name)
        }
        // 读屏被关掉/取消/系统收回时，把这句话挂到**紧接着的一次**工具结果上带回对话：
        // 共享的 AgentLoop 没有中途插话的口子，而这里才是 agent、子代理、工作流节点
        // 共用的唯一入口。只挂在采集类工具上会漏——模型可能已经改用别的工具继续操作手机。
        return CaptureAvailabilityPolicy.decorateToolResult(result, CaptureNoticeRelay.drain())
    }
}

// ───────────────────────── LLM ─────────────────────────

class AndroidAgentLlm(
    private val llmService: LLMService,
    private val settingsRepository: SettingsRepository,
    private val fixedSettings: AISettings? = null
) : AgentLlm {

    private suspend fun current(): AISettings = fixedSettings ?: settingsRepository.getSettingsOnce()

    override suspend fun hasAssistant(): Boolean = current().assistantModel != null

    override suspend fun keepReasoning(): Boolean {
        val settings = current()
        return ProviderRegistry.requiresReasoningHistory(settings.provider, settings.thinkingLevel)
    }

    override suspend fun keepAssistantReasoning(): Boolean {
        val assistant = current().assistantModel ?: return false
        return ProviderRegistry.requiresReasoningHistory(assistant.provider, assistant.thinkingLevel)
    }

    override suspend fun supportsVision(): Boolean {
        val settings = current()
        return ProviderRegistry.supportsVision(settings.provider, settings.modelName)
    }

    override suspend fun streamChat(
        messages: List<ChatMessage>,
        tools: JsonArray,
        onToken: (String) -> Unit,
        onReasoning: (String) -> Unit
    ): ChatResponse = llmService.streamChatWithTools(messages, tools, current(), onToken, onReasoning)

    override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse {
        val settings = current()
        val assistant = settings.assistantModel ?: error("未配置辅助模型")
        return llmService.chatWithTools(messages, tools, assistant.toAISettings(settings.agentTemperature))
    }

    override suspend fun review(messages: List<ChatMessage>): ChatResponse =
        llmService.chatWithTools(
            messages,
            JsonArray(),
            current().copy(thinkingLevel = ThinkingLevel.OFF)
        )
}

// ───────────────────────── 提示词上下文 ─────────────────────────

class AndroidPromptContext(
    private val agentMemoryDao: AgentMemoryDao,
    private val diaryDao: DiaryDao,
    private val habitDao: HabitDao,
    private val workflowDao: WorkflowDao,
    override val device: DeviceProfile
) : PromptContext {

    override suspend fun memories(): List<Pair<String, String>> =
        agentMemoryDao.getAllOnce().map { it.category to it.content }

    override suspend fun diaries(): List<Pair<String, String>> =
        diaryDao.getRecent(3)
            .filter { it.summary.isNotBlank() }
            .map { it.date to it.summary }

    override suspend fun habits(): List<PromptHabit> =
        habitDao.getActiveTop(HabitPolicy.ACTIVE_TOP_K)
            .map { PromptHabit(it.statement, it.triggerJson, it.score.toLong()) }

    override suspend fun workflows(): List<Pair<String, String>> =
        workflowDao.getAllOnce().map { it.name to it.description }
}

/**
 * 手机设备档案：提示词中的手机措辞与「盲跑前先要屏幕共享」检查。
 * 单笔记链路不会执行工作流，传入默认 prepare（恒 null）即可。
 */
class AndroidPhoneProfile(
    private val prepareCheck: suspend () -> String? = { null }
) : DeviceProfile {

    override val agentName: String = AGENT_NAME
    override val deviceLabel: String = "手机"
    override val personaLine: String =
        "- 操控手机时：涉及付款、发送消息、删除数据等不可逆动作，执行前必须向用户确认；截屏内容会发给 AI 模型，隐私界面先征得同意。"
    override val rules: String = PHONE_RULES
    override val visualRules: String = VISUAL_RULES
    override val nodeRules: String = NODE_RULES

    override fun nodeRulesFor(nextTargets: List<String>): String =
        NODE_RULES.replace("（由节点解析结果给出）", "（${nextTargets.joinToString(" / ")}）")

    override suspend fun prepare(): String? = prepareCheck()

    companion object {
        const val AGENT_NAME = "手机操作"

        private const val PHONE_RULES = """【手机操控】
- 手机操作前需要先开启屏幕共享：工具返回 SCREEN_CAPTURE_DISABLED 时可能已弹授权窗，错误串里会写明「已向用户弹出」还是「未弹窗」——已弹出就等用户允许后再重试，未弹出（用户刚取消过、本轮已问过）就不要连着调用催弹窗，先跟用户确认。
- 返回 SCREEN_CAPTURE_CLOSED 说明用户已在「设置 → 助理能力 → 读屏」里关掉读屏：不会弹授权窗，重试也没用，只能请用户重新打开；在此之前不要调用任何需要画面的工具。
- 工具结果带 screen_capture_notice 时，屏幕采集刚刚被关掉（关开关／取消授权／系统收回），之前看到的画面全部作废：不得声称看到了屏幕，也不要指望应用自动再弹授权；把这句话转告用户并按其建议处理。
- 返回 SCREEN_CAPTURE_INTERRUPTED 说明用户已经点了「开始捕获」，但系统在共享开始后立刻把它停了（interrupt_reason 给的是具体原因）：请用户再点一次弹窗里的「开始捕获」，不要连续重试消耗弹窗，也不要凭记忆盲操作。
- 默认直接 click 点击；怀疑坐标没点中，或点击后页面明显不是预期页面时，先用 pre_click 确认或微调坐标，再 click。
- 点击、滑动、返回都可能触发界面切换或加载：需要确认跳转结果时，截图必须带 wait_ms=1000~2000 延时，等界面稳定后再看。
- 若截图仍是旧画面，加大 wait_ms 重拍，直到确认画面确实变化或稳定；确认画面未变化之前不要补点同一位置。
- 应用启动、页面加载、提交表单优先等待，不要连续空点；每次操作后用 get_screen / screenshot 核对结果。
- 游戏、画布等没有控件树的界面，先用 screenshot 定位，再用 swipe 的坐标模式滑动；需要慢速拖动时加大 duration_ms。"""

        private const val VISUAL_RULES = """【图示】需要图示复杂内容（图表、流程、结构、对比）时，可在回复中输出 ```html 围栏块，前端会渲染为内联可交互图示。
- 内容必须完全自包含：内联 CSS/JS，禁止引用任何外部资源；唯一例外是 chart.js，可写 https://cdn.jsdelivr.net/npm/chart.js@4/dist/chart.umd.js，应用会本地供给。
- 图示简洁清晰、适合手机宽度查看；几句话能说清的内容不要用它。"""

        /** 工作流节点【规则】段，与旧 WorkflowRunner.buildNodePrompt 逐字一致。 */
        private val NODE_RULES = """
- 节点指示是经验提示，不是脚本：每步以当前屏幕实际状态为准，先 get_screen（控件树不够用时 screenshot）再操作。
- 涉及付款、发送消息、删除数据等不可逆动作，必须先 ask_user 征得用户同意。
- 达成当前节点的结束条件后调用 go_next，node 必须取自本节点「下个节点名称」（由节点解析结果给出），handoff 写清屏幕状态与目标节点需知事实；「结束」表示完成工作流。未达成条件禁止跳转。
- 同一动作失败两次就换策略；仍无望则 abort 说明原因，不要空转。
- 需要用户决策或信息时 ask_user（可附截图编号），流程会暂停等待回答。
- 点击、滑动、返回可能触发界面切换或加载：需要确认跳转结果时，截图必须带 wait_ms=1000~2000 延时；仍是旧画面就加大 wait_ms 重拍，确认画面确实未变化前不要补点同一位置。
- 页面加载/应用启动用 wait 等待，不要连续空点。
- 游戏、画布等没有控件树的界面，先用 screenshot 定位，再用 swipe 的坐标模式滑动；需要慢速拖动时加大 duration_ms。""".trimIndent()
    }
}
