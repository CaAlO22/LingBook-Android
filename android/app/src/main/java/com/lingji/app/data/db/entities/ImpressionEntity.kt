package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 透明印象卡。永不回灌提示词、永不作为行动依据。 */
@Entity(
    tableName = "impressions",
    indices = [Index("weekKey"), Index("dismissed"), Index("createdAt")]
)
data class ImpressionEntity(
    @PrimaryKey val id: String,
    val text: String,
    /** 真实观察到的日记日期。 */
    val evidenceJson: String,
    val weekKey: String,
    val createdAt: Long,
    val updatedAt: Long,
    val dismissed: Boolean = false,
    val userCorrected: Boolean = false
)
