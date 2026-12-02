package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "home_conversations")
data class HomeConversationEntity(
    @PrimaryKey val id: String,
    val title: String,
    val created_at: Long,
    val updated_at: Long,
    /** 消息树：当前活动路径末端消息 id；null 时回退到时间序最后一条。 */
    val active_leaf_id: String? = null
)
