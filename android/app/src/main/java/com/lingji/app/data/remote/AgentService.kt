package com.lingji.app.data.remote

import com.lingji.agent.loop.AgentCallbacks
import com.lingji.agent.loop.AgentLoop
import com.lingji.agent.loop.AgentRunConfig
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
import com.lingji.app.domain.tool.ScopedToolRegistry
import com.lingji.app.domain.tool.ToolRegistry
import com.lingji.app.domain.tool.image.ConversationImageStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 单笔记 Agent：装配共享 [AgentLoop]（20/60 轮、笔记作用域工具）。
 *
 * 工作流属于设备操控能力，单笔记作用域没有 run_workflow 工具，
 * 因此 includeWorkflowPrompt=false，不把工作流清单注入提示词。
 */
@Singleton
class AgentService @Inject constructor(
    private val toolRegistry: ToolRegistry,
    private val llmService: LLMService,
    private val settingsRepository: SettingsRepository,
    private val agentMemoryDao: AgentMemoryDao,
    private val diaryDao: DiaryDao,
    private val habitDao: HabitDao,
    private val conversationImageStore: ConversationImageStore,
    private val workflowDao: WorkflowDao
) {
    suspend fun runAgentLoop(
        subjectId: String,
        question: String,
        priorMessages: List<ChatMessage>,
        onToken: (String) -> Unit,
        onReasoning: (String) -> Unit = {},
        onToolCall: (toolName: String, args: String, result: String) -> Unit = { _, _, _ -> },
        onComplete: (String) -> Unit = {},
        onError: (String) -> Unit = {},
        onAgentMessages: (List<ChatMessage>) -> Unit = {},
        onAssessment: (decision: String, reason: String, extraSteps: Int) -> Unit = { _, _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val settings = settingsRepository.getSettingsOnce()
        val scopedRegistry = ScopedToolRegistry(
            toolRegistry, subjectId, ScopedToolRegistry.SINGLE_NOTE_TOOLS
        )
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
            tools = AndroidToolProvider(toolRegistry, scopedRegistry),
            config = AgentRunConfig(
                scope = com.lingji.agent.prompt.SystemPromptBuilder.Scope.SINGLE_NOTE,
                maxIterations = MAX_ITERATIONS,
                maxTotalIterations = MAX_TOTAL_ITERATIONS,
                includeWorkflowPrompt = false
            ),
            callbacks = AgentCallbacks(
                onToken = onToken,
                onReasoning = onReasoning,
                onToolCall = onToolCall,
                onComplete = onComplete,
                onError = onError,
                onAgentMessages = onAgentMessages,
                onAssessment = onAssessment
            )
        )
    }

    companion object {
        // 手机操控等长链路任务单步信息量小，轮数给足，避免任务做到一半被截断
        private const val MAX_ITERATIONS = 20
        private const val MAX_TOTAL_ITERATIONS = 60
    }
}
