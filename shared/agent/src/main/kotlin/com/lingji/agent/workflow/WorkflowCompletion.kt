package com.lingji.agent.workflow

import java.util.concurrent.ConcurrentHashMap

/** 一次工作流运行由谁发起。只有 agent 发起的运行需要在结束后回传结果。 */
enum class WorkflowRunOrigin {
    /** 用户在工作流界面手动启动（列表/详情页的「开始」）。 */
    UI,

    /** agent 通过对话/工具调用（run_workflow）启动。 */
    AGENT
}

/** 发起方定位信息：originRef 由平台填充（如安卓的会话 id），共享层只透传。 */
data class WorkflowRunSource(
    val origin: WorkflowRunOrigin,
    val originRef: String? = null
)

/** 运行日志里的一条步骤记录，供回执摘要使用。 */
data class WorkflowStepEvent(
    val role: String,
    val nodeIndex: Int,
    val content: String
)

/**
 * 工作流结束回执。
 *
 * status 与 [com.lingji.agent.model.WorkflowRun.status] 终态一致：
 * done / failed / aborted。summary 是结束原因或失败信息；
 * steps 取自工作流运行日志，包含最近步骤与产物摘要。
 */
data class WorkflowCompletionReport(
    val runId: String,
    val workflowId: String,
    val workflowName: String,
    val origin: WorkflowRunOrigin,
    val originRef: String?,
    val status: String,
    val summary: String,
    val currentNodeIndex: Int,
    val currentNodeName: String,
    val steps: List<WorkflowStepEvent>,
    val finishedAt: Long
) {
    /** 供平台直接写入对话的消息文本；也用于让发起方 agent 在下一轮看到回执。 */
    fun toAgentMessage(): String = buildString {
        append(HEADER).append('\n')
        append("运行：").append(runId).append('\n')
        append("工作流：").append(workflowName).append('\n')
        append("结束状态：").append(statusLabel(status)).append('\n')
        if (summary.isNotBlank()) {
            append(reasonLabel(status)).append('：').append(summary).append('\n')
        }
        append("结束位置：第 ").append(currentNodeIndex + 1).append(" 步")
        if (currentNodeName.isNotBlank()) append("「").append(currentNodeName).append("」")
        append('\n')
        if (steps.isNotEmpty()) {
            append("最近步骤（共 ").append(steps.size).append(" 条）：\n")
            steps.forEachIndexed { index, step ->
                append(index + 1).append(". [").append(roleLabel(step.role)).append("] ")
                    .append(step.content.replace('\n', ' ').take(STEP_CONTENT_CHARS))
                    .append('\n')
            }
        }
        append("请将以上结果视为本次工具调用的最终回执：")
        append("若已完成，向用户简要说明结果；若失败或终止，说明原因并给出可行的下一步。")
    }

    companion object {
        const val HEADER = "【工作流运行回执】"

        /**
         * 只进入 agent 上下文、不在聊天界面显示的消息角色。
         *
         * 回执需要按会话分支落库（保证下一轮能读到），但它不是用户可见消息，
         * 因此用独立角色区分；两端 UI 通过 [isContextMessage] 过滤。
         */
        const val CONTEXT_ONLY_ROLE = "context_only"

        /**
         * 回执落库后自动触发一轮 agent 时使用的用户指令。
         * 回执已经在上下文里，这里只要求模型用自然语言汇报，不粘贴原始日志。
         */
        const val FOLLOW_UP_PROMPT =
            "请根据最近一条【工作流运行回执】向用户汇报本次工作流结果：" +
                "若已完成，用一两句话说明关键结果；若失败或终止，说明原因，并给出用户可以采取的下一步。" +
                "不要粘贴原始步骤列表，也不要提到“回执”“上下文”“系统消息”。"

        private const val STEP_CONTENT_CHARS = 300

        /** 该消息是否只作为 agent 上下文，不应渲染成用户可见气泡。 */
        fun isContextMessage(role: String, content: String): Boolean =
            role == CONTEXT_ONLY_ROLE || (role == "system" && content.startsWith(HEADER))

        /** 聊天时间线只保留该函数判定为可见的消息。 */
        fun isVisibleMessage(role: String, content: String): Boolean =
            !isContextMessage(role, content)

        /**
         * 上下文消息喂给模型时应使用的角色。
         * 模型接口不接受自定义角色名，统一按用户输入注入；其余消息返回 null。
         */
        fun contextRole(role: String, content: String): String? =
            if (isContextMessage(role, content)) "user" else null

        fun statusLabel(status: String): String = when (status) {
            "done" -> "已完成"
            "aborted" -> "已终止"
            "failed" -> "执行失败"
            else -> status
        }

        private fun reasonLabel(status: String): String = when (status) {
            "failed" -> "失败原因"
            "aborted" -> "终止原因"
            else -> "说明"
        }

        private fun roleLabel(role: String): String = when (role) {
            "agent" -> "助手"
            "user" -> "用户"
            "tool" -> "工具"
            else -> "系统"
        }
    }
}

/**
 * 结束回执出口。平台实现负责把 [WorkflowCompletionReport] 送达到发起方 agent；
 * 共享层保证同一运行同一次执行只调用一次，且只对 agent 发起的运行调用。
 */
fun interface WorkflowCompletionSink {
    suspend fun onWorkflowCompleted(report: WorkflowCompletionReport)

    companion object {
        val None: WorkflowCompletionSink = WorkflowCompletionSink { }
    }
}

/**
 * 运行来源与回执去重。
 *
 * - 来源按 runId 保存，暂停/恢复后仍保持原来的发起方；
 * - [claim] 只对 agent 发起的运行放行，且同一执行回合（attempt）最多成功一次；
 * - 恢复运行前调用 [beginAttempt]，允许恢复后的下一次结束再回传一次。
 */
class WorkflowCompletionTracker {
    private val sources = ConcurrentHashMap<String, WorkflowRunSource>()
    private val claimed = ConcurrentHashMap.newKeySet<String>()

    fun remember(runId: String, origin: WorkflowRunOrigin, originRef: String? = null) {
        sources[runId] = WorkflowRunSource(origin, originRef)
    }

    fun sourceOf(runId: String): WorkflowRunSource? = sources[runId]

    /** 恢复执行前重置本回合的去重标记，来源保持不变。 */
    fun beginAttempt(runId: String) {
        claimed.remove(runId)
    }

    /** 本次结束是否应回传；同一回合内重复调用只会返回一次非空。 */
    fun claim(runId: String): WorkflowRunSource? {
        val source = sources[runId] ?: return null
        if (source.origin != WorkflowRunOrigin.AGENT) return null
        return if (claimed.add(runId)) source else null
    }

    fun forget(runId: String) {
        sources.remove(runId)
        claimed.remove(runId)
    }
}
