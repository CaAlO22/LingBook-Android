package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.AgentNoticeEntity

@Dao
interface AgentNoticeDao {
    @Query("DELETE FROM agent_notices WHERE status = 'pending' AND (id LIKE 'say:%' OR id LIKE 'urgent:%')")
    suspend fun clearPendingSay()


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

    /** 只允许当前执行者结束自己的 running 任务，避免旧任务覆盖新状态。 */
    @Query("UPDATE agent_notices SET status = :status, result = :result, updatedAt = :updatedAt WHERE id = :id AND status = 'running'")
    suspend fun completeRunning(id: String, status: String, result: String?, updatedAt: Long): Int

    /** 普通 user 通知的原子认领，防止恢复轨与闹钟轨重复通知。 */
    @Query("UPDATE agent_notices SET status = 'done', result = NULL, updatedAt = :now WHERE id = :id AND status = 'pending'")
    suspend fun claimDone(id: String, now: Long): Int

    /** 原子认领：只有 pending 才能转为 running，返回 1 表示本次认领成功。 */
    @Query("UPDATE agent_notices SET status = 'running', result = NULL, updatedAt = :now WHERE id = :id AND status = 'pending'")
    suspend fun claimRunning(id: String, now: Long): Int

    @Query("SELECT * FROM agent_notices WHERE status = 'running' AND updatedAt < :cutoff")
    suspend fun getStaleRunningOnce(cutoff: Long): List<AgentNoticeEntity>

    @Query("DELETE FROM agent_notices WHERE id = :id")
    suspend fun deleteById(id: String)
}