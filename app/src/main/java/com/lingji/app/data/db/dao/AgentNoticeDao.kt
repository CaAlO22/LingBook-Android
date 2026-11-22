package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.AgentNoticeEntity

@Dao
interface AgentNoticeDao {

    @Query("SELECT * FROM agent_notices WHERE id = :id")
    suspend fun getByIdOnce(id: String): AgentNoticeEntity?

    @Query("SELECT * FROM agent_notices WHERE status = 'pending' ORDER BY triggerAt ASC")
    suspend fun getPendingOnce(): List<AgentNoticeEntity>

    @Query("SELECT * FROM agent_notices WHERE status = 'pending' AND target = 'self' AND triggerAt <= :now ORDER BY triggerAt ASC")
    suspend fun getDueSelfOnce(now: Long): List<AgentNoticeEntity>

    @Query("SELECT * FROM agent_notices ORDER BY createdAt DESC LIMIT :limit")
    suspend fun getRecentOnce(limit: Int): List<AgentNoticeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(notice: AgentNoticeEntity)

    @Query("UPDATE agent_notices SET status = :status, result = :result, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateStatus(id: String, status: String, result: String?, updatedAt: Long)

    @Query("DELETE FROM agent_notices WHERE id = :id")
    suspend fun deleteById(id: String)
}