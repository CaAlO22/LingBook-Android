package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 习惯变更审计：create/touch/revise/retire/merge/lifecycle 均留痕。 */
@Entity(
    tableName = "habit_audit",
    indices = [Index("habitKey"), Index("createdAt")]
)
data class HabitAuditEntity(
    @PrimaryKey val id: String,
    val habitKey: String,
    val action: String,
    val actor: String,
    val beforeScore: Double?,
    val afterScore: Double?,
    val beforeStatus: String?,
    val afterStatus: String?,
    val evidenceDate: String?,
    val detail: String,
    val createdAt: Long
)
