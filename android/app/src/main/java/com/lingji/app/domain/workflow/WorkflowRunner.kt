package com.lingji.app.domain.workflow

import android.content.Context
import com.lingji.agent.port.SettingsSource
import com.lingji.app.data.agent.AndroidAgentLlm
import com.lingji.app.data.agent.AndroidNoticeSink
import com.lingji.app.data.agent.AndroidPhoneProfile
import com.lingji.app.data.agent.AndroidRunLogSink
import com.lingji.app.data.agent.AndroidRunStatusSink
import com.lingji.app.data.agent.AndroidToolProvider
import com.lingji.app.data.agent.RoomWorkflowRunStore
import com.lingji.app.data.agent.RoomWorkflowStore
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.phone.AccessibilitySelfHealer
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.remote.LLMService
import com.lingji.app.data.reminder.NoticeScheduler
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.tool.ToolRegistry
import com.lingji.app.domain.tool.image.ConversationImageStore
import com.lingji.app.data.agent.AgentRunStatusStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharedFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 安卓工作流入口：装配平台端口后委托共享 [com.lingji.agent.workflow.WorkflowRunner]。
 *
 * 执行、跳转、暂停恢复等逻辑都在共享层；这里只保留安卓专属准备
 * （无障碍自愈 + 屏幕共享授权）与注入的 API 形状，UI/ViewModel 无需改动。
 */
@Singleton
class WorkflowRunner @Inject constructor(
    llmService: LLMService,
    settingsRepository: SettingsRepository,
    toolRegistry: ToolRegistry,
    workflowDao: WorkflowDao,
    runDao: WorkflowRunDao,
    noticeScheduler: NoticeScheduler,
    agentRunStatusStore: AgentRunStatusStore,
    imageStore: ConversationImageStore,
    screenCaptureManager: ScreenCaptureManager,
    @ApplicationContext context: Context
) {
    private val shared = com.lingji.agent.workflow.WorkflowRunner(
        llm = AndroidAgentLlm(llmService, settingsRepository),
        settings = object : SettingsSource {
            override suspend fun isConfigured(): Boolean {
                val settings = settingsRepository.getSettingsOnce()
                return settings.apiKey.isNotBlank() &&
                    settings.baseUrl.isNotBlank() &&
                    settings.modelName.isNotBlank()
            }
        },
        tools = AndroidToolProvider(toolRegistry),
        store = RoomWorkflowStore(workflowDao),
        runs = RoomWorkflowRunStore(runDao),
        logs = AndroidRunLogSink(runDao),
        notices = AndroidNoticeSink(noticeScheduler),
        status = AndroidRunStatusSink(agentRunStatusStore),
        images = imageStore,
        device = AndroidPhoneProfile {
            // 信息岛：系统强停清空无障碍开关后，工作流启动前自动写回
            AccessibilitySelfHealer.ensureEnabled(context)
            // 手机操作前先要屏幕共享权限——未授权时弹窗等待，避免无画面反馈盲跑
            if (!screenCaptureManager.isCapturing && !screenCaptureManager.awaitConsent()) {
                "手机操控前需要先开启屏幕共享，请在弹窗中允许后重试"
            } else {
                null
            }
        }
    )

    /** Agent 启动工作流后用于导航到执行页；手动列表启动不重复发事件。 */
    val runStarted: SharedFlow<String> = shared.runStarted

    suspend fun start(
        workflowId: String,
        input: String = "",
        inputImages: List<String> = emptyList(),
        announce: Boolean = true
    ): String = shared.start(workflowId, input, inputImages, announce)

    suspend fun resume(runId: String, answer: String): Boolean = shared.resume(runId, answer)

    fun isRunning(runId: String): Boolean = shared.isRunning(runId)

    suspend fun resumeConversation(runId: String, text: String): Boolean =
        shared.resumeConversation(runId, text)

    suspend fun cancelAll() = shared.cancelAll()

    suspend fun cancel(runId: String) = shared.cancel(runId)

    suspend fun recoverStaleRuns() = shared.recoverStaleRuns()
}
