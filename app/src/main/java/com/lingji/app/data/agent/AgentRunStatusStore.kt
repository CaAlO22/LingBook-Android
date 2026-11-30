package com.lingji.app.data.agent

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Agent 运行状态的全局单一来源。
 *
 * ViewModel 里的运行岛状态只服务于应用内 Compose 界面；应用切到后台后，
 * 由无障碍服务上的全局悬浮岛订阅这里，继续展示「思考中 / 等待响应」。
 * 停止事件也经由这里转发，避免悬浮窗直接持有 ViewModel。
 */
@Singleton
class AgentRunStatusStore @Inject constructor() {

    data class Status(
        val isRunning: Boolean = false,
        val title: String = "",
        val latestLine: String = "",
        val latestLineIsReasoning: Boolean = false,
        val startedAt: Long = 0L,
        val lastUpdateAt: Long = 0L
    )

    /** 手机操控工作流进度：任务名称 + 当前节点名称。 */
    data class WorkflowStatus(
        val isRunning: Boolean = false,
        val taskName: String = "",
        val nodeName: String = "",
        val startedAt: Long = 0L,
        val lastUpdateAt: Long = 0L
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _workflowStatus = MutableStateFlow(WorkflowStatus())
    val workflowStatus: StateFlow<WorkflowStatus> = _workflowStatus.asStateFlow()

    /** 灵记主界面是否在前台；前台时用应用内运行岛，避免与悬浮岛重复。 */
    private val _appForeground = MutableStateFlow(true)
    val appForeground: StateFlow<Boolean> = _appForeground.asStateFlow()

    /**
     * 停止请求用 CONFLATED Channel 而不是无 replay 的 SharedFlow：
     * 收集者暂时不存在时事件不会丢失，ViewModel 重建后仍能收到并取消任务。
     */
    private val _stopRequests = Channel<Unit>(Channel.CONFLATED)
    val stopRequests: Flow<Unit> = _stopRequests.receiveAsFlow()

    /** 按 runId 维护活动工作流，避免一个运行结束就清空其它运行的状态。 */
    private data class ActiveWorkflow(val taskName: String, val nodeName: String, val at: Long)

    private val activeWorkflows = ConcurrentHashMap<String, ActiveWorkflow>()

    fun sync(
        running: Boolean,
        title: String?,
        latestLine: String,
        latestLineIsReasoning: Boolean,
        lastUpdateAt: Long?
    ) {
        val now = System.currentTimeMillis()
        _status.update { old ->
            when {
                !running -> if (old.isRunning) {
                    old.copy(isRunning = false, title = "", latestLine = "")
                } else {
                    old
                }

                !old.isRunning -> Status(
                    isRunning = true,
                    title = title.orEmpty(),
                    latestLine = latestLine,
                    latestLineIsReasoning = latestLineIsReasoning,
                    startedAt = now,
                    lastUpdateAt = lastUpdateAt ?: now
                )

                else -> old.copy(
                    title = title?.takeIf { it.isNotBlank() } ?: old.title,
                    latestLine = latestLine,
                    latestLineIsReasoning = latestLineIsReasoning,
                    lastUpdateAt = lastUpdateAt ?: old.lastUpdateAt
                )
            }
        }
    }

    fun setAppForeground(foreground: Boolean) {
        _appForeground.value = foreground
    }

    /** 工作流开始时置为运行中，换节点时更新节点名，结束时移除该 run；多运行并存时展示最近更新的一个。 */
    fun syncWorkflow(runId: String, running: Boolean, taskName: String = "", nodeName: String = "") {
        val now = System.currentTimeMillis()
        if (running) {
            activeWorkflows[runId] = ActiveWorkflow(taskName, nodeName, now)
        } else {
            activeWorkflows.remove(runId)
        }
        val current = activeWorkflows.values.maxByOrNull { it.at }
        _workflowStatus.update { old ->
            when {
                current == null -> if (old.isRunning) {
                    old.copy(isRunning = false, nodeName = "", lastUpdateAt = now)
                } else {
                    old
                }

                else -> WorkflowStatus(
                    isRunning = true,
                    taskName = current.taskName.ifBlank { old.taskName },
                    nodeName = current.nodeName,
                    startedAt = if (old.isRunning && old.taskName == current.taskName) old.startedAt else now,
                    lastUpdateAt = now
                )
            }
        }
    }

    /** 把工作流进度转成悬浮岛可直接展示的状态。 */
    fun workflowAsStatus(workflow: WorkflowStatus): Status? {
        if (!workflow.isRunning) return null
        return Status(
            isRunning = true,
            title = "手机操控中…",
            latestLine = "【${workflow.taskName}】中的【${workflow.nodeName}】",
            latestLineIsReasoning = false,
            startedAt = workflow.startedAt,
            lastUpdateAt = workflow.lastUpdateAt
        )
    }

    fun requestStop() {
        _stopRequests.trySend(Unit)
    }
}
