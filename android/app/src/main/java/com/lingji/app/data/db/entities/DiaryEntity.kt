package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 灵记日记：date 为被整理的那一天，本地日期 yyyy-MM-dd。 */
@Entity(tableName = "diary", indices = [Index("date", unique = true)])
data class DiaryEntity(
    @PrimaryKey val id: String,
    val date: String,
    val body: String,
    val summary: String,
    val createdAt: Long,
    val updatedAt: Long,
    /** 用户改过正文后旧摘要失效，下次 dream 只重生成摘要，不改正文。 */
    val summaryStale: Boolean = false,
    val editedAt: Long? = null,
    val revision: Int = 0
)
