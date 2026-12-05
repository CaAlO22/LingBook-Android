package com.lingji.agent.model

/** 工作流纯领域模型（无 Room/Hilt 注解）。安卓与桌面各自映射到本地存储。 */
data class Workflow(
    val id: String,
    val name: String,
    val description: String,
    val createdAt: Long,
    val updatedAt: Long
)

data class WorkflowNode(
    val id: String,
    val workflowId: String,
    val orderIndex: Int,
    val name: String,
    val markdown: String,
    val createdAt: Long,
    val updatedAt: Long
)

/**
 * 一次运行。status: running / paused / done / aborted / failed。
 * [visitCount] 用于跨暂停累计跳转次数，防死循环。
 */
data class WorkflowRun(
    val id: String,
    val workflowId: String,
    val currentNodeIndex: Int,
    val currentNodeName: String,
    val status: String,
    val handoff: String,
    val pendingQuestion: String?,
    val pendingImage: String?,
    val input: String,
    val inputImagesJson: String,
    val visitCount: Int,
    val createdAt: Long,
    val updatedAt: Long
)

data class WorkflowRunMessage(
    val id: String,
    val runId: String,
    val nodeIndex: Int,
    val role: String,
    val content: String,
    val imageUri: String?,
    val timestamp: Long
)

/**
 * 运行记事本（Notebook）条目：一次工作流运行期间需要跨节点、跨子流程保留的信息。
 *
 * 作用域是 runId —— 嵌套运行共用同一条运行记录，因此父子流程天然读写同一本记事本。
 * 定位靠 (runId, key)，条目本身不设独立 id；写入节点与所属工作流只作溯源展示。
 */
data class WorkflowNotebookEntry(
    val runId: String,
    val workflowId: String,
    val key: String,
    val value: String,
    /** 最近一次写入者所在节点名（子流程节点就是子节点名）。 */
    val nodeName: String,
    val createdAt: Long,
    val updatedAt: Long
)
