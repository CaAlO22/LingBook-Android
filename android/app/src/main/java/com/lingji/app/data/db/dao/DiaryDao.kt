package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.DiaryEntity

@Dao
interface DiaryDao {
    @Query("SELECT * FROM diary WHERE updatedAt > :since ORDER BY updatedAt ASC")
    suspend fun getUpdatedSince(since: Long): List<DiaryEntity>

    @Query("DELETE FROM diary")
    suspend fun deleteAll()

    @Query("SELECT * FROM diary ORDER BY date DESC")
    suspend fun getAllOnce(): List<DiaryEntity>

    @Query("SELECT * FROM diary ORDER BY date DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<DiaryEntity>

    @Query("SELECT * FROM diary WHERE date >= :sinceDate ORDER BY date ASC")
    suspend fun getSinceDate(sinceDate: String): List<DiaryEntity>

    @Query("SELECT * FROM diary WHERE summaryStale = 1 ORDER BY date ASC")
    suspend fun getStaleSummaries(): List<DiaryEntity>

    @Query("SELECT * FROM diary WHERE id = :id")
    suspend fun getById(id: String): DiaryEntity?

    @Query("SELECT * FROM diary WHERE date = :date LIMIT 1")
    suspend fun getByDate(date: String): DiaryEntity?

    @Query("SELECT * FROM diary WHERE date IN (:dates) ORDER BY date ASC")
    suspend fun getByDates(dates: List<String>): List<DiaryEntity>

    @Query("SELECT * FROM diary WHERE (:date IS NULL OR date = :date) AND (:keyword IS NULL OR body LIKE '%' || :keyword || '%' OR summary LIKE '%' || :keyword || '%') ORDER BY date DESC")
    suspend fun query(date: String?, keyword: String?): List<DiaryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: DiaryEntity)

    @Query("UPDATE diary SET summary = :summary, summaryStale = 0, updatedAt = :updatedAt WHERE id = :id AND summaryStale = 1")
    suspend fun regenerateSummary(id: String, summary: String, updatedAt: Long): Int

    @Query("UPDATE diary SET summary = '', summaryStale = 1, updatedAt = :updatedAt WHERE id = :id")
    suspend fun clearSummary(id: String, updatedAt: Long): Int

    @Query("DELETE FROM diary WHERE id = :id")
    suspend fun deleteById(id: String): Int
}
