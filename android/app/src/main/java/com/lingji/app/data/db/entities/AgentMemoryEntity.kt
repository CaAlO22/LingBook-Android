package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 助理长期记忆。category=profile / preference / event 的条目按类别常驻系统提示词
 * （见 shared/agent 的 MemoryResidency）；fact 条目不常驻，由 search_memory 按需检索。
 */
@Entity(tableName = "agent_memories")
data class AgentMemoryEntity(
    @PrimaryKey val id: String,
    val content: String,
    val category: String,
    val createdAt: Long,
    val updatedAt: Long
)