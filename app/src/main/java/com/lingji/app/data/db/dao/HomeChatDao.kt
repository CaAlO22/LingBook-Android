package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.HomeFragmentEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface HomeChatDao {

    @Query("SELECT * FROM home_conversations ORDER BY updated_at DESC")
    fun getConversations(): Flow<List<HomeConversationEntity>>

    @Query("SELECT * FROM home_conversations WHERE id = :id")
    suspend fun getConversationById(id: String): HomeConversationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertConversation(conversation: HomeConversationEntity)

    /**
     * 云同步专用：纯 UPDATE，不触发 INSERT OR REPLACE 的行删除，
     * 避免外键 CASCADE 误删该会话的本地消息。返回受影响行数。
     */
    @Query("UPDATE home_conversations SET title = :title, created_at = :createdAt, updated_at = :updatedAt, active_leaf_id = :activeLeafId WHERE id = :id")
    suspend fun updateConversationFull(id: String, title: String, createdAt: Long, updatedAt: Long, activeLeafId: String?): Int

    @Query("UPDATE home_conversations SET title = :title, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateConversationTimestamp(id: String, title: String, updatedAt: Long)

    /** 消息树：切换/推进活动路径末端。 */
    @Query("UPDATE home_conversations SET active_leaf_id = :leafId, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateConversationLeaf(id: String, leafId: String?, updatedAt: Long)

    /** 消息树：回合落库时一并更新标题与活动路径末端。 */
    @Query("UPDATE home_conversations SET title = :title, updated_at = :updatedAt, active_leaf_id = :leafId WHERE id = :id")
    suspend fun updateConversationTitleAndLeaf(id: String, title: String, updatedAt: Long, leafId: String?)

    @Query("DELETE FROM home_conversations WHERE id = :id")
    suspend fun deleteConversation(id: String)

    @Query("SELECT * FROM home_messages WHERE conversation_id = :conversationId ORDER BY timestamp ASC")
    fun getMessages(conversationId: String): Flow<List<HomeMessageEntity>>

    /** Lingent 胶囊未读点：只统计助理动态中有结构化来源的主动消息。 */
    @Query("SELECT COUNT(*) FROM home_messages WHERE conversation_id = 'agent-notice-inbox' AND proactive_type != '' AND read_at = 0")
    fun observeUnreadProactiveCount(): Flow<Int>

    /** 打开 Lingent 页即清除主动消息未读，不要求当前会话切到助理动态。 */
    @Query("UPDATE home_messages SET read_at = :now WHERE conversation_id = 'agent-notice-inbox' AND proactive_type != '' AND read_at = 0")
    suspend fun markProactiveRead(now: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: HomeMessageEntity)

    /** event_key 唯一索引去重；返回 Room 的 rowId，冲突时为 -1。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessageIgnore(message: HomeMessageEntity): Long

    /**
     * 主动消息统一写入助理动态，并按 event_key 去重。会话创建、消息插入与活动路径推进同事务。
     */
    @Transaction
    suspend fun appendProactiveMessageIfAbsent(message: HomeMessageEntity, inboxTitle: String): Boolean {
        val now = System.currentTimeMillis()
        val existing = getConversationById(NoticeInboxConversationId)
        if (existing == null) {
            insertConversation(
                HomeConversationEntity(
                    id = NoticeInboxConversationId,
                    title = inboxTitle,
                    created_at = now,
                    updated_at = now
                )
            )
        }
        val row = message.copy(parent_id = message.parent_id ?: existing?.active_leaf_id)
        val inserted = insertMessageIgnore(row)
        if (inserted <= 0) return false
        updateConversationTitleAndLeaf(
            id = NoticeInboxConversationId,
            title = inboxTitle,
            updatedAt = row.updatedAt,
            leafId = row.id
        )
        return true
    }

    companion object {
        const val NoticeInboxConversationId = "agent-notice-inbox"
    }

    /** 消息树：插入消息与推进活动 leaf 必须同事务，避免进程中断后新消息被旧路径隐藏。 */
    @Transaction
    suspend fun insertMessageAndAdvanceLeaf(message: HomeMessageEntity) {
        insertMessage(message)
        updateConversationLeaf(message.conversation_id, message.id, message.updatedAt)
    }

    /** 消息树：整回合落库并更新标题/活动 leaf，任一步失败都不留下半成品。 */
    @Transaction
    suspend fun insertMessagesAndAdvanceLeaf(
        messages: List<HomeMessageEntity>,
        conversationId: String,
        title: String,
        updatedAt: Long,
        leafId: String?
    ) {
        insertMessages(messages)
        updateConversationTitleAndLeaf(conversationId, title, updatedAt, leafId)
    }

    @Query("INSERT OR REPLACE INTO home_messages (id, conversation_id, role, content, tool_calls_json, timestamp, updatedAt, parent_id) VALUES (:id, :conversationId, :role, :content, :toolCallsJson, :timestamp, :updatedAt, :parentId)")
    suspend fun insertMessageRaw(
        id: String,
        conversationId: String,
        role: String,
        content: String,
        toolCallsJson: String?,
        timestamp: Long,
        updatedAt: Long,
        parentId: String? = null
    )

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessages(messages: List<HomeMessageEntity>)

    @Query("DELETE FROM home_messages WHERE conversation_id = :conversationId")
    suspend fun deleteMessagesByConversation(conversationId: String)

    @Query("DELETE FROM home_messages WHERE id = :id")
    suspend fun deleteMessageById(id: String)

    /** 消息树：删除消息子树（节点 + 全部后代）。 */
    @Query("DELETE FROM home_messages WHERE id IN (:ids)")
    suspend fun deleteMessagesByIds(ids: List<String>)

    // ── 云同步 ──

    @Query("SELECT * FROM home_conversations")
    suspend fun getConversationsOnce(): List<HomeConversationEntity>

    @Query("SELECT * FROM home_conversations WHERE updated_at > :since")
    suspend fun getConversationsUpdatedSince(since: Long): List<HomeConversationEntity>

    @Query("SELECT * FROM home_messages")
    suspend fun getAllMessagesOnce(): List<HomeMessageEntity>

    @Query("SELECT * FROM home_messages WHERE updatedAt > :since")
    suspend fun getMessagesUpdatedSince(since: Long): List<HomeMessageEntity>

    @Query("SELECT * FROM home_messages WHERE conversation_id = :conversationId")
    suspend fun getMessagesOnce(conversationId: String): List<HomeMessageEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM home_messages WHERE conversation_id = :id LIMIT 1)")
    suspend fun conversationHasMessages(id: String): Boolean

    @Query("SELECT * FROM home_messages WHERE id = :id LIMIT 1")
    suspend fun getMessageById(id: String): HomeMessageEntity?

    @Query("SELECT * FROM home_messages WHERE event_key = :eventKey LIMIT 1")
    suspend fun getMessageByEventKey(eventKey: String): HomeMessageEntity?

    /** 覆盖本地恢复前清空会话数据；先删消息再删会话，避免外键级联与顺序依赖。 */
    @Query("DELETE FROM home_messages")
    suspend fun deleteAllMessages()

    @Query("DELETE FROM home_conversations")
    suspend fun deleteAllConversations()

    // ── Home fragments ──

    @Query("SELECT * FROM home_fragments ORDER BY position ASC")
    fun getFragments(): Flow<List<HomeFragmentEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFragment(fragment: HomeFragmentEntity)

    @Query("DELETE FROM home_fragments WHERE id = :id")
    suspend fun deleteFragment(id: Long)

    @Query("DELETE FROM home_fragments")
    suspend fun clearAllFragments()
}
