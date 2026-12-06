package com.lingji.agent.port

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
import com.lingji.agent.tool.Tool
import com.lingji.agent.workflow.WorkflowRunOrigin

/** 平台设备能力与提示词差异都收敛在这里；共享循环不感知 Android/Windows。 */
interface DeviceProfile {
    /** 写入工作流 #代理者，如「手机操作」「Windows 操作」。 */
    val agentName: String
    /** 提示词里的设备名，如「手机」「电脑」。 */
    val deviceLabel: String
    /** PERSONA 中「操控设备时」的不可逆动作提醒整行（含前导 "- "）。 */
    val personaLine: String
    /** 替代 PHONE_RULES 的整段设备规则。 */
    val rules: String
    /** 图示规则的宽度/查看方式差异。 */
    val visualRules: String
    /** 工作流节点的【规则】段落。 */
    val nodeRules: String
    /** 按当前节点实际可选跳转目标渲染规则段；默认原样返回 [nodeRules]。 */
    fun nodeRulesFor(nextTargets: List<String>): String = nodeRules
    /** 工作流清单段标题，默认按设备名生成。 */
    val workflowHeading: String get() = "已保存的${deviceLabel}操控工作流"
    /** 工作流节点规则后的平台补充；安卓为空以保持文案不变。 */
    val workflowExtraRules: String get() = ""

    /** null=就绪；否则返回用户可读错误（安卓：无障碍/屏幕共享）。 */
    suspend fun prepare(): String?
}

interface ToolProvider {
    fun getTool(name: String): Tool?
    fun schemas(): JsonArray
    suspend fun executeTool(name: String, params: JsonObject): String
}

interface WorkflowStore {
    suspend fun all(): List<Workflow>
    suspend fun byId(id: String): Workflow?
    suspend fun byName(name: String): Workflow?
    suspend fun nodes(workflowId: String): List<WorkflowNode>
    suspend fun nodeById(nodeId: String): WorkflowNode?
    suspend fun insert(workflow: Workflow)
    suspend fun update(id: String, name: String, description: String, updatedAt: Long)
    suspend fun delete(id: String)
    suspend fun insertNode(node: WorkflowNode)
    suspend fun updateNode(node: WorkflowNode)
    suspend fun deleteNodes(workflowId: String)
}

/**
 * 工作流图片资产（工作流 = 一个目录包）。共享层只认引用 `lingji://img/<assetId>.<ext>`，
 * 落盘细节由平台实现；失败时返回 null，调用方保留原 data URI 兜底。
 */
interface WorkflowAssetStore {
    /** 把 data URI 存为该工作流的资产，返回 lingji 引用；失败返回 null。 */
    suspend fun save(workflowId: String, dataUri: String): String?

    /** 读取引用对应的 data URI；文件缺失或非资产引用返回 null。 */
    suspend fun read(workflowId: String, ref: String): String?

    /** 删除该工作流的整个资产目录。 */
    suspend fun deleteWorkflow(workflowId: String)

    /** 删除单个资产文件（仅 lingji 引用生效）。 */
    suspend fun delete(workflowId: String, ref: String)
}

interface WorkflowRunStore {
    suspend fun run(id: String): WorkflowRun?
    suspend fun active(): List<WorkflowRun>
    suspend fun recent(limit: Int): List<WorkflowRun>
    suspend fun insert(run: WorkflowRun)
    suspend fun updateProgress(id: String, nodeIndex: Int, nodeName: String, handoff: String, status: String, at: Long)
    suspend fun setPaused(id: String, question: String, image: String?, at: Long)
    suspend fun updateVisitCount(id: String, count: Int, at: Long)
    suspend fun finish(id: String, status: String, at: Long)
    suspend fun insertMessage(message: WorkflowRunMessage)
    suspend fun messages(runId: String): List<WorkflowRunMessage>
}

/** 节点控制工具/执行器的运行日志出口。 */
interface RunLogSink {
    suspend fun log(message: WorkflowRunMessage)
}

