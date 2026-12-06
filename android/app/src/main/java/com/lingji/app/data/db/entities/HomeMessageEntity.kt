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
    @ColumnInfo(defaultValue = "0") val read_at: Long = 0,
    /**
     * 本轮 `web_search` 被回答引用到的链接（共享层 `WebCitations.encode` 的 JSON）。
     * 没搜索或没有可信链接时为 null，与旧数据同形；界面据此不显示引用段。
     */
    val citations_json: String? = null,
    /** 本轮实测的思考毫秒数（共享层 AgentTurnTrace）；未开启思考为 0，界面不显示这一行。 */
    @ColumnInfo(defaultValue = "0") val thinking_ms: Long = 0
)
