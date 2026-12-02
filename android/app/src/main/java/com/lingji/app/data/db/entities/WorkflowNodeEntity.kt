package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 工作流节点：一篇 Markdown 文档（四个强制字段：描述/代理者/操作与结束条件/下个节点名称），
 * 由 WorkflowMarkdown 解析与校验。orderIndex 仅决定列表展示与默认入口（第一个节点），
 * 实际跳转由「下个节点名称」定义的图决定。
 */
@Entity(
    tableName = "workflow_nodes",
    indices = [Index("workflowId")]
)
data class WorkflowNodeEntity(
    @PrimaryKey val id: String,
    val workflowId: String,
    val orderIndex: Int,
    val name: String,
    val markdown: String,
    val createdAt: Long,
    val updatedAt: Long
)