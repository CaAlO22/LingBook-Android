package com.lingji.agent.loop

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.ImageStore
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ContentPart
import com.lingji.agent.llm.ImageContentPart
import com.lingji.agent.llm.ImageUrl
import com.lingji.agent.llm.Sanitize
import com.lingji.agent.llm.TextContentPart
import com.lingji.agent.port.AgentLlm
import com.lingji.agent.port.PromptContext
import com.lingji.agent.port.ToolProvider
import com.lingji.agent.prompt.SystemPromptBuilder
import com.lingji.agent.search.WebCitations
import kotlinx.coroutines.CancellationException

/** 一次 agent 运行的行为开关：单笔记与首页两条链路的差异都收敛在这里。 */
data class AgentRunConfig(
    val scope: SystemPromptBuilder.Scope,
    val maxIterations: Int,
    val maxTotalIterations: Int,
    /** 单笔记没有 run_workflow，不得把工作流清单注入提示词。 */
    val includeWorkflowPrompt: Boolean = true,
    /** 带工具的那一轮里模型说的话是否作为中途发言回调（首页需要，单笔记不需要）。 */
    val emitInterimText: Boolean = false,
    /** 用户附图：写入图片存储并作为多模态用户消息；仅首页链路使用。 */
    val imageInput: Boolean = false,
    /** run_workflow 未显式传 input/image_numbers 时补上当前请求与附图（仅首页链路）。 */
    val injectWorkflowRequestContext: Boolean = false
)

/** UI 回调；与 Android 旧 AgentService/HomeAgentService 的参数一一对应。 */
class AgentCallbacks(
    val onToken: (String) -> Unit,
    val onReasoning: (String) -> Unit = {},
    val onToolCall: (toolName: String, args: String, result: String) -> Unit = { _, _, _ -> },
    val onComplete: (String) -> Unit = {},
    val onError: (String) -> Unit = {},
    val onAgentMessages: (List<ChatMessage>) -> Unit = {},
    val onInterimText: (String) -> Unit = {},
    val onAssessment: (decision: String, reason: String, extraSteps: Int) -> Unit = { _, _, _ -> },
    /**
     * 思考用时（毫秒）刷新：每个推理增量到达时、以及每个推理段闭合时各给一次。
     *
     * 值是本轮累计的实测时长（含仍在进行的那一段），所以流式途中、被打断时都能直接展示，
     * 不需要平台自己掐表。没开启思考的轮次一次都不会回调。
     */
    val onThinkingElapsed: (Long) -> Unit = {},
    /**
     * 回合收尾的可展示派生数据（思考用时 + 引用链接）。
     *
     * 在 [onComplete] / [onError] 之前回调，平台把它暂存起来再落库与渲染。
     */
    val onTurnSummary: (AgentTurnSummary) -> Unit = {}
)

/**
 * Agent function-calling 循环（跨端单一真源）。
 *
 * 行为由 [AgentRunConfig] 决定：首页全局链路（30/80 轮、中途发言、多模态输入、工作流上下文注入）
 * 与单笔记链路（20/60 轮、作用域工具、无工作流注入）共用同一实现，差异只在配置与传入的工具集。
 */
