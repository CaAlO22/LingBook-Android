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
    /** 启动运行时的外部输入（如分享原文）；暂停恢复后仍需保留。 */
    @androidx.room.ColumnInfo(defaultValue = "''") val input: String = "",
    /** 外部输入附带的图片 data URI JSON；与 input 一起持久化。 */
    @androidx.room.ColumnInfo(defaultValue = "'[]'") val inputImagesJson: String = "[]",
    @androidx.room.ColumnInfo(defaultValue = "0") val visitCount: Int = 0,
    val createdAt: Long,
    val updatedAt: Long
)