package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.ImpressionEntity

@Dao
interface ImpressionDao {
    @Query("SELECT * FROM impressions WHERE updatedAt > :since")
    suspend fun updatedSince(since: Long): List<ImpressionEntity>

    @Query("DELETE FROM impressions WHERE id = :id")
    suspend fun removeSynced(id: String)

    @Query("DELETE FROM impressions")
    suspend fun clearSynced()

    @Query("SELECT * FROM impressions WHERE id = :id")
    suspend fun getById(id: String): ImpressionEntity?

    @Query("SELECT * FROM impressions WHERE dismissed = 0 ORDER BY createdAt DESC LIMIT 1")
    suspend fun getLatestActive(): ImpressionEntity?

    @Query("SELECT COUNT(*) FROM impressions WHERE weekKey = :weekKey")
    suspend fun countForWeek(weekKey: String): Int

    @Query("SELECT COUNT(*) FROM impressions WHERE createdAt >= :since")
    suspend fun countSince(since: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(impression: ImpressionEntity)

    @Query("UPDATE impressions SET dismissed = 1, updatedAt = :updatedAt WHERE id = :id")
    suspend fun dismiss(id: String, updatedAt: Long): Int

    @Query("UPDATE impressions SET text = :text, userCorrected = 1, updatedAt = :updatedAt WHERE id = :id")
    suspend fun correct(id: String, text: String, updatedAt: Long): Int
}