class AgentLoop(
    private val llm: AgentLlm,
    private val prompts: PromptContext,
    private val images: ImageStore,
    /** 思考用时的时钟；默认单调钟，单测注入假钟以得到确定时长。 */
    private val nanoClock: () -> Long = System::nanoTime
) {
    private val gson = Gson()

    suspend fun run(
        question: String,
        priorMessages: List<ChatMessage>,
        inputImages: List<String> = emptyList(),
        tools: ToolProvider,
        config: AgentRunConfig,
        callbacks: AgentCallbacks
    ) {
        // 本轮的思考计时与搜索引用都在这里记账，收尾时交给平台落库与展示。
        val trace = AgentTurnTrace(nanoClock)
        // 包住平台的两个流式回调：推理增量开段、正文增量收段，比等整条响应结束更准。
        val onToken: (String) -> Unit = { delta ->
            if (trace.noteAnswerDelta(delta) && trace.hasReasoning()) {
                callbacks.onThinkingElapsed(trace.elapsedMillis())
            }
            callbacks.onToken(delta)
        }
        val onReasoning: (String) -> Unit = { delta ->
            trace.noteReasoningDelta(delta)
            callbacks.onReasoning(delta)
            if (trace.hasReasoning()) callbacks.onThinkingElapsed(trace.elapsedMillis())
        }
        try {
            // 子代理可用时追加 subagent 工具
            val toolSchemas = tools.schemas()
            val hasAssistant = llm.hasAssistant()
            val keepReasoning = llm.keepReasoning()
            val schemas: JsonArray = if (hasAssistant) {
                JsonArray().apply {
                    addAll(toolSchemas)
                    add(SubagentTool.schema)
                }
            } else toolSchemas

            val imageNumbers = if (config.imageInput && inputImages.isNotEmpty()) {
                images.addImages(inputImages)
            } else emptyList()

            val supportsVision = config.imageInput && llm.supportsVision()
            // 工具附图（截图、笔记图片）只看模型本身有没有视觉：单笔记链路不开放用户附图，
            // 但工具返回的图片仍应正常注入；无视觉时走文字降级说明，不把 image part 发给不支持的通道。
            val toolVision = llm.supportsVision()

            val systemPrompt = SystemPromptBuilder.build(
                scope = config.scope,
                memories = prompts.memories(),
                assistantEnabled = hasAssistant,
                workflows = if (config.includeWorkflowPrompt) prompts.workflows() else emptyList(),
                diarySummaries = prompts.diaries(),
                activeHabits = prompts.habits(),
                device = prompts.device,
                includeWorkflowPrompt = config.includeWorkflowPrompt
            )

            val messages = mutableListOf<ChatMessage>(ChatMessage("system", systemPrompt))
            // 换模型或关闭思考后，剥掉历史里残留的 reasoning_content；
            // 工具图片只保留最新两张，用户图片不受影响。
            val history = ToolImageInjection.pruneHistoryToolImages(priorMessages)
            messages.addAll(history.map { msg ->
                if (keepReasoning || msg.reasoning_content == null) msg
                else msg.copy(reasoning_content = null)
            })
            // 构建用户消息：有图片且模型支持视觉时为多模态，否则纯文本
            if (config.imageInput && inputImages.isNotEmpty() && supportsVision) {
                val parts = mutableListOf<ContentPart>(TextContentPart(text = question))
                inputImages.forEach { uri ->
                    parts.add(ImageContentPart(imageUrl = ImageUrl(uri)))
                }
                messages.add(ChatMessage("user", parts))
            } else if (config.imageInput && inputImages.isNotEmpty() && !supportsVision) {
                val imageInfo = "编号 ${imageNumbers.first()}-${imageNumbers.last()}"
                messages.add(ChatMessage("user", "$question\n\n[附图片${inputImages.size}张，$imageInfo，当前模型不支持图片识别]"))
            } else {
                messages.add(ChatMessage("user", question))
            }

            var budget = config.maxIterations
            var total = 0
            var hasAssessed = false

            while (budget > 0) {
                total++
                val response = llm.streamChat(messages, schemas, onToken, onReasoning)
                // 这一轮的流已经吐完，不可能还在推理；把在途段闭合，避免把工具执行
                // 与网络等待的时间算进思考用时。
                if (trace.closeSegment() && trace.hasReasoning()) {
                    callbacks.onThinkingElapsed(trace.elapsedMillis())
                }
                val message = response.choices?.firstOrNull()?.message
                // 路径一（服务端联网）的引用随最后一个 chunk 一起到达，只在这里入账。
                // 工具循环的中间响应一般没有 annotations，空列表不改变账本。
                trace.noteModelCitations(WebCitations.fromAnnotations(message?.annotations))

                val toolCalls = message?.tool_calls
                if (toolCalls.isNullOrEmpty()) {
                    // 最终回答：content 已在流式过程中推送，这里只需收尾
                    val content = message?.content?.let { if (it is String) it else "" } ?: ""
                    val cleaned = Sanitize.output(content)
                    messages.add(
                        ChatMessage(
                            role = "assistant",
                            content = cleaned,
                            reasoning_content = if (keepReasoning) message?.reasoning_content else null
                        )
                    )
                    callbacks.onAgentMessages(messages.toList())
                    callbacks.onTurnSummary(trace.summary(cleaned))
                    callbacks.onComplete(cleaned)
                    return
                }

                messages.add(
                    ChatMessage(
                        role = "assistant",
                        content = message.content,
                        reasoning_content = if (keepReasoning) message.reasoning_content else null,
                        tool_calls = toolCalls
                    )
                )

                // 这一轮除了调工具还说了话：先把它作为一条可见发言留痕，再继续执行工具。
                if (config.emitInterimText) {
                    val interim = (message.content as? String)?.trim().orEmpty()
                    if (interim.isNotEmpty()) callbacks.onInterimText(interim)
                }

                val pendingImages = mutableListOf<ImageContentPart>()
                val skippedImageNumbers = mutableListOf<Int>()
                for (tc in toolCalls) {
                    val toolName = tc.function.name
                    val argsString = tc.function.arguments
                    val params = try {
                        gson.fromJson(argsString, JsonObject::class.java) ?: JsonObject()
                    } catch (e: Exception) {
                        JsonObject()
                    }
                    if (config.injectWorkflowRequestContext && toolName == "run_workflow") {
                        params.withWorkflowRequestContext(question, imageNumbers)
                    }
                    val result = if (toolName == SubagentTool.NAME && hasAssistant) {
                        val task = params.get("task")?.takeIf { it.isJsonPrimitive }?.asString
                        if (task.isNullOrBlank()) {
                            "Error: 缺少 task 参数"
                        } else {
                            SubagentTool.run(
                                task = task,
                                toolSchemas = toolSchemas,
                                executeTool = { name, args ->
                                    if (config.injectWorkflowRequestContext && name == "run_workflow") {
                                        args.withWorkflowRequestContext(question, imageNumbers)
                                    }
                                    tools.executeTool(name, args)
                                },
                                llm = llm
                            )
                        }
                    } else {
                        tools.executeTool(toolName, params)
                    }
                    // 引用来源在共享层就记下来：两端只需要落库与渲染，不必各自解析工具文本。
                    trace.noteToolResult(toolName, result)
                    callbacks.onToolCall(toolName, argsString, result)
                    messages.add(ChatMessage(role = "tool", content = result, toolCallId = tc.id))
                    if (toolVision) {
                        ToolImageInjection.imageParts(result, images, gson).let(pendingImages::addAll)
                    } else {
                        // 无视觉：不注入 image part，但把编号收集起来给出显式降级说明，绝不静默丢弃
                        ToolImageInjection.referencedImageNumbers(result, gson).let(skippedImageNumbers::addAll)
                    }
                }
                // 全部 tool 消息追加完再注入图片，避免打断 tool 消息序列
                ToolImageInjection.appendImages(pendingImages, messages)
                ToolImageInjection.appendUnsupportedNote(skippedImageNumbers, messages)
                budget--

                if (budget == 0 && !hasAssessed && total < config.maxTotalIterations) {
                    val assessment = AgentLoopAssessor.assess(messages, question, llm)
                    callbacks.onAssessment(
                        assessment.decision.name,
                        assessment.reason,
                        assessment.extraSteps
                    )
                    if (assessment.decision == AgentLoopAssessor.Decision.CONTINUE) {
                        budget = assessment.extraSteps.coerceAtMost(config.maxTotalIterations - total)
                    }
                    hasAssessed = true
                }
            }

            val fallback = "已达到最大工具调用次数限制，请尝试简化请求。"
            callbacks.onAgentMessages(messages.toList())
            callbacks.onToken(fallback)
            callbacks.onTurnSummary(trace.summary(fallback))
            callbacks.onComplete(fallback)
        } catch (e: CancellationException) {
            // 被打断：不落库，但把已实测到的思考用时闭合在这条抛出路径上，
            // 平台此刻手上的 onThinkingElapsed 就是最后一次刷新值，继续显示是准的。
            throw e
        } catch (e: Exception) {
            callbacks.onTurnSummary(trace.summary(null))
            callbacks.onError(e.message ?: "Agent 执行失败")
        }
    }
}

/** 运行工作流时补上当前请求与附图，避免分享内容在接力时丢失。 */
fun JsonObject.withWorkflowRequestContext(question: String, imageNumbers: List<Int>): JsonObject {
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
