package com.lingji.app.data.db.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "home_messages",
    foreignKeys = [ForeignKey(
        entity = HomeConversationEntity::class,
        parentColumns = ["id"],
        childColumns = ["conversation_id"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("conversation_id"), Index("event_key", unique = true)]
)
data class HomeMessageEntity(
    @PrimaryKey val id: String,
    val conversation_id: String,
    val role: String,
    val content: String,
    val tool_calls_json: String?,
    val timestamp: Long,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = System.currentTimeMillis(),
    /** 消息树：父消息 id。用户消息指向上一回合末条 assistant；回合内行线性链；首条为 null。 */
    val parent_id: String? = null,
    /** 主动来源：PASSIVE / CHAT / URGENT / NOTICE（真·定时提醒） / CONFIRM（dream 待确认问句）；普通消息为空。 */
    @ColumnInfo(defaultValue = "''") val proactive_type: String = "",
    /** 主动级别：CHAT / URGENT / SYSTEM。 */
    @ColumnInfo(defaultValue = "''") val proactive_level: String = "",
    /** 跨 dream 稳定事件键，用于内容去重；普通消息为 null。 */
    val event_key: String? = null,
    /** 设备级已读时间，不参与云同步。 */
    @ColumnInfo(defaultValue = "0") val read_at: Long = 0
)
