package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.lingji.app.data.db.entities.DiaryRevisionEntity

@Dao
interface DiaryRevisionDao {
    @Insert
    suspend fun insert(revision: DiaryRevisionEntity)

    @Query("SELECT * FROM diary_revisions WHERE diaryId = :diaryId ORDER BY createdAt DESC")
    suspend fun getForDiary(diaryId: String): List<DiaryRevisionEntity>

    @Query("SELECT * FROM diary_revisions WHERE diaryDate = :date ORDER BY createdAt DESC")
    suspend fun getForDate(date: String): List<DiaryRevisionEntity>
}
