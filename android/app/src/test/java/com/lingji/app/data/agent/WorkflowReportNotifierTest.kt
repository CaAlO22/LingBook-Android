package com.lingji.app.data.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 进程内回执汇报队列：同一 runId 只入队一次；只有当前会话且空闲时才取走事件。
 * 生成中（idle=false）或别的会话不能取走，事件必须留在队列里等下一次排空。
 */
class WorkflowReportNotifierTest {

    @Test
    fun sameRunIsQueuedOnlyOnce() {
        val notifier = WorkflowReportNotifier()

        notifier.reportReady(event("r1", "c1"))
        notifier.reportReady(event("r1", "c1"))

        assertEquals(1, notifier.pendingCount())
        assertEquals(1, notifier.signal.value)
    }

    @Test
    fun differentRunsAndConversationsAreKeptSeparately() {
        val notifier = WorkflowReportNotifier()

        notifier.reportReady(event("r1", "c1"))
        notifier.reportReady(event("r2", "c1"))
        notifier.reportReady(event("r3", "c2"))

        assertEquals(3, notifier.pendingCount())
        assertEquals(2, notifier.pendingCount("c1"))
    }

    @Test
    fun pollRequiresIdleAndMatchingConversation() {
        val notifier = WorkflowReportNotifier()
        notifier.reportReady(event("r1", "c1"))
        notifier.reportReady(event("r2", "c2"))

        assertNull(notifier.poll(null, idle = true))
        assertNull(notifier.poll("c1", idle = false))
        // 取走的是该会话自己的事件，别的会话不受影响。
        assertEquals("r2", notifier.poll("c2", idle = true)?.runId)
        assertEquals(1, notifier.pendingCount())
        assertEquals("r1", notifier.poll("c1", idle = true)?.runId)
        assertEquals(0, notifier.pendingCount())
    }

    @Test
    fun terminatedStatusStillQueuesReport() {
        val notifier = WorkflowReportNotifier()

        notifier.reportReady(event("r1", "c1", status = "failed"))
        notifier.reportReady(event("r2", "c1", status = "aborted"))

        assertEquals("failed", notifier.poll("c1", idle = true)?.status)
        assertEquals("aborted", notifier.poll("c1", idle = true)?.status)
    }

    @Test
    fun blankIdsAreIgnored() {
        val notifier = WorkflowReportNotifier()

        notifier.reportReady(event("", "c1"))
        notifier.reportReady(event("r1", ""))
        notifier.reportReady(event(" ", " "))

        assertEquals(0, notifier.pendingCount())
    }

    private fun event(runId: String, conversationId: String, status: String = "done") =
        WorkflowReportEvent(
            conversationId = conversationId,
            runId = runId,
            receiptId = "receipt-$runId",
            status = status
        )
}
