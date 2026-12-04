package com.lingji.app.domain.workflow

import com.lingji.agent.workflow.WorkflowCompletionReport
import com.lingji.agent.workflow.WorkflowRunOrigin
import com.lingji.app.data.agent.AndroidWorkflowCompletionSink
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 安卓端回执落库规则：只有 agent 发起且能定位发起会话时才写入一条 system 消息，
 * UI 发起的运行以及找不到会话的情况都静默跳过。
 */
class WorkflowCompletionFeedbackTest {

    @Test
    fun uiOriginIsNotWritten() = runTest {
        val dao = mockk<HomeChatDao>(relaxed = true)
        AndroidWorkflowCompletionSink(dao).onWorkflowCompleted(report(WorkflowRunOrigin.UI, "c1"))

        coVerify(exactly = 0) { dao.insertMessageAndAdvanceLeaf(any()) }
    }

    @Test
    fun agentRunWithoutConversationRefIsSkipped() = runTest {
        val dao = mockk<HomeChatDao>(relaxed = true)
        AndroidWorkflowCompletionSink(dao).onWorkflowCompleted(report(WorkflowRunOrigin.AGENT, null))

        coVerify(exactly = 0) { dao.insertMessageAndAdvanceLeaf(any()) }
    }

    @Test
    fun deletedConversationIsSkipped() = runTest {
        val dao = mockk<HomeChatDao>(relaxed = true)
        coEvery { dao.getConversationById("gone") } returns null
        AndroidWorkflowCompletionSink(dao).onWorkflowCompleted(report(WorkflowRunOrigin.AGENT, "gone"))

        coVerify(exactly = 0) { dao.insertMessageAndAdvanceLeaf(any()) }
    }

    @Test
    fun agentReportIsAppendedAtActiveLeafAsSystemMessage() = runTest {
        val dao = mockk<HomeChatDao>(relaxed = true)
        coEvery { dao.getConversationById("c1") } returns
            HomeConversationEntity(id = "c1", title = "签到", created_at = 1L, updated_at = 2L, active_leaf_id = "leaf-9")
        val message = slot<HomeMessageEntity>()

        AndroidWorkflowCompletionSink(dao).onWorkflowCompleted(report(WorkflowRunOrigin.AGENT, "c1"))

        coVerify(exactly = 1) { dao.insertMessageAndAdvanceLeaf(capture(message)) }
        assertEquals("c1", message.captured.conversation_id)
        assertEquals("system", message.captured.role)
        assertEquals("leaf-9", message.captured.parent_id)
        assertTrue(message.captured.content.startsWith(WorkflowCompletionReport.HEADER))
        assertTrue(message.captured.content.contains("已完成"))
    }

    private fun report(origin: WorkflowRunOrigin, originRef: String?) = WorkflowCompletionReport(
        runId = "r1",
        workflowId = "w1",
        workflowName = "签到",
        origin = origin,
        originRef = originRef,
        status = "done",
        summary = "工作流在节点「开始」后正常结束",
        currentNodeIndex = 0,
        currentNodeName = "开始",
        steps = emptyList(),
        finishedAt = 1L
    )
}
