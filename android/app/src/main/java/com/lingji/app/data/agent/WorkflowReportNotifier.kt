package com.lingji.app.data.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** 一条已落库、等待 agent 自动汇报的工作流回执。 */
data class WorkflowReportEvent(
    val conversationId: String,
    val runId: String,
    val receiptId: String,
    val status: String
)

/**
 * 回执落库 → 自动汇报的进程内队列。
 *
 * 放在单例里而不是 ViewModel：会话页重建时未处理的事件不会丢，
 * 同一 runId 也只入队一次。进程被杀后队列不持久化，这部分由现有架构边界决定。
 */
@Singleton
class WorkflowReportNotifier @Inject constructor() {

    private val lock = Any()
    private val pending = ArrayDeque<WorkflowReportEvent>()
    private val seenRuns = mutableSetOf<String>()

    private val _signal = MutableStateFlow(0L)

    /** 队列变化信号；ViewModel 收到后尝试取走当前会话的待汇报事件。 */
    val signal: StateFlow<Long> = _signal.asStateFlow()

    /** 回执写入成功后调用；同一运行重复回调会被忽略。 */
    fun reportReady(event: WorkflowReportEvent) {
        if (event.conversationId.isBlank() || event.runId.isBlank()) return
        synchronized(lock) {
            if (!seenRuns.add(event.runId)) return
            pending.addLast(event)
            _signal.value = _signal.value + 1
        }
    }

    /**
     * 取走指定会话最早的一条待汇报事件。
     *
     * @param conversationId 当前打开的会话；为空或会话不匹配时保留在队列里。
     * @param idle 当前没有正在进行的生成。为 false 时不取走，事件继续排队。
     */
    fun poll(conversationId: String?, idle: Boolean): WorkflowReportEvent? {
        if (conversationId.isNullOrBlank() || !idle) return null
        synchronized(lock) {
            val index = pending.indexOfFirst { it.conversationId == conversationId }
            if (index < 0) return null
            return pending.removeAt(index)
        }
    }

    fun pendingCount(conversationId: String? = null): Int = synchronized(lock) {
        if (conversationId == null) pending.size
        else pending.count { it.conversationId == conversationId }
    }
}
