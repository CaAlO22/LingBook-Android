package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 用户编辑/回滚日记的修订历史；只存设备本地，不参与云同步。 */
@Entity(
    tableName = "diary_revisions",
    indices = [Index("diaryId"), Index("diaryDate")]
)
data class DiaryRevisionEntity(
    @PrimaryKey val id: String,
    val diaryId: String,
    val diaryDate: String,
    val body: String,
    val summary: String,
    val kind: String,
    val createdAt: Long
)
