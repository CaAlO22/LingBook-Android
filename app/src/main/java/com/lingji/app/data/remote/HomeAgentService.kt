package com.lingji.app.data.remote

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.remote.models.ChatMessage
import com.lingji.app.data.remote.models.ChatResponse
import com.lingji.app.data.remote.models.ContentPart
import com.lingji.app.data.remote.models.ImageContentPart
import com.lingji.app.data.remote.models.ImageUrl
import com.lingji.app.data.remote.models.TextContentPart
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.agent.SystemPromptBuilder
import com.lingji.app.domain.dream.HabitPolicy
import com.lingji.app.domain.provider.ProviderRegistry
import com.lingji.app.domain.tool.ToolRegistry
import com.lingji.app.domain.tool.agent.SubagentTool
import com.lingji.app.domain.tool.memory.MemoryTools
import com.lingji.app.domain.tool.image.ConversationImageStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HomeAgentService @Inject constructor(
    private val toolRegistry: ToolRegistry,
    private val llmService: LLMService,
    private val settingsRepository: SettingsRepository,
    private val conversationImageStore: ConversationImageStore,
    private val agentMemoryDao: AgentMemoryDao,
    private val diaryDao: DiaryDao,
    private val habitDao: HabitDao,
    private val workflowDao: com.lingji.app.data.db.dao.WorkflowDao
) {
    private val gson = Gson()

    suspend fun runHomeAgentLoop(
        question: String,
        priorMessages: List<ChatMessage>,
        images: List<String> = emptyList(),
        onToken: (String) -> Unit,
        onReasoning: (String) -> Unit = {},
        onToolCall: (toolName: String, args: String, result: String) -> Unit = { _, _, _ -> },
        onComplete: (String) -> Unit = {},
        onError: (String) -> Unit = {},
        onAgentMessages: (List<ChatMessage>) -> Unit = {},
        /**
         * 回合中途的助手发言：带工具调用的那一轮里模型说的话。
         * 这些内容原本只留在流式行里，收尾时被清空，用户就再也看不到了。
         */
        onInterimText: (String) -> Unit = {},
        onAssessment: (decision: String, reason: String, extraSteps: Int) -> Unit = { _, _, _ -> }
    ) = withContext(Dispatchers.IO) {
        try {
            val settings = settingsRepository.getSettingsOnce()
            // 子代理可用时追加 subagent 工具；子代理自身持有除 subagent 外的全部工具
            val allTools = toolRegistry.toOpenAITools()
            val assistant = settings.assistantModel
            val tools = if (assistant != null) {
                JsonArray().apply {
                    addAll(allTools)
                    add(SubagentTool.schema)
                }
            } else allTools

            val imageNumbers = if (images.isNotEmpty()) {
                conversationImageStore.addImages(images)
            } else emptyList()

            val supportsVision = ProviderRegistry.supportsVision(settings.provider, settings.modelName)

            // 思考模式下，MiMo 等推理模型要求多轮工具调用完整回传历史 reasoning_content
            val keepReasoning = ProviderRegistry.requiresReasoningHistory(settings.provider, settings.thinkingLevel)
            val systemPrompt = SystemPromptBuilder.build(
                scope = SystemPromptBuilder.Scope.GLOBAL,
                profile = agentMemoryDao.getByCategoryOnce(MemoryTools.PROFILE_CATEGORY),
                assistantEnabled = assistant != null,
                workflows = workflowDao.getAllOnce().map { it.name to it.description },
                diarySummaries = diaryDao.getRecent(3)
                    .filter { it.summary.isNotBlank() }
                    .map { it.date to it.summary },
                activeHabits = habitDao.getActiveTop(HabitPolicy.ACTIVE_TOP_K)
            )

            val messages = mutableListOf(ChatMessage("system", systemPrompt))
            // 换模型或关闭思考后，剥掉历史里残留的 reasoning_content，
            // 避免把它发给不认识该字段的接口；需要时（MiMo + 思考开启）则原样保留。
            // 信息岛：历史上下文中的工具图片只保留最新两张，其余用占位文本替换；用户图片不受影响。
            val history = ToolImageInjection.pruneHistoryToolImages(priorMessages)
            messages.addAll(history.map { msg ->
                if (keepReasoning || msg.reasoning_content == null) msg
                else msg.copy(reasoning_content = null)
            })
            // 构建用户消息：有图片时为多模态，无图片时为纯文本
            if (images.isNotEmpty() && supportsVision) {
                val parts = mutableListOf<ContentPart>(TextContentPart(text = question))
                images.forEach { uri ->
                    parts.add(ImageContentPart(imageUrl = ImageUrl(uri)))
                }
                messages.add(ChatMessage("user", parts))
            } else if (images.isNotEmpty() && !supportsVision) {
                val imageInfo = "编号 ${imageNumbers.first()}-${imageNumbers.last()}"
                messages.add(ChatMessage("user", "$question\n\n[附图片${images.size}张，$imageInfo，当前模型不支持图片识别]"))
            } else {
                messages.add(ChatMessage("user", question))
            }

            var budget = MAX_ITERATIONS
            var total = 0
            var hasAssessed = false

            while (budget > 0) {
                total++
                // 流式调用：onToken / onReasoning 在调用过程中逐 token 推送
                val response: ChatResponse = llmService.streamChatWithTools(
                    messages, tools, settings, onToken, onReasoning
                )
                val message = response.choices?.firstOrNull()?.message

                val toolCalls = message?.tool_calls
                if (toolCalls == null || toolCalls.isEmpty()) {
                    // 最终回答：content 已在流式过程中推送，这里只需收尾
                    val content = message?.content?.let { if (it is String) it else "" } ?: ""
                    val cleaned = LLMService.sanitizeOutput(content)
                    messages.add(ChatMessage(
                        role = "assistant",
                        content = cleaned,
                        reasoning_content = if (keepReasoning) message?.reasoning_content else null
                    ))
                    onAgentMessages(messages.toList())
                    onComplete(cleaned)
                    return@withContext
                }

                // 思考模式下按需完整回传历史 reasoning_content（见 ProviderRegistry.requiresReasoningHistory）
                messages.add(ChatMessage(
                    role = "assistant",
                    content = message.content,
                    reasoning_content = if (keepReasoning) message.reasoning_content else null,
                    tool_calls = toolCalls
                ))

                // 这一轮除了调工具还说了话：先把它作为一条可见发言留痕，再继续执行工具。
                val interim = (message.content as? String)?.trim().orEmpty()
                if (interim.isNotEmpty()) onInterimText(interim)

                val pendingImages = mutableListOf<com.lingji.app.data.remote.models.ImageContentPart>()
                for (tc in toolCalls) {
                    val toolName = tc.function.name
                    val argsString = tc.function.arguments
                    val params = try {
                        gson.fromJson(argsString, JsonObject::class.java) ?: JsonObject()
                    } catch (e: Exception) {
                        JsonObject()
                    }
                    if (toolName == "run_workflow") {
                        params.withWorkflowRequestContext(question, imageNumbers)
                    }
                    val result = if (toolName == SubagentTool.NAME && assistant != null) {
                        val task = params.get("task")?.takeIf { it.isJsonPrimitive }?.asString
                        if (task.isNullOrBlank()) {
                            "Error: 缺少 task 参数"
                        } else {
                            SubagentTool.run(
                                task = task,
                                toolSchemas = allTools,
                                executeTool = { name, args ->
                                    if (name == "run_workflow") {
                                        args.withWorkflowRequestContext(question, imageNumbers)
                                    }
                                    toolRegistry.executeTool(name, args)
                                },
                                llmService = llmService,
                                assistant = assistant,
                                parentSettings = settings
                            )
                        }
                    } else {
                        toolRegistry.executeTool(toolName, params)
                    }
                    onToolCall(toolName, argsString, result)
                    messages.add(ChatMessage(
                        role = "tool",
                        content = result,
                        toolCallId = tc.id
                    ))
                    ToolImageInjection.imageParts(result, conversationImageStore, gson).let(pendingImages::addAll)
                }
                // 全部 tool 消息追加完再注入图片，避免打断 tool 消息序列
                ToolImageInjection.appendImages(pendingImages, messages)
                budget--

                if (budget == 0 && !hasAssessed && total < MAX_TOTAL_ITERATIONS) {
                    val assessment = AgentLoopAssessor.assess(messages, question, llmService, settings)
                    onAssessment(
                        assessment.decision.name,
                        assessment.reason,
                        assessment.extraSteps
                    )
                    if (assessment.decision == AgentLoopAssessor.Decision.CONTINUE) {
                        budget = assessment.extraSteps.coerceAtMost(MAX_TOTAL_ITERATIONS - total)
                    }
                    hasAssessed = true
                }
            }

            val fallback = "已达到最大工具调用次数限制，请尝试简化请求。"
            onAgentMessages(messages.toList())
            onToken(fallback)
            onComplete(fallback)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(e.message ?: "Agent 执行失败")
        }
    }

    companion object {
        // 首页 Agent 常接手机操控等长链路任务，轮数给足，避免中途被截断
        private const val MAX_ITERATIONS = 30
        private const val MAX_TOTAL_ITERATIONS = 80
    }
}

/** 首页 Agent 启动工作流时，把当前请求与附图作为默认输入，避免分享内容在接力时丢失。 */
internal fun JsonObject.withWorkflowRequestContext(question: String, imageNumbers: List<Int>): JsonObject {
    val existingInput = get("input")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString
    if (existingInput.isNullOrBlank()) {
        addProperty("input", question.take(MAX_WORKFLOW_CONTEXT_CHARS))
    }
    val existingImages = runCatching { getAsJsonArray("image_numbers") }.getOrNull()
    if ((existingImages == null || existingImages.size() == 0) && imageNumbers.isNotEmpty()) {
        val numbers = JsonArray().apply { imageNumbers.take(MAX_WORKFLOW_CONTEXT_IMAGES).forEach { add(it) } }
        add("image_numbers", numbers)
    }
    return this
}

private const val MAX_WORKFLOW_CONTEXT_CHARS = 20_000
private const val MAX_WORKFLOW_CONTEXT_IMAGES = 9
