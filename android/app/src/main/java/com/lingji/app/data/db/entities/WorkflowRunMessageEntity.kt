package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 运行过程留言（执行页展示）：role=agent/user/system，imageUri 可附截图。 */
@Entity(
    tableName = "workflow_run_messages",
    indices = [Index("runId")]
)
data class WorkflowRunMessageEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val nodeIndex: Int,
    val role: String,
    val content: String,
    val imageUri: String?,
    val timestamp: Long
)