package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.ProfileClueEntity

@Dao
interface ProfileClueDao {
    @Query("SELECT * FROM profile_clues WHERE updatedAt > :since")
    suspend fun updatedSince(since: Long): List<ProfileClueEntity>

    @Query("DELETE FROM profile_clues WHERE id = :id")
    suspend fun removeSynced(id: String)

    @Query("DELETE FROM profile_clues")
    suspend fun clearSynced()

    @Query("SELECT * FROM profile_clues WHERE status = 'PENDING' ORDER BY createdAt DESC")
    suspend fun getPending(): List<ProfileClueEntity>

    @Query("SELECT * FROM profile_clues WHERE id = :id")
    suspend fun getById(id: String): ProfileClueEntity?

    @Query("SELECT COUNT(*) FROM profile_clues WHERE content = :content AND status = 'PENDING'")
    suspend fun countPendingByContent(content: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(clue: ProfileClueEntity)

    @Query("UPDATE profile_clues SET status = :status, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateStatus(id: String, status: String, updatedAt: Long): Int
}
