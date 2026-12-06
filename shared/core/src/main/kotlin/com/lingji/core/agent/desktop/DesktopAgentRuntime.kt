package com.lingji.core.agent.desktop

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.ImageStore
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ChatResponse
import com.lingji.agent.loop.AgentCallbacks
import com.lingji.agent.loop.AgentLoop
import com.lingji.agent.loop.AgentRunConfig
import com.lingji.agent.port.AgentLlm
import com.lingji.agent.port.DeviceProfile
import com.lingji.agent.port.NoticeSink
import com.lingji.agent.port.PromptContext
import com.lingji.agent.port.PromptHabit
import com.lingji.agent.port.RunStatusSink
import com.lingji.agent.port.ToolProvider
import com.lingji.agent.prompt.SystemPromptBuilder
import com.lingji.agent.search.DeepSeekWebSearch
import com.lingji.agent.search.WebSearchMode
import com.lingji.agent.search.WebSearchTool
import com.lingji.agent.tool.Tool
import com.lingji.agent.tool.toOpenAITools
import com.lingji.core.agent.windows.WindowsExecutor
import com.lingji.core.agent.windows.WindowsTools
import com.lingji.core.llm.DeepSeekSearchGateway
import com.lingji.core.llm.LLMService
import com.lingji.core.model.AISettings
import com.lingji.core.model.ModelConfig
import com.lingji.core.model.ThinkingLevel
import com.lingji.core.model.toAISettings
import com.lingji.core.provider.ProviderRegistry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Windows 设备档案：提示词骨架直接来自共享 SystemPromptBuilder，
 * 这里只提供桌面措辞与 UIA/Robot 的执行差异。
 */
class WindowsDeviceProfile : DeviceProfile {

    override val agentName: String = "Windows 操作"
    override val deviceLabel: String = "电脑"
    override val personaLine: String =
        "- 操控电脑时：涉及付款、发送消息、删除数据等不可逆动作，执行前必须向用户确认；截屏内容会发给 AI 模型，隐私界面先征得同意。"
    override val rules: String = WINDOWS_RULES
    override val visualRules: String = VISUAL_RULES
    override val nodeRules: String = NODE_RULES

    override suspend fun prepare(): String? =
        if (System.getProperty("os.name").orEmpty().lowercase().contains("windows")) null
        else "当前平台不是 Windows，电脑操控工具不可用"

    companion object {
        private const val WINDOWS_RULES = """【电脑操控】
- 先 get_screen 读前台窗口的 UIA 控件树，再 click(编号) / type_text 操作；UIA 读不到的界面（Compose 画布、游戏、部分自绘界面）改用 screenshot。
- 默认直接 click 点击；怀疑坐标没点中，或点击后页面明显不是预期页面时，先用 pre_click 确认或微调坐标，再 click。
- 点击、滑动、返回都可能触发界面切换或加载：需要确认跳转结果时，截图必须带 wait_ms=1000~2000 延时，等界面稳定后再看。
- 若截图仍是旧画面，加大 wait_ms 重拍，直到确认画面确实变化或稳定；确认画面未变化之前不要补点同一位置。
- 打开网页优先用 open_app 传 URL；浏览器页面文本进入 UIA 树可能需要一点加载时间，读不到就先截图确认。
- 应用启动、页面加载、提交表单优先等待，不要连续空点；每次操作后用 get_screen / screenshot 核对结果。"""

        private const val VISUAL_RULES = """【图示】需要图示复杂内容（图表、流程、结构、对比）时，可在回复中输出 ```html 围栏块，前端会渲染为内联可交互图示。
- 内容必须完全自包含：内联 CSS/JS，禁止引用任何外部资源；唯一例外是 chart.js，可写 https://cdn.jsdelivr.net/npm/chart.js@4/dist/chart.umd.js，应用会本地供给。
- 图示简洁清晰、适合桌面窗口宽度查看；几句话能说清的内容不要用它。"""

        private val NODE_RULES = """
- 节点指示是经验提示，不是脚本：每步以前台窗口实际状态为准，先 get_screen（控件树不够用时 screenshot）再操作。
- 涉及付款、发送消息、删除数据等不可逆动作，必须先 ask_user 征得用户同意。
- 达成当前节点的结束条件后调用 go_next，node 必须取自本节点「下个节点名称」（由节点解析结果给出），handoff 写清屏幕状态与目标节点需知事实；「结束」表示完成工作流。未达成条件禁止跳转。
- 同一动作失败两次就换策略；仍无望则 abort 说明原因，不要空转。
- 需要用户决策或信息时 ask_user（可附截图编号），流程会暂停等待回答。
- 点击、滑动、返回可能触发界面切换或加载：需要确认跳转结果时，截图必须带 wait_ms=1000~2000 延时；仍是旧画面就加大 wait_ms 重拍，确认画面确实未变化前不要补点同一位置。
- 页面加载/应用启动用 wait 等待，不要连续空点。
- 游戏、画布等没有控件树的界面，先用 screenshot 定位，再用 swipe 的坐标模式滑动；需要慢速拖动时加大 duration_ms。""".trimIndent()
    }
}

