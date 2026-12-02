package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 助理长期记忆。category=profile 的条目即用户档案，
 * 每次组装系统提示词时全量注入；其余类别由 search_memory 按需检索。
 */
@Entity(tableName = "agent_memories")
data class AgentMemoryEntity(
    @PrimaryKey val id: String,
    val content: String,
    val category: String,
    val createdAt: Long,
    val updatedAt: Long
)