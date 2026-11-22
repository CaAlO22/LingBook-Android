package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 工作流运行记录。status：running / paused（等用户回答）/ done / aborted / failed。
 * handoff 是最近一次 go_next 的交接摘要；paused 时 pendingQuestion/pendingImage 存待答问题。
 */
@Entity(tableName = "workflow_runs")
data class WorkflowRunEntity(
    @PrimaryKey val id: String,
    val workflowId: String,
    val currentNodeIndex: Int,
    val currentNodeName: String,
    val status: String,
    val handoff: String,
    val pendingQuestion: String?,
    val pendingImage: String?,
    val createdAt: Long,
    val updatedAt: Long
)