/** 桌面当前没有记忆/日记/习惯/工作流存储：提示词只带设备规则与用户档案占位。 */
class DesktopPromptContext(override val device: DeviceProfile) : PromptContext {
    override suspend fun memories(): List<Pair<String, String>> = emptyList()
    override suspend fun diaries(): List<Pair<String, String>> = emptyList()
    override suspend fun habits(): List<PromptHabit> = emptyList()
    override suspend fun workflows(): List<Pair<String, String>> = emptyList()
}

/** 桌面 LLM 适配：直接复用 core LLMService 的 tools 调用。 */
class DesktopAgentLlm(
    private val llmService: LLMService,
    private val settings: AISettings
) : AgentLlm {

    override suspend fun hasAssistant(): Boolean = settings.assistantModel != null

    override suspend fun keepReasoning(): Boolean =
        ProviderRegistry.requiresReasoningHistory(settings.provider, settings.thinkingLevel)

    override suspend fun keepAssistantReasoning(): Boolean {
        val assistant: ModelConfig = settings.assistantModel ?: return false
        return ProviderRegistry.requiresReasoningHistory(assistant.provider, assistant.thinkingLevel)
    }

    override suspend fun supportsVision(): Boolean =
        ProviderRegistry.supportsVision(settings.provider, settings.modelName)

    override suspend fun streamChat(
        messages: List<ChatMessage>,
        tools: JsonArray,
        onToken: (String) -> Unit,
        onReasoning: (String) -> Unit
    ): ChatResponse = llmService.streamChatWithTools(messages, tools, settings, onToken, onReasoning)

    override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse {
        val assistant = settings.assistantModel ?: error("未配置辅助模型")
        return llmService.chatWithTools(messages, tools, assistant.toAISettings(settings.agentTemperature))
    }

    override suspend fun review(messages: List<ChatMessage>): ChatResponse =
        llmService.chatWithTools(messages, JsonArray(), settings.copy(thinkingLevel = ThinkingLevel.OFF))
}

/** 简单工具表：按 name 分发，schemas() 供 function-calling 声明。 */
class SimpleToolRegistry(private val tools: List<Tool>) : ToolProvider {
    private val byName = tools.associateBy { it.name }

    override fun getTool(name: String): Tool? = byName[name]

    override fun schemas(): JsonArray = tools.toOpenAITools()

    override suspend fun executeTool(name: String, params: JsonObject): String {
        val tool = byName[name] ?: return """Error: {"code":"UNKNOWN_TOOL","message":"未知工具：$name"}"""
        return tool.execute(params)
    }
}

class NoopStatusSink : RunStatusSink {
    override fun syncWorkflow(runId: String, running: Boolean, taskName: String, nodeName: String, detail: String) = Unit
    override fun syncWorkflowStream(runId: String, reasoningLine: String, outputLine: String) = Unit
}

class NoopNoticeSink : NoticeSink {
    override suspend fun notifyResult(title: String, text: String) = Unit
}

/** 单次桌面 agent 运行的结果与工具轨迹（供自动化取证写入日志）。 */
data class DesktopRunResult(
    val finalText: String,
    val toolCalls: List<Triple<String, String, String>>,
    val error: String?
)

/**
 * 桌面 agent 运行入口：Windows 工具 + 笔记工具 + 共享 AgentLoop。
 * 不注入工作流清单（M-C 桌面尚未注册 workflow 工具）。
 */
