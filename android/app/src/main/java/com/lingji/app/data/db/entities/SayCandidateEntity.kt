package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 想说候选池。level=CHAT 受每日额度与免打扰约束；URGENT 无额度、穿透免打扰。
 * status：POOL / SCHEDULED / BLOCKED / RETRY_WAIT / SENT / VOID。
 */
@Entity(
    tableName = "say_candidates",
    indices = [Index("eventKey", unique = true), Index("status")]
)
data class SayCandidateEntity(
    @PrimaryKey val id: String,
    val content: String,
    val level: String,
    val eventKey: String,
    val score: Int,
    val createdAt: Long,
    val expiresAt: Long,
    val deliverAt: Long,
    val status: String,
    val noticeId: String? = null,
    /** 被免打扰拦截时所在的本地日期，用于午夜规则。 */
    val blockedDay: String? = null,
    val updatedAt: Long
)
