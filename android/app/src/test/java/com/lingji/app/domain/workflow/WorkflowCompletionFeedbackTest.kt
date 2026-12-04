package com.lingji.app.domain.workflow

import com.lingji.agent.workflow.WorkflowCompletionReport
import com.lingji.agent.workflow.WorkflowRunOrigin
import com.lingji.app.data.agent.AndroidWorkflowCompletionSink
import com.lingji.app.data.agent.WorkflowReportEvent
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 安卓端回执落库规则：只有 agent 发起且能定位发起会话时才写入一条 context_only 消息，
 * 它只进入下一轮上下文，不渲染为用户可见消息；UI 发起或找不到会话时静默跳过。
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
    fun agentReportIsAppendedAtActiveLeafAsContextOnlyMessage() = runTest {
        val dao = mockk<HomeChatDao>(relaxed = true)
        coEvery { dao.getConversationById("c1") } returns
            HomeConversationEntity(id = "c1", title = "签到", created_at = 1L, updated_at = 2L, active_leaf_id = "leaf-9")
        val message = slot<HomeMessageEntity>()

        AndroidWorkflowCompletionSink(dao).onWorkflowCompleted(report(WorkflowRunOrigin.AGENT, "c1"))

        coVerify(exactly = 1) { dao.insertMessageAndAdvanceLeaf(capture(message)) }
        assertEquals("c1", message.captured.conversation_id)
        assertEquals(WorkflowCompletionReport.CONTEXT_ONLY_ROLE, message.captured.role)
        assertEquals("leaf-9", message.captured.parent_id)
        assertTrue(message.captured.content.startsWith(WorkflowCompletionReport.HEADER))
        assertTrue(message.captured.content.contains("已完成"))
        assertTrue(WorkflowCompletionReport.isContextMessage(message.captured.role, message.captured.content))
        assertEquals("user", WorkflowCompletionReport.contextRole(message.captured.role, message.captured.content))
    }

    @Test
    fun successfulInsertNotifiesReportQueueWithInsertedReceiptId() = runTest {
        val dao = mockk<HomeChatDao>(relaxed = true)
        coEvery { dao.getConversationById("c1") } returns
            HomeConversationEntity(id = "c1", title = "签到", created_at = 1L, updated_at = 2L, active_leaf_id = "leaf-9")
        val message = slot<HomeMessageEntity>()
        var ready: WorkflowReportEvent? = null

        AndroidWorkflowCompletionSink(dao) { ready = it }
            .onWorkflowCompleted(report(WorkflowRunOrigin.AGENT, "c1"))

        coVerify(exactly = 1) { dao.insertMessageAndAdvanceLeaf(capture(message)) }
        assertEquals("c1", ready?.conversationId)
        assertEquals("r1", ready?.runId)
        assertEquals(message.captured.id, ready?.receiptId)
        assertEquals("done", ready?.status)
    }

    @Test
    fun failedStatusStillNotifiesReportQueue() = runTest {
        val dao = mockk<HomeChatDao>(relaxed = true)
        coEvery { dao.getConversationById("c1") } returns
            HomeConversationEntity(id = "c1", title = "签到", created_at = 1L, updated_at = 2L, active_leaf_id = null)
        var ready: WorkflowReportEvent? = null

        AndroidWorkflowCompletionSink(dao) { ready = it }
            .onWorkflowCompleted(report(WorkflowRunOrigin.AGENT, "c1", status = "failed"))

        assertEquals("failed", ready?.status)
    }

    @Test
    fun receiptWriteFailureDoesNotNotifyReportQueue() = runTest {
        val dao = mockk<HomeChatDao>(relaxed = true)
        coEvery { dao.getConversationById("c1") } returns
            HomeConversationEntity(id = "c1", title = "签到", created_at = 1L, updated_at = 2L, active_leaf_id = "leaf-9")
        coEvery { dao.insertMessageAndAdvanceLeaf(any()) } throws IllegalStateException("db closed")
        var ready: WorkflowReportEvent? = null

        AndroidWorkflowCompletionSink(dao) { ready = it }
            .onWorkflowCompleted(report(WorkflowRunOrigin.AGENT, "c1"))

        assertNull(ready)
    }

    @Test
    fun uiOriginDoesNotNotifyReportQueue() = runTest {
        val dao = mockk<HomeChatDao>(relaxed = true)
        var ready: WorkflowReportEvent? = null

        AndroidWorkflowCompletionSink(dao) { ready = it }
            .onWorkflowCompleted(report(WorkflowRunOrigin.UI, "c1"))

        assertNull(ready)
        coVerify(exactly = 0) { dao.insertMessageAndAdvanceLeaf(any()) }
    }

    private fun report(
        origin: WorkflowRunOrigin,
        originRef: String?,
        status: String = "done"
    ) = WorkflowCompletionReport(
        runId = "r1",
        workflowId = "w1",
        workflowName = "签到",
        origin = origin,
        originRef = originRef,
        status = status,
        summary = "工作流在节点「开始」后正常结束",
        currentNodeIndex = 0,
        currentNodeName = "开始",
        steps = emptyList(),
        finishedAt = 1L
    )
}
