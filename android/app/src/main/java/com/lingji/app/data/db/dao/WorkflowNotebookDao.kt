package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.WorkflowNotebookEntryEntity

/**
 * 运行记事本：按 (runId, key) 覆盖写，按运行整体读，过期与孤立条目按运行状态清理。
 *
 * 清理条件刻意保守——正在运行或暂停等待回答的运行永不被动清理，
 * 只有已进入终态且久未更新的运行条目，以及运行记录本身已被删除的孤立条目才会删除。
 */
@Dao
interface WorkflowNotebookDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: WorkflowNotebookEntryEntity)

    @Query("SELECT * FROM workflow_notebook_entries WHERE runId = :runId AND entryKey = :key")
    suspend fun find(runId: String, key: String): WorkflowNotebookEntryEntity?

    @Query("SELECT * FROM workflow_notebook_entries WHERE runId = :runId ORDER BY updatedAt DESC, entryKey ASC")
    suspend fun entriesForRun(runId: String): List<WorkflowNotebookEntryEntity>

    @Query("DELETE FROM workflow_notebook_entries WHERE runId = :runId")
    suspend fun deleteByRun(runId: String)

    /**
     * 保留策略：删除「终态运行 + [before] 之前还在更新」的条目，以及找不到运行记录的孤立条目。
     * running / paused 运行即便超期也保留，避免把等待回答中的上下文清掉。
     */
    @Query(
        """
        DELETE FROM workflow_notebook_entries
        WHERE runId NOT IN (SELECT id FROM workflow_runs)
           OR (updatedAt < :before AND runId NOT IN
               (SELECT id FROM workflow_runs WHERE status IN ('running', 'paused')))
        """
    )
    suspend fun prune(before: Long)

    @Query("SELECT COUNT(*) FROM workflow_notebook_entries WHERE runId = :runId")
    suspend fun countForRun(runId: String): Int
}
