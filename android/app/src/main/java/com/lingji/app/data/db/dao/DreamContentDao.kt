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

    /**
     * 待办素材额外带上完成状态与完成时刻：dream 要把「用户什么时候勾掉的」写进条目。
     * 其余表共用 [DreamTextRow]，这里单独一个行类型，不去污染通用形状。
     */
    @Query("SELECT id, content AS text, updatedAt, isDone, completedAt FROM todo_items WHERE updatedAt > :since AND updatedAt <= :snapshotAt ORDER BY updatedAt ASC")
    suspend fun todosSince(since: Long, snapshotAt: Long): List<DreamTodoRow>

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

    /**
     * 近期已写过的待确认问句，供 dream 跨天冷却去重（同一件事换个日期也会生成新的 event_key）。
     * 按 `event_key LIKE 'confirm:%'` 取而不是按 proactive_type：早期问句与定时提醒共用过 `NOTICE`，
     * 启动时的 HomeChatDao.retagLegacyConfirmations 才把它们改判成 `CONFIRM`，前缀从写入起就稳定。
     */
    @Query("SELECT content FROM home_messages WHERE event_key LIKE 'confirm:%' AND timestamp > :since " +
        "ORDER BY timestamp DESC LIMIT :limit")
    suspend fun confirmContentsSince(since: Long, limit: Int): List<String>
}

data class DreamSubjectRow(val id: String, val text: String, val updatedAt: Long)
data class DreamTextRow(val id: String, val text: String, val updatedAt: Long)
data class DreamTextOnlyRow(val text: String)

/** 待办行：completedAt = 0 表示没有完成时刻（未完成、取消过勾选、或迁移前的历史行）。 */
data class DreamTodoRow(
    val id: String,
    val text: String,
    val updatedAt: Long,
    val isDone: Boolean,
    val completedAt: Long
)
