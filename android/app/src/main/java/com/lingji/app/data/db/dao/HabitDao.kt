package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.HabitEntity

@Dao
interface HabitDao {
    @Query("SELECT * FROM habits WHERE updatedAt > :since")
    suspend fun updatedSince(since: Long): List<HabitEntity>

    @Query("DELETE FROM habits WHERE key = :id")
    suspend fun removeSynced(id: String)

    @Query("DELETE FROM habits")
    suspend fun clearSynced()

    @Query("SELECT * FROM habits ORDER BY score DESC, updatedAt DESC")
    suspend fun getAllOnce(): List<HabitEntity>

    @Query("SELECT * FROM habits WHERE status = 'active' ORDER BY score DESC, updatedAt DESC")
    suspend fun getActiveOnce(): List<HabitEntity>

    @Query("SELECT * FROM habits WHERE status = 'active' ORDER BY score DESC, updatedAt DESC LIMIT :limit")
    suspend fun getActiveTop(limit: Int): List<HabitEntity>

    @Query("SELECT * FROM habits WHERE status = 'active' AND needsRecheck = 1 ORDER BY score DESC")
    suspend fun getActiveNeedingRecheck(): List<HabitEntity>

    @Query("SELECT * FROM habits WHERE key = :key")
    suspend fun getByKey(key: String): HabitEntity?

    @Query("SELECT COUNT(*) FROM habits WHERE createdAt >= :since")
    suspend fun countCreatedSince(since: Long): Int

    @Query("UPDATE habits SET needsRecheck = 1, updatedAt = :updatedAt WHERE evidenceJson LIKE '%' || :date || '%'")
    suspend fun markNeedsRecheckByEvidenceDate(date: String, updatedAt: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(habit: HabitEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(habits: List<HabitEntity>)
}
