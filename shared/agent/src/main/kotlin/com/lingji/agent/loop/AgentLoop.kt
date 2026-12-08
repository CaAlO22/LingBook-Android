package com.lingji.agent.loop

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.conversation.ChatContextPolicy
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
     * 在 [onComplete] / [onInterrupted] / [onError] 之前回调，平台把它暂存起来再落库与渲染。
     * 被打断的回合同样会回调一次：半截回答落库时要带上实测思考用时与已经攒到的引用。
     */
    val onTurnSummary: (AgentTurnSummary) -> Unit = {},
    /**
     * 回合被打断（用户停止、网络断开、异常抛出）时交出已经流出来的那半截回答。
     *
     * 只在 [onError] 之前、或 `CancellationException` 传下去之前调用一次，平台据此把半截内容
     * 连同 [com.lingji.agent.conversation.ChatInterruption] 的标记落库，界面保留气泡、
     * 下一轮上下文带上它。
     *
     * 声明成 suspend 是必须的：取消路径上调用方的协程已经是 cancelled 状态，
     * 用 `scope.launch` 兜底写库会在第一次挂起就被丢弃，半截内容照样消失。
     * 平台在实现里自己套 `NonCancellable`，写完才返回。默认空实现＝不落库（笔记问答链路）。
     */
    val onInterrupted: suspend (AgentInterruption) -> Unit = {}
)

/**
 * 一次被打断的回合：模型已经说出来、但没写完的话。
 *
 * @param partial 本轮已流出并经 [Sanitize.output] 净化的正文，可能为空（一个字都没吐就断了）
 * @param reason 中断归因：用户停止、或异常消息，用于写进标记让模型和用户都知道为什么断
 */
data class AgentInterruption(
    val partial: String,
    val reason: String,
    /**
     * 被打断时正在执行、还没返回的工具名；没有在途工具调用时为 null。
     *
     * 平台的工具行只在工具**返回之后**才产生，所以断在工具调用途中的回合既没有半截正文、
     * 也没有中间行——用户看到的就是「我发了消息，agent 一句话都没有」。这类回合必须落一条
     * 中断标记，否则运行岛明明已经点亮过（run_workflow 就是先点灯再返回），却什么都不留痕。
     */
    val pendingTool: String? = null
) {
    /**
     * 这条被打断的回合值不值得落库。
     *
     * @param intermediateRows 本轮已经产生的可见中间行（工具调用、中途发言）条数
     * @return 半截正文和中间行都没有、也没有在途工具时返回 false：那时界面上本来就没东西，
     *   写一条只有标记的空回答只会把「没配好 key」这类失败伪装成「模型答了一半」
     */
    fun worthPersisting(intermediateRows: Int): Boolean =
        partial.isNotBlank() || intermediateRows > 0 || pendingTool != null
}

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
        // 正在流出的这一条回答：每次 streamChat 前清空，被打断时它就是那「半截」。
        // 记在共享层而不是平台的流式行里，是因为平台的流式行会在停止按钮按下的那一刻被抹掉，
        // 中途发言与工具轮结束时也会被清空——只有这里能稳定拿到「断掉那一刻已经吐出来的正文」。
        val answerText = StringBuilder()
        // 包住平台的两个流式回调：推理增量开段、正文增量收段，比等整条响应结束更准。
        val onToken: (String) -> Unit = { delta ->
            answerText.append(delta)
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
        // 正在执行、还没返回的工具名：断在工具调用途中时平台据此决定要不要留一条中断标记。
        var pendingTool: String? = null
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
            // 连续同角色合并：主动会话里几条主动消息连着落在路径上，直接发会被上游 400 拒掉。
            messages.addAll(
                ChatContextPolicy.mergeConsecutiveRoles(
                    history.map { msg ->
                        if (keepReasoning || msg.reasoning_content == null) msg
                        else msg.copy(reasoning_content = null)
                    }
                )
            )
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
                // 新一轮 = 新的一条助手消息：上一轮哪怕说过话也已经另作处理（最终回答/中途发言），
                // 半截正文只描述「正在流的这一条」。
                answerText.setLength(0)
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
                // 这段话已经作为中途发言留痕，不能再算成「正在写的回答」，
                // 否则紧接着执行工具时被打断会把同一句话落成两条（note + 半截 assistant）。
                answerText.setLength(0)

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
                    pendingTool = toolName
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
                    pendingTool = null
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
            // 被打断：把已经流出来的那半截交给平台落库，等写完再抛。
            // 抛出去之后调用方的协程就死了，没有任何地方能再替这段内容兜底。
            emitInterruption(answerText, trace, callbacks, e.message ?: "已停止生成", pendingTool)
            throw e
        } catch (e: Exception) {
            val reason = e.message ?: "Agent 执行失败"
            emitInterruption(answerText, trace, callbacks, reason, pendingTool)
            callbacks.onError(reason)
        }
    }

    /**
     * 中断收尾：把本轮实测思考用时和半截正文交给平台，落库动作在平台侧完成。
     *
     * 顺序固定为先 [AgentCallbacks.onTurnSummary] 再 [AgentCallbacks.onInterrupted]，
     * 平台落这条半截时就能带上思考用时与已经攒到的引用，和完整回答同一种写法。
     */
    private suspend fun emitInterruption(
        answerText: StringBuilder,
        trace: AgentTurnTrace,
        callbacks: AgentCallbacks,
        reason: String,
        pendingTool: String? = null
    ) {
        val partial = Sanitize.output(answerText.toString())
        // 没有半截正文时沿用 summary(null)，与改动前「异常收尾」的引用口径一致。
        callbacks.onTurnSummary(trace.summary(partial.ifBlank { null }))
        try {
            callbacks.onInterrupted(
                AgentInterruption(partial = partial, reason = reason, pendingTool = pendingTool)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 平台落库失败不该改变本轮的归因与异常走向，错误提示仍由 onComplete / onError 负责。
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
