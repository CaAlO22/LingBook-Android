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

    /** 手机操控工作流进度：任务名称 + 当前节点名称 + 最近一步的耗时等细节。 */
    data class WorkflowStatus(
        val isRunning: Boolean = false,
        val taskName: String = "",
        val nodeName: String = "",
        val detail: String = "",
        /** 当前节点模型思考的最近一段（不含换行的长段落也会持续刷新）；运行岛以灰色斜体展示。 */
        val reasoningLine: String = "",
        /** 当前节点模型输出的最近一段。 */
        val outputLine: String = "",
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

    /**
     * 工作流取消回调，由 [com.lingji.app.domain.workflow.WorkflowRunner] 注册。
     *
     * 悬浮岛的「停止」不能只依赖 ViewModel：应用切到后台后 Activity 可能被销毁，
     * ViewModel 一起没了，而工作流跑在 runner 自己的作用域里仍在继续。
     * 这里直接留一条取消通道，保证后台点岛也能停得下来。
     */
    @Volatile
    private var workflowCanceller: (() -> Unit)? = null

    fun setWorkflowCanceller(canceller: (() -> Unit)?) {
        workflowCanceller = canceller
    }

    /** 按 runId 维护活动工作流，避免一个运行结束就清空其它运行的状态。 */
    private data class ActiveWorkflow(
        val taskName: String,
        val nodeName: String,
        val detail: String,
        val reasoningLine: String = "",
        val outputLine: String = "",
        val at: Long
    )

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

    /**
     * 工作流开始时置为运行中，换节点时更新节点名，结束时移除该 run；多运行并存时展示最近更新的一个。
     * [detail] 用于展示最近一步的耗时等信息（如「截屏延时 1.2s」），换节点时传空即可清空。
     */
    @Synchronized
    fun syncWorkflow(
        runId: String,
        running: Boolean,
        taskName: String = "",
        nodeName: String = "",
        detail: String = ""
    ) {
        val now = System.currentTimeMillis()
        if (running) {
            activeWorkflows[runId] = ActiveWorkflow(taskName, nodeName, detail, at = now)
        } else {
            activeWorkflows.remove(runId)
        }
        recomputeWorkflowStatus(now)
    }

    /**
     * 工作流节点的模型流式输出。只保留每个通道的最近一段（上游已按字数截尾），
     * 避免把整段 token 流塞进状态里导致运行岛频繁重组、悬浮岛文字过长。
     */
    @Synchronized
    fun syncWorkflowStream(runId: String, reasoningLine: String, outputLine: String) {
        val now = System.currentTimeMillis()
        val existing = activeWorkflows[runId] ?: return
        activeWorkflows[runId] = existing.copy(
            reasoningLine = reasoningLine,
            outputLine = outputLine,
            at = now
        )
        recomputeWorkflowStatus(now)
    }

    // 必须在活动表的同一把锁内发布，避免旧快照覆盖已停止的状态。
    private fun recomputeWorkflowStatus(now: Long) {
        val current = activeWorkflows.values.maxByOrNull { it.at }
        _workflowStatus.update { old ->
            when {
                current == null -> if (old.isRunning) {
                    old.copy(
                        isRunning = false,
                        nodeName = "",
                        detail = "",
                        reasoningLine = "",
                        outputLine = "",
                        lastUpdateAt = now
                    )
                } else {
                    old
                }

                else -> WorkflowStatus(
                    isRunning = true,
                    taskName = current.taskName.ifBlank { old.taskName },
                    nodeName = current.nodeName,
                    detail = current.detail,
                    reasoningLine = current.reasoningLine,
                    outputLine = current.outputLine,
                    startedAt = if (old.isRunning && old.taskName == current.taskName) old.startedAt else now,
                    lastUpdateAt = now
                )
            }
        }
    }

    /**
     * 把工作流进度转成悬浮岛可直接展示的状态。
     *
     * 当前节点名跟在标题后面（「手机操控中… · 【任务】中的【节点】」）：节点是用户判断
     * 「跑到哪一步」的主要依据，压到正文会和模型的思考/输出抢位置，一有流式文本就看不见了。
     */
    fun workflowAsStatus(workflow: WorkflowStatus): Status? {
        if (!workflow.isRunning) return null
        val title = islandTitle(workflow.taskName, workflow.nodeName)
        // 正文优先展示模型最近输出，其次思考，最后回退到当前步骤细节（如截屏延时）
        val (line, isReasoning) = when {
            workflow.outputLine.isNotBlank() -> workflow.outputLine to false
            workflow.reasoningLine.isNotBlank() -> workflow.reasoningLine to true
            else -> workflow.detail to false
        }
        return Status(
            isRunning = true,
            title = title,
            latestLine = line,
            latestLineIsReasoning = isReasoning,
            startedAt = workflow.startedAt,
            lastUpdateAt = workflow.lastUpdateAt
        )
    }

    /**
     * 用户点了「停止」（通知栏或悬浮岛）：
     * 1. 通知 ViewModel 取消 home agent 的运行；
     * 2. 同时直接取消工作流运行，ViewModel 已销毁也不会停不下来。
     * 两条路可能都执行到 [com.lingji.agent.workflow.WorkflowRunner.cancelAll]，
     * 共享层按 runId 原子摘除活动协程，重复取消是幂等的。
     */
    fun requestStop() {
        _stopRequests.trySend(Unit)
        workflowCanceller?.invoke()
    }

    companion object {
        /**
         * 运行岛标题：「手机操控中… · 【任务】中的【节点】」。
         *
         * 应用内 Compose 岛与后台悬浮岛共用这一份拼接，避免两处一个带节点、一个不带。
         */
        fun islandTitle(taskName: String, nodeName: String): String = when {
            taskName.isBlank() && nodeName.isBlank() -> "手机操控中…"
            taskName.isBlank() -> "手机操控中… · 【$nodeName】"
            nodeName.isBlank() -> "手机操控中… · 【$taskName】"
            else -> "手机操控中… · 【$taskName】中的【$nodeName】"
        }
    }
}
