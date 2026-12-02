package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.WorkflowRunEntity
import com.lingji.app.data.db.entities.WorkflowRunMessageEntity

@Dao
interface WorkflowRunDao {

    @Query("SELECT * FROM workflow_runs WHERE id = :id")
    suspend fun getByIdOnce(id: String): WorkflowRunEntity?

    @Query("SELECT * FROM workflow_runs WHERE status IN ('running', 'paused') ORDER BY updatedAt DESC")
    suspend fun getActiveOnce(): List<WorkflowRunEntity>

    @Query("SELECT * FROM workflow_runs ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun getRecentOnce(limit: Int): List<WorkflowRunEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(run: WorkflowRunEntity)

    @Query("UPDATE workflow_runs SET currentNodeIndex = :nodeIndex, currentNodeName = :nodeName, handoff = :handoff, status = :status, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateProgress(id: String, nodeIndex: Int, nodeName: String, handoff: String, status: String, updatedAt: Long)

    @Query("UPDATE workflow_runs SET status = 'paused', pendingQuestion = :question, pendingImage = :image, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setPaused(id: String, question: String, image: String?, updatedAt: Long)

    @Query("UPDATE workflow_runs SET visitCount = :count, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateVisitCount(id: String, count: Int, updatedAt: Long)

    @Query("UPDATE workflow_runs SET status = :status, pendingQuestion = NULL, pendingImage = NULL, updatedAt = :updatedAt WHERE id = :id")
    suspend fun finish(id: String, status: String, updatedAt: Long)

    @Query("DELETE FROM workflow_runs WHERE id = :id")
    suspend fun deleteById(id: String)

    // ── 留言 ──

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: WorkflowRunMessageEntity)

    @Query("SELECT * FROM workflow_run_messages WHERE runId = :runId ORDER BY timestamp ASC")
    suspend fun getMessagesOnce(runId: String): List<WorkflowRunMessageEntity>

    @Query("DELETE FROM workflow_run_messages WHERE runId = :runId")
    suspend fun deleteMessagesByRun(runId: String)
}