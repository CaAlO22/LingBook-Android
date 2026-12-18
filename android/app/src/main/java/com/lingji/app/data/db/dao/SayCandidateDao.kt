package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.SayCandidateEntity

@Dao
interface SayCandidateDao {
    @Query("DELETE FROM say_candidates WHERE status IN ('POOL','SCHEDULED','BLOCKED','RETRY_WAIT')")
    suspend fun clearActive()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun restore(rows: List<SayCandidateEntity>)

    @Query("SELECT * FROM say_candidates ORDER BY createdAt DESC")
    suspend fun getAllOnce(): List<SayCandidateEntity>

    @Query("SELECT * FROM say_candidates WHERE id = :id")
    suspend fun getById(id: String): SayCandidateEntity?

    @Query("SELECT * FROM say_candidates WHERE eventKey = :eventKey LIMIT 1")
    suspend fun getByEventKey(eventKey: String): SayCandidateEntity?

    @Query("SELECT * FROM say_candidates WHERE status IN ('POOL','SCHEDULED','BLOCKED','RETRY_WAIT') AND expiresAt > :now ORDER BY score DESC, createdAt ASC")
    suspend fun getActiveOnce(now: Long): List<SayCandidateEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(candidate: SayCandidateEntity): Long

    @Query("UPDATE say_candidates SET status = :status, noticeId = :noticeId, deliverAt = :deliverAt, blockedDay = :blockedDay, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateState(
        id: String,
        status: String,
        noticeId: String?,
        deliverAt: Long,
        blockedDay: String?,
        updatedAt: Long
    ): Int

    @Query("UPDATE say_candidates SET status = 'VOID', updatedAt = :updatedAt WHERE id = :id AND status IN ('POOL','SCHEDULED','BLOCKED','RETRY_WAIT')")
    suspend fun voidCandidate(id: String, updatedAt: Long): Int

    @Query("UPDATE say_candidates SET status = 'VOID', updatedAt = :updatedAt WHERE status IN ('POOL','SCHEDULED','BLOCKED','RETRY_WAIT') AND expiresAt <= :now")
    suspend fun expire(now: Long, updatedAt: Long): Int
}
