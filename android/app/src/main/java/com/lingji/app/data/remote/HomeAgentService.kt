package com.lingji.app.data.remote

import com.lingji.agent.loop.AgentCallbacks
import com.lingji.agent.loop.AgentInterruption
import com.lingji.agent.loop.AgentLoop
import com.lingji.agent.loop.AgentRunConfig
import com.lingji.agent.loop.AgentTurnSummary
import com.lingji.app.data.agent.AndroidAgentLlm
import com.lingji.app.data.agent.AndroidPhoneProfile
import com.lingji.app.data.agent.AndroidPromptContext
import com.lingji.app.data.agent.AndroidToolProvider
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.remote.models.ChatMessage
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.tool.ToolRegistry
import com.lingji.app.domain.tool.image.ConversationImageStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 首页全局 Agent：装配共享 [AgentLoop]（30/80 轮、全量工具、多模态输入、中途发言、
 * 工作流请求上下文注入）。循环逻辑与单笔记链路共用同一实现。
 */
@Singleton
class HomeAgentService @Inject constructor(
    private val toolRegistry: ToolRegistry,
    private val llmService: LLMService,
    private val settingsRepository: SettingsRepository,
    private val conversationImageStore: ConversationImageStore,
    private val agentMemoryDao: AgentMemoryDao,
    private val diaryDao: DiaryDao,
    private val habitDao: HabitDao,
    private val workflowDao: WorkflowDao
) {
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
        onAssessment: (decision: String, reason: String, extraSteps: Int) -> Unit = { _, _, _ -> },
        /**
         * 思考用时刷新（毫秒）：每个推理增量到达时、以及推理段闭合时各给一次，
         * 值是本轮累计实测时长，所以流式途中和被打断时都能直接显示。
         */
        onThinkingElapsed: (Long) -> Unit = {},
        /** 回合收尾的派生数据（思考用时 + 引用链接），在 onComplete / onInterrupted / onError 之前回调。 */
        onTurnSummary: (AgentTurnSummary) -> Unit = {},
        /** 被打断时交出已流出的半截正文，由 ViewModel 落库保留（见 shared AgentCallbacks.onInterrupted）。 */
        onInterrupted: suspend (AgentInterruption) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val settings = settingsRepository.getSettingsOnce()
        val prompts = AndroidPromptContext(
            agentMemoryDao, diaryDao, habitDao, workflowDao, AndroidPhoneProfile()
        )
        AgentLoop(
            llm = AndroidAgentLlm(llmService, settingsRepository, fixedSettings = settings),
            prompts = prompts,
            images = conversationImageStore
        ).run(
            question = question,
            priorMessages = priorMessages,
            inputImages = images,
            tools = AndroidToolProvider(toolRegistry),
            config = AgentRunConfig(
                scope = com.lingji.agent.prompt.SystemPromptBuilder.Scope.GLOBAL,
                maxIterations = MAX_ITERATIONS,
                maxTotalIterations = MAX_TOTAL_ITERATIONS,
                emitInterimText = true,
                imageInput = true,
                injectWorkflowRequestContext = true
            ),
            callbacks = AgentCallbacks(
                onToken = onToken,
                onReasoning = onReasoning,
                onToolCall = onToolCall,
                onComplete = onComplete,
                onError = onError,
                onAgentMessages = onAgentMessages,
                onInterimText = onInterimText,
                onAssessment = onAssessment,
                onThinkingElapsed = onThinkingElapsed,
                onTurnSummary = onTurnSummary,
                onInterrupted = onInterrupted
            )
        )
    }

    companion object {
        // 首页 Agent 常接手机操控等长链路任务，轮数给足，避免中途被截断
        private const val MAX_ITERATIONS = 30
        private const val MAX_TOTAL_ITERATIONS = 80
    }
}
