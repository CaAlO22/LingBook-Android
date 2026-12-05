package com.lingji.app.domain.workflow

import com.lingji.agent.model.WorkflowNode
import com.lingji.agent.workflow.resolveWorkflowCurrentNodeName
import com.lingji.app.data.agent.AgentRunStatusStore
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity
import com.lingji.app.data.permissions.StartupPermissionGuide
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.remote.LLMService
import com.lingji.app.data.reminder.NoticeScheduler
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.tool.ToolRegistry
import com.lingji.app.domain.tool.image.ConversationImageStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkflowRunnerInputTest {

    @After
    fun tearDown() {
        unmockkObject(StartupPermissionGuide)
    }

    @Test
    fun start_persistsSharedInputAndEmitsRunStarted() = runTest {
        val workflowDao = mockk<WorkflowDao>()
        val runDao = mockk<WorkflowRunDao>(relaxed = true)
        val workflow = AgentWorkflowEntity("w1", "签到", "打开应用签到", 1L, 1L)
        val node = WorkflowNodeEntity(
            id = "n1",
            workflowId = "w1",
            orderIndex = 0,
            name = "开始",
            markdown = """
                #描述
                打开应用
                #代理者
                手机操作
                #操作与结束条件
                到达首页
                #下个节点名称
                结束
            """.trimIndent(),
            createdAt = 1L,
            updatedAt = 1L
        )
        coEvery { workflowDao.getByIdOnce("w1") } returns workflow
        coEvery { workflowDao.getNodesOnce("w1") } returns listOf(node)
        // 后台执行协程启动后直接读到空运行并退出，不依赖模型或 Android 环境。
        coEvery { runDao.getByIdOnce(any()) } returns null
        // 信息岛：工作流启动前会校验屏幕共享，单测里直接视为已授权。
        // JVM 单测没有 Android Settings；让无障碍自愈直接视为已开启。
        mockkObject(StartupPermissionGuide)
        every { StartupPermissionGuide.accessibilityEnabled(any()) } returns true
        val captureManager = mockk<ScreenCaptureManager>(relaxed = true)
        every { captureManager.isCapturing } returns true
        val runner = WorkflowRunner(
            llmService = mockk(relaxed = true),
            settingsRepository = mockk<SettingsRepository>(relaxed = true),
            toolRegistry = mockk<ToolRegistry>(relaxed = true),
            workflowDao = workflowDao,
            runDao = runDao,
            notebookDao = mockk(relaxed = true),
            homeChatDao = mockk(relaxed = true),
            noticeScheduler = mockk<NoticeScheduler>(relaxed = true),
            agentRunStatusStore = mockk<AgentRunStatusStore>(relaxed = true),
            imageStore = mockk<ConversationImageStore>(relaxed = true),
            workflowAssets = mockk(relaxed = true),
            screenCaptureManager = captureManager,
            reportNotifier = mockk(relaxed = true),
            context = mockk(relaxed = true)
        )
        val started = async(start = CoroutineStart.UNDISPATCHED) { runner.runStarted.first() }

        val runId = runner.start("w1", input = "分享原文", inputImages = listOf("data:image/png;base64,img"))

        assertEquals(runId, started.await())
        coVerify(exactly = 1) {
            runDao.insert(match {
                it.input == "分享原文" && it.inputImagesJson.contains("data:image/png;base64,img")
            })
        }
    }

    @Test
    fun resolveCurrentNodeName_blankNameFallsBackToSavedIndex() {
        val nodes = listOf(
            WorkflowNode("n1", "w1", 0, "开始", "", 1L, 1L),
            WorkflowNode("n2", "w1", 1, "继续", "", 1L, 1L)
        )

        assertEquals("继续", resolveWorkflowCurrentNodeName(nodes, "", 1))
    }

    @Test
    fun resolveCurrentNodeName_savedNameTakesPriority() {
        val nodes = listOf(
            WorkflowNode("n1", "w1", 0, "开始", "", 1L, 1L),
            WorkflowNode("n2", "w1", 1, "继续", "", 1L, 1L)
        )

        assertEquals("开始", resolveWorkflowCurrentNodeName(nodes, "开始", 1))
    }
}
