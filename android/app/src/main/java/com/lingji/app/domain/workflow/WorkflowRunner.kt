package com.lingji.app.domain.workflow

import android.content.Context
import com.lingji.agent.port.SettingsSource
import com.lingji.agent.workflow.WorkflowRunOrigin
import com.lingji.app.data.agent.AgentConversation
import com.lingji.app.data.agent.AndroidAgentLlm
import com.lingji.app.data.agent.AndroidNoticeSink
import com.lingji.app.data.agent.AndroidPhoneProfile
import com.lingji.app.data.agent.AndroidRunLogSink
import com.lingji.app.data.agent.AndroidRunStatusSink
import com.lingji.app.data.agent.AndroidToolProvider
import com.lingji.app.data.agent.AndroidWorkflowCompletionSink
import com.lingji.app.data.agent.RoomWorkflowNotebookStore
import com.lingji.app.data.agent.RoomWorkflowRunStore
import com.lingji.app.data.agent.RoomWorkflowStore
import com.lingji.app.data.agent.WorkflowReportNotifier
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.dao.WorkflowNotebookDao
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.phone.AccessibilitySelfHealer
import com.lingji.app.data.phone.CaptureUnavailable
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.remote.LLMService
import com.lingji.app.data.reminder.NoticeScheduler
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.tool.ToolRegistry
import com.lingji.app.domain.tool.image.ConversationImageStore
import com.lingji.app.data.agent.AgentRunStatusStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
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
    notebookDao: WorkflowNotebookDao,
    homeChatDao: HomeChatDao,
    noticeScheduler: NoticeScheduler,
    agentRunStatusStore: AgentRunStatusStore,
    imageStore: ConversationImageStore,
    workflowAssets: com.lingji.app.data.workflow.WorkflowAssets,
    screenCaptureManager: ScreenCaptureManager,
    reportNotifier: WorkflowReportNotifier,
    @ApplicationContext context: Context
) {
    /** 停止按钮的取消动作跑在这里：进程级、不随界面销毁。 */
    private val stopScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
        notebooks = RoomWorkflowNotebookStore(notebookDao),
        logs = AndroidRunLogSink(runDao),
        notices = AndroidNoticeSink(noticeScheduler),
        status = AndroidRunStatusSink(agentRunStatusStore),
        images = imageStore,
        assets = workflowAssets,
        completions = AndroidWorkflowCompletionSink(homeChatDao, reportNotifier::reportReady),
        device = AndroidPhoneProfile {
            // 信息岛：系统强停清空无障碍开关后，工作流启动前自动写回
            AccessibilitySelfHealer.ensureEnabled(context)
            // 读屏关着就直接失败返回：这一路既不弹授权窗，也不进 60 秒等待。
            if (!screenCaptureManager.isScreenReadEnabled()) {
                "读屏已在设置中关闭，手机操控无法进行。请用户在「设置 → 助理能力 → 读屏」重新打开后再运行本流程"
            } else if (!screenCaptureManager.isCapturing && !screenCaptureManager.awaitConsent()) {
                // 授权是应用级的：说清「之前那次被系统收回了」，用户才知道要重新点同意
                when (screenCaptureManager.unavailableReason()) {
                    CaptureUnavailable.SCREEN_READ_OFF ->
                        "读屏已在设置中关闭，手机操控无法进行。请用户在「设置 → 助理能力 → 读屏」重新打开后再重试"
                    CaptureUnavailable.AUTHORIZATION_INTERRUPTED ->
                        "刚才的屏幕共享在开始后立刻被系统中断，请在弹窗中再点一次「开始捕获」后重试"
                    CaptureUnavailable.USER_DECLINED ->
                        "用户取消了屏幕共享授权，请先与用户确认后再重试手机操控"
                    CaptureUnavailable.EXPIRED ->
                        "之前的屏幕共享授权已被系统收回，请在弹窗中重新点「开始捕获」后重试（屏幕共享不是每个对话单独授权）"
                    else -> "手机操控前需要先开启屏幕共享，请在弹窗中允许后重试"
                }
            } else {
                null
            }
        }
    )

    /** Agent 启动工作流后用于导航到执行页；手动列表启动不重复发事件。 */
    val runStarted: SharedFlow<String> = shared.runStarted

    init {
        // 悬浮岛/通知栏的「停止」要能在 SubjectViewModel 已销毁时也终止运行：
        // 取消动作直接注册到状态仓库，由进程级作用域执行，不绑任何界面生命周期。
        agentRunStatusStore.setWorkflowCanceller {
            stopScope.launch { shared.cancelAll() }
        }
    }

    suspend fun start(
        workflowId: String,
        input: String = "",
        inputImages: List<String> = emptyList(),
        announce: Boolean = true,
        origin: WorkflowRunOrigin = WorkflowRunOrigin.UI,
        originRef: String? = null
    ): String {
        // agent 发起的运行：优先使用调用方显式传入的定位，否则从当前 agent 协程上下文取会话 id
        val resolvedRef = originRef ?: if (origin == WorkflowRunOrigin.AGENT) {
            currentCoroutineContext()[AgentConversation]?.conversationId
        } else {
            null
        }
        return shared.start(workflowId, input, inputImages, announce, origin, resolvedRef)
    }

    suspend fun resume(runId: String, answer: String): Boolean = shared.resume(runId, answer)

    fun isRunning(runId: String): Boolean = shared.isRunning(runId)

    suspend fun resumeConversation(runId: String, text: String): Boolean =
        shared.resumeConversation(runId, text)

    /** 运行结束/中断后的普通对话；恢复只能由模型显式调用 resume_workflow 触发。 */
    suspend fun chat(runId: String, text: String): Boolean = shared.chat(runId, text)

    suspend fun cancelAll() = shared.cancelAll()

    suspend fun cancel(runId: String) = shared.cancel(runId)

    suspend fun recoverStaleRuns() = shared.recoverStaleRuns()
}
