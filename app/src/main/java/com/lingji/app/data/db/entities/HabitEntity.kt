package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 习惯条目。模型只提案，分数、证据、生命周期与审计均由应用维护。 */
@Entity(
    tableName = "habits",
    indices = [Index("status"), Index("lastSeen"), Index("createdAt")]
)
data class HabitEntity(
    @PrimaryKey val key: String,
    val statement: String,
    val triggerJson: String,
    val score: Double,
    val firstSeen: String,
    val lastSeen: String,
    val status: String,
    /** 日记日期 yyyy-MM-dd，只保留最近 12 个供审计。 */
    val evidenceJson: String,
    /** 累计证据日数，不随 12 条审计窗口截断。 */
    val supportDays: Int = 0,
    val belowSince: String? = null,
    val revivedAt: String? = null,
    val decayAppliedDays: Int = 0,
    val needsRecheck: Boolean = false,
    val statementHistoryJson: String = "[]",
    val createdAt: Long = 0,
    /** 兼容 v33 列；新生命周期使用 decayAppliedDays，不再按此字段重复衰减。 */
    val lastDecayDate: String = "",
    val updatedAt: Long
)
