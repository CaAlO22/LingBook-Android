package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 手机操控工作流：自然语言步骤的经验沉淀，由 agent 逐节点解释执行。 */
@Entity(tableName = "agent_workflows")
data class AgentWorkflowEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val createdAt: Long,
    val updatedAt: Long
)