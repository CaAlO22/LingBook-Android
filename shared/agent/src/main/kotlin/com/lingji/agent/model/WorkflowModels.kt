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
