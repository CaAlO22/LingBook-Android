package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Query

/** dream 增量聚合只读查询；统一按 updatedAt/timestamp 水位线取数。 */
@Dao
interface DreamContentDao {
    @Query("SELECT id, title || char(10) || aggregatedNote || char(10) || studyPlan AS text, updatedAt FROM subjects WHERE updatedAt > :since AND updatedAt <= :snapshotAt ORDER BY updatedAt ASC")
    suspend fun subjectsSince(since: Long, snapshotAt: Long): List<DreamSubjectRow>

    @Query("SELECT id, title || char(10) || content AS text, updatedAt FROM notebook_pages WHERE updatedAt > :since AND updatedAt <= :snapshotAt ORDER BY updatedAt ASC")
    suspend fun pagesSince(since: Long, snapshotAt: Long): List<DreamTextRow>

    @Query("SELECT id, content AS text, updatedAt FROM fragments WHERE updatedAt > :since AND updatedAt <= :snapshotAt ORDER BY updatedAt ASC")
    suspend fun fragmentsSince(since: Long, snapshotAt: Long): List<DreamTextRow>

    @Query("SELECT id, content AS text, updatedAt FROM todo_items WHERE updatedAt > :since AND updatedAt <= :snapshotAt ORDER BY updatedAt ASC")
    suspend fun todosSince(since: Long, snapshotAt: Long): List<DreamTextRow>

    @Query("SELECT id, content AS text, updatedAt FROM home_messages WHERE updatedAt > :since AND updatedAt <= :snapshotAt AND role IN ('user','assistant') AND conversation_id != 'agent-notice-inbox' AND conversation_id NOT LIKE 'proactive:%' ORDER BY updatedAt ASC")
    suspend fun messagesSince(since: Long, snapshotAt: Long): List<DreamTextRow>

    @Query("SELECT id, name || char(10) || description AS text, updatedAt FROM agent_workflows WHERE updatedAt > :since AND updatedAt <= :snapshotAt ORDER BY updatedAt ASC")
    suspend fun workflowsSince(since: Long, snapshotAt: Long): List<DreamTextRow>

    @Query("SELECT id, status || char(10) || handoff || char(10) || input AS text, updatedAt FROM workflow_runs WHERE updatedAt > :since AND updatedAt <= :snapshotAt ORDER BY updatedAt ASC")
    suspend fun workflowRunsSince(since: Long, snapshotAt: Long): List<DreamTextRow>

    @Query("SELECT id, content AS text, timestamp AS updatedAt FROM workflow_run_messages WHERE timestamp > :since AND timestamp <= :snapshotAt ORDER BY timestamp ASC")
    suspend fun workflowMessagesSince(since: Long, snapshotAt: Long): List<DreamTextRow>

    /** 首页碎片没有 updatedAt，创建时间戳即其内容时间；主动消息不参与 dream 水位。 */
    @Query("SELECT id, content AS text, COALESCE(timestamp, 0) AS updatedAt FROM home_fragments WHERE COALESCE(timestamp, 0) > :since AND COALESCE(timestamp, 0) <= :snapshotAt ORDER BY timestamp ASC")
    suspend fun homeFragmentsSince(since: Long, snapshotAt: Long): List<DreamTextRow>

    @Query("SELECT MAX(ts) FROM (SELECT updatedAt AS ts FROM subjects UNION ALL SELECT updatedAt FROM notebook_pages UNION ALL SELECT updatedAt FROM fragments UNION ALL SELECT updatedAt FROM todo_items UNION ALL SELECT updatedAt FROM home_messages WHERE conversation_id != 'agent-notice-inbox' AND conversation_id NOT LIKE 'proactive:%' UNION ALL SELECT timestamp FROM home_fragments UNION ALL SELECT updatedAt FROM agent_workflows UNION ALL SELECT updatedAt FROM workflow_runs UNION ALL SELECT timestamp FROM workflow_run_messages)")
    suspend fun latestContentAt(): Long?

    @Query("SELECT title || char(10) || aggregatedNote || char(10) || studyPlan AS text FROM subjects WHERE updatedAt > :since")
    suspend fun recentSubjectText(since: Long): List<DreamTextOnlyRow>

    @Query("SELECT title || char(10) || content AS text FROM notebook_pages WHERE updatedAt > :since")
    suspend fun recentPageText(since: Long): List<DreamTextOnlyRow>

    @Query("SELECT content AS text FROM fragments WHERE updatedAt > :since")
    suspend fun recentFragmentText(since: Long): List<DreamTextOnlyRow>

    @Query("SELECT content AS text FROM todo_items WHERE updatedAt > :since")
    suspend fun recentTodoText(since: Long): List<DreamTextOnlyRow>

    @Query("SELECT content AS text FROM home_messages WHERE updatedAt > :since AND role IN ('user','assistant') AND conversation_id != 'agent-notice-inbox' AND conversation_id NOT LIKE 'proactive:%'")
    suspend fun recentMessageText(since: Long): List<DreamTextOnlyRow>
}

data class DreamSubjectRow(val id: String, val text: String, val updatedAt: Long)
data class DreamTextRow(val id: String, val text: String, val updatedAt: Long)
data class DreamTextOnlyRow(val text: String)