/**
 * 工作流运行记事本（Notebook）存储端口。
 *
 * 条目以 (runId, key) 唯一定位，[put] 即 upsert；写入时机都在节点执行中，
 * 因此平台实现只需保证单运行内顺序写（执行器本来就是逐工具串行调用）。
 * 记事本随运行保留（执行页要展示），过期数据由 [prune] 统一清理。
 */
interface WorkflowNotebookStore {
    /** 本次运行的全部条目，按写入时间倒排（最近更新在前）。 */
    suspend fun entries(runId: String): List<WorkflowNotebookEntry>

    suspend fun entry(runId: String, key: String): WorkflowNotebookEntry?

    /** 按 (runId, key) 覆盖保存；已存在时保留 createdAt。 */
    suspend fun put(entry: WorkflowNotebookEntry)

    /**
     * 清理过期条目：只删除「运行已结束且久未更新（updatedAt 早于 [before]）」的条目，
     * 以及运行记录已被删除的孤立条目；正在运行/暂停中的运行一律保留。
     */
    suspend fun prune(before: Long)
}

/**
 * 执行 run_workflow 时的启动入口（平台转给 WorkflowRunner 适配器）。
 *
 * [origin] 区分 UI 手动启动与 agent 工具启动；agent 发起的运行结束后会通过
 * WorkflowCompletionSink 回传结果。[originRef] 是平台可选的定位信息（如会话 id）。
 */
interface WorkflowLauncher {
    suspend fun start(
        workflowId: String,
        input: String = "",
        inputImages: List<String> = emptyList(),
        announce: Boolean = true,
        origin: WorkflowRunOrigin = WorkflowRunOrigin.UI,
        originRef: String? = null
    ): String
}

/** 当前模型是否已配置（工作流启动前校验）。 */
interface SettingsSource {
    suspend fun isConfigured(): Boolean
}

/**
 * LLM 网关。实现方负责持有 AISettings、温度、思考开关与供应商差异；
 * 共享循环只关心消息与工具。
 */
interface AgentLlm {
    suspend fun hasAssistant(): Boolean

    /** 主模型思考开启且供应商要求回传历史 reasoning_content 时为 true。 */
    suspend fun keepReasoning(): Boolean

    /** 辅助模型是否同样需要回传 reasoning_content。 */
    suspend fun keepAssistantReasoning(): Boolean

    suspend fun supportsVision(): Boolean

    /** 主模型流式调用（带工具）。 */
    suspend fun streamChat(
        messages: List<ChatMessage>,
        tools: JsonArray,
        onToken: (String) -> Unit,
        onReasoning: (String) -> Unit
    ): ChatResponse

    /** 辅助模型非流式调用（子代理）。未配置辅助模型时抛异常。 */
    suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse

    /** 循环监督者：主模型做一次无工具、关闭思考的裁决。 */
    suspend fun review(messages: List<ChatMessage>): ChatResponse
}

interface RunStatusSink {
    fun syncWorkflow(runId: String, running: Boolean, taskName: String, nodeName: String, detail: String = "")
    fun syncWorkflowStream(runId: String, reasoningLine: String, outputLine: String)
}

interface NoticeSink {
    suspend fun notifyResult(title: String, text: String)
}

data class PromptHabit(
    val statement: String,
    val triggerJson: String,
    val score: Long
)

/** 系统提示词所需的记忆/工作流上下文；平台从各自存储读取。 */
interface PromptContext {
    val device: DeviceProfile
    /** 全部长期记忆条目（category → content）；哪些类别常驻提示词由 `MemoryResidency` 决定。 */
    suspend fun memories(): List<Pair<String, String>>
    suspend fun diaries(): List<Pair<String, String>>
    suspend fun habits(): List<PromptHabit>
    suspend fun workflows(): List<Pair<String, String>>
}

/** 共享层内部使用：一次 agent 运行的可注入依赖。 */
data class AgentDependencies(
    val llm: AgentLlm,
    val tools: ToolProvider,
    val prompts: PromptContext,
    val settings: SettingsSource,
    val images: ImageStore,
    val status: RunStatusSink,
    val notices: NoticeSink
)
