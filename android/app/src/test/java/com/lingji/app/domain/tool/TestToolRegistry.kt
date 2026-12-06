package com.lingji.app.domain.tool

import android.content.Context
import com.google.gson.JsonArray
import com.lingji.app.data.mcp.McpManager
import com.lingji.app.data.phone.AgentOverlayController
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.remote.DeepSeekSearchGateway
import com.lingji.app.data.reminder.NoticeScheduler
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.data.search.WebSearchConfigStore
import io.mockk.every
import io.mockk.mockk

/** 3.0 扩展 ToolRegistry 后，测试统一用 relaxed mock 补齐新依赖。 */
internal fun createTestToolRegistry(
    repo: SubjectRepository,
    /** 默认关着搜索开关：只有显式打开的用例才断言 web_search 可见。 */
    webSearchConfigStore: WebSearchConfigStore = mockk(relaxed = true),
    webSearchGateway: DeepSeekSearchGateway = mockk(relaxed = true)
): ToolRegistry {
    val mcpManager = mockk<McpManager>(relaxed = true)
    every { mcpManager.openAITools() } returns JsonArray()
    return ToolRegistry(
        subjectRepository = repo,
        llmService = mockk(relaxed = true),
        settingsRepository = mockk(relaxed = true),
        subjectSummaryDao = mockk(relaxed = true),
        indexService = mockk(relaxed = true),
        conversationImageStore = mockk(relaxed = true),
        agentMemoryDao = mockk(relaxed = true),
        profileClueDao = mockk(relaxed = true),
        diaryDao = mockk(relaxed = true),
        habitDao = mockk(relaxed = true),
        habitMaintenance = mockk(relaxed = true),
        agentNoticeDao = mockk(relaxed = true),
        noticeScheduler = mockk(relaxed = true),
        screenCaptureManager = mockk(relaxed = true),
        agentOverlayController = mockk(relaxed = true),
        workflowDao = mockk(relaxed = true),
        workflowRunDao = mockk(relaxed = true),
        workflowRunner = dagger.Lazy { mockk(relaxed = true) },
        workflowAssets = mockk(relaxed = true),
        homeChatDao = mockk(relaxed = true),
        mcpManager = mcpManager,
        webSearchGateway = webSearchGateway,
        webSearchConfigStore = webSearchConfigStore,
        context = mockk<Context>(relaxed = true)
    )
}
