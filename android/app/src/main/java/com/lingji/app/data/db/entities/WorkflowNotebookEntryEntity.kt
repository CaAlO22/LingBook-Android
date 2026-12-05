package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.Index

/**
 * 运行记事本条目：一次工作流运行期间，节点之间需要互相交接的键值信息。
 *
 * 主键是 (runId, entryKey)，同一次运行里同一个 key 只有一个当前值；
 * 嵌套的子流程共用同一个 runId，因此父子节点天然读写同一本记事本。
 * 字段名用 entryKey 而不是 key，避开 SQL 关键字带来的引号麻烦。
 */
@Entity(
    tableName = "workflow_notebook_entries",
    primaryKeys = ["runId", "entryKey"],
    indices = [Index("runId")]
)
data class WorkflowNotebookEntryEntity(
    val runId: String,
    /** 模型自己起的名字，共享层已收敛成小写、限长。 */
    val entryKey: String,
    val value: String,
    /** 最近一次写入者所属工作流与节点，供执行页溯源展示（子流程节点就是子节点名）。 */
    val workflowId: String,
    val nodeName: String,
    val createdAt: Long,
    val updatedAt: Long
)