class DesktopAgentRunner(
    private val settings: AISettings,
    private val notes: DesktopNoteStore,
    private val llmService: LLMService = LLMService(),
    private val executor: WindowsExecutor = WindowsExecutor(),
    private val imageStore: ImageStore = InMemoryImageStore()
) {

    fun tools(): ToolProvider =
        SimpleToolRegistry(WindowsTools.create(executor, imageStore, settings) + DesktopNoteTools.create(notes, imageStore) + searchTools())

    /**
     * 搜索路径二的 `web_search` 工具（与安卓端同一个共享实现）。
     *
     * 两种情况不注册：开关关着；或当前模型本身就能走 DeepSeek 服务端原生搜索——
     * 原生搜索不按次计费，再挂一个按次收费的工具有害无益（安卓侧由
     * `DeepSeekWebSearch.applyTo` 在请求体里剔除，桌面这里注册时就省掉）。
     * 开关状态与 Key 都取自 [AISettings]，由桌面设置层合并进来。
     */
    private fun searchTools(): List<Tool> {
        if (!settings.webSearchEnabled) return emptyList()
        if (DeepSeekWebSearch.resolveMode(
                settings.provider.name,
                settings.modelName,
                enabled = true
            ) == WebSearchMode.DEEPSEEK_NATIVE
        ) return emptyList()
        val gateway = DeepSeekSearchGateway()
        return listOf(
            WebSearchTool(gateway = gateway, apiKeyProvider = {
                DeepSeekWebSearch.resolveSearchApiKey(settings.webSearchApiKey, settings.apiKey)
            })
        )
    }

    suspend fun runConversation(
        question: String,
        history: List<ChatMessage>,
        inputImages: List<String>,
        callbacks: AgentCallbacks,
        prompts: PromptContext = DesktopPromptContext(WindowsDeviceProfile()),
        extraTools: List<Tool> = emptyList(),
        authorize: suspend (Tool, JsonObject) -> Boolean = { _, _ -> true },
        includeWorkflows: Boolean = false,
    ) {
        val registered = WindowsTools.create(executor, imageStore, settings) +
            DesktopNoteTools.create(notes, imageStore) +
            // 调用方自己塞了同名工具时以调用方为准，避免注册出两个 web_search。
            searchTools().filter { tool -> extraTools.none { it.name == tool.name } } +
            extraTools
        val guarded = registered.map { tool ->
            object : Tool by tool {
                override suspend fun execute(params: JsonObject): String {
                    currentCoroutineContext().ensureActive()
                    return if (authorize(tool, params)) {
                        currentCoroutineContext().ensureActive()
                        tool.execute(params)
                    } else "Error: 用户未授权本次工具调用，请停止该操作。"
                }
            }
        }
        AgentLoop(DesktopAgentLlm(llmService, settings), prompts, imageStore).run(
            question = question,
            priorMessages = history,
            inputImages = inputImages,
            tools = SimpleToolRegistry(guarded),
            config = AgentRunConfig(
                scope = SystemPromptBuilder.Scope.GLOBAL,
                maxIterations = 30,
                maxTotalIterations = 80,
                includeWorkflowPrompt = includeWorkflows,
                emitInterimText = true,
                imageInput = true,
                injectWorkflowRequestContext = includeWorkflows,
            ),
            callbacks = callbacks,
        )
    }

    suspend fun run(
        question: String,
        maxIterations: Int = 12,
        onToken: (String) -> Unit = {},
        onReasoning: (String) -> Unit = {},
        onToolCall: (name: String, args: String, result: String) -> Unit = { _, _, _ -> }
    ): DesktopRunResult {
        var error: String? = null
        var finalText = ""
        val loop = AgentLoop(DesktopAgentLlm(llmService, settings), DesktopPromptContext(WindowsDeviceProfile()), imageStore)
        var toolCalls = emptyList<Triple<String, String, String>>()
        val config = AgentRunConfig(
            scope = SystemPromptBuilder.Scope.GLOBAL,
            maxIterations = maxIterations,
            maxTotalIterations = maxIterations,
            includeWorkflowPrompt = false,
            emitInterimText = false,
            imageInput = false,
            injectWorkflowRequestContext = false
        )
        val loggingCallbacks = AgentCallbacks(
            onToken = onToken,
            onReasoning = onReasoning,
            onToolCall = { name, args, result ->
                toolCalls = toolCalls + Triple(name, args, result)
                onToolCall(name, args, result)
            },
            onComplete = { finalText = it },
            onError = { error = it }
        )
        loop.run(
            question = question,
            priorMessages = emptyList(),
            inputImages = emptyList(),
            tools = tools(),
            config = config,
            callbacks = loggingCallbacks
        )
        // AgentLoop 通过 onComplete 交付最终文本；这里用 token 累积兜底
        return DesktopRunResult(finalText, toolCalls, error)
    }
}
