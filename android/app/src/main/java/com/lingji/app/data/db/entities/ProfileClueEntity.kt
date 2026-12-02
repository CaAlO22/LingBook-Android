package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** deep_sleep 的档案级线索；必须由用户确认后才写入 profile。 */
@Entity(
    tableName = "profile_clues",
    indices = [Index("status"), Index("createdAt")]
)
data class ProfileClueEntity(
    @PrimaryKey val id: String,
    val content: String,
    val evidenceJson: String,
    val status: String = "PENDING",
    val createdAt: Long,
    val updatedAt: Long
)
