package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 助理定时通知。target=user 到点发系统通知；target=self 到点唤醒 agent 执行。
 * status：pending 待触发 / running 执行中 / done 已完成 / failed 执行失败 / cancelled 已取消。
 * self 通知受系统后台限制可能无法按时执行，保持 pending 的到期条目在下次打开应用时补执行。
 */
@Entity(tableName = "agent_notices")
data class AgentNoticeEntity(
    @PrimaryKey val id: String,
    val target: String,
    val content: String,
    val triggerAt: Long,
    val status: String,
    val result: String?,
    val createdAt: Long,
    val updatedAt: Long
)