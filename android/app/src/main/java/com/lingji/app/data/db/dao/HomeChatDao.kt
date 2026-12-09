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
import java.time.Instant
import java.time.ZoneId

@Dao
interface HomeChatDao {

    /** 旧的「助理动态」统一收件箱不再展示，主动消息改为按天独立会话。 */
    @Query("SELECT * FROM home_conversations WHERE id != 'agent-notice-inbox' ORDER BY updated_at DESC")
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

    /** Lingent 胶囊未读点：统计主动会话中的结构化主动消息，隐藏的旧收件箱不计入。 */
    @Query("SELECT COUNT(*) FROM home_messages WHERE conversation_id != 'agent-notice-inbox' AND proactive_type != '' AND read_at = 0 " +
        "AND NOT (role = 'system' AND COALESCE(event_key, '') GLOB 'notice:*' " +
        "AND COALESCE(event_key, '') GLOB '*:due')")
    fun observeUnreadProactiveCount(): Flow<Int>

    /** 打开 Lingent 页即清除主动消息未读，不要求当前会话切到对应会话。 */
    @Query("UPDATE home_messages SET read_at = :now WHERE conversation_id != 'agent-notice-inbox' AND proactive_type != '' AND read_at = 0")
    suspend fun markProactiveRead(now: Long): Int

    /**
     * 历史数据收口：dream 的待确认问句早期与真·定时提醒共用 `NOTICE`，界面把它标成「灵记 · 定时提醒」，
     * 用户误以为自己设过提醒。这里按各自写入时唯一使用的 `event_key` 前缀精确改判为 `CONFIRM`：
     * 待确认问句是 `confirm:日期:哈希`，定时提醒是 `notice:通知id:due|answer|failed`，互不重叠。
     *
     * 只按来源键改，绝不按内容批量刷 `NOTICE`——`NOTICE` 行里既有真提醒也有其汇报/失败行，
     * 误伤代价远大于收益。`event_key` 为空的更早期行无法区分，保留 `NOTICE` 不动。
     * 条件收敛后本句幂等（改完的行不再满足 `proactive_type = 'NOTICE'`），可每次启动执行。
     * 一并抬高 `updatedAt`，让改好的标签经云同步覆盖其它设备上的旧副本。返回受影响行数。
     */
    @Query("UPDATE home_messages SET proactive_type = 'CONFIRM', updatedAt = :now " +
        "WHERE proactive_type = 'NOTICE' AND event_key LIKE 'confirm:%'")
    suspend fun retagLegacyConfirmations(now: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: HomeMessageEntity)

    /** event_key 唯一索引去重；返回 Room 的 rowId，冲突时为 -1。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessageIgnore(message: HomeMessageEntity): Long

    /**
     * 主动消息按天写入独立会话，并按 event_key 去重。
     * 会话创建、消息插入与活动路径推进同事务；会话标题只在首次创建时写入。
     */
    @Transaction
    suspend fun appendProactiveMessage(message: HomeMessageEntity, title: String): Boolean {
        val conversationId = message.conversation_id
        val existing = getConversationById(conversationId)
        if (existing == null) {
            val now = System.currentTimeMillis()
            insertConversation(
                HomeConversationEntity(
                    id = conversationId,
                    title = title,
                    created_at = now,
                    updated_at = now
                )
            )
        }
        // 会话已存在但 leaf 为空（如云同步把 active_leaf_id 覆盖成 null）时不能写成新根：
        // 那会把整段历史变成兄弟分支，界面与导出只剩这一条之后的内容。
        val fallbackParent = existing?.let { it.active_leaf_id ?: getLastMessageId(conversationId) }
        val row = message.copy(parent_id = message.parent_id ?: fallbackParent)
        val inserted = insertMessageIgnore(row)
        if (inserted <= 0) return false
        updateConversationTitleAndLeaf(
            id = conversationId,
            title = existing?.title ?: title,
            updatedAt = row.updatedAt,
            leafId = row.id
        )
        return true
    }

    companion object {
        /** 主动会话按自然日分组：每天一个会话，避免上下文无限累积。 */
        fun proactiveConversationId(timestamp: Long): String =
            "proactive:" + Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).toLocalDate()

        fun proactiveConversationTitle(timestamp: Long): String {
            val date = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).toLocalDate()
            return "灵记 · ${date.monthValue}月${date.dayOfMonth}日"
        }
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

    /**
     * 只取最新一条的 id，不读正文：整表读取因超大行抛 CursorWindow 时用它兜底。
     *
     * 挂载点一旦退化成 null，这条消息就成了新根，整段历史变成兄弟分支，界面与导出只剩它之后的内容。
     * 因此凡是「会话里已经有消息」的场景，都必须先经这里确认会话真的为空，才允许写 null 父节点。
     */
    @Query("SELECT id FROM home_messages WHERE conversation_id = :conversationId ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLastMessageId(conversationId: String): String?

    /** 信息岛：只取消息 id（删除会话写墓碑用），避免把超大正文读进 CursorWindow。 */
    @Query("SELECT id FROM home_messages WHERE conversation_id = :conversationId")
    suspend fun getMessageIds(conversationId: String): List<String>

    // ── 信息岛：历史超大图片消息修复 ──
    // 旧版把多张无损 PNG 图片 base64 内联进 content，单行超过 CursorWindow（约 2MB）后
    // 任何整行读取都会抛异常，导致会话打不开、删不掉。以下查询都只投影必要列或分块读取。

    /** 全库正文超过阈值的消息 id；WHERE 中的 length() 在 SQLite 内部计算，不经过 CursorWindow。 */
    @Query("SELECT id FROM home_messages WHERE length(CAST(content AS BLOB)) > :thresholdBytes")
    suspend fun getOversizedMessageIds(thresholdBytes: Int): List<String>

    /** 指定会话内正文超过阈值的消息 id。 */
    @Query("SELECT id FROM home_messages WHERE conversation_id = :conversationId AND length(CAST(content AS BLOB)) > :thresholdBytes")
    suspend fun getOversizedMessageIdsInConversation(conversationId: String, thresholdBytes: Int): List<String>

    @Query("SELECT length(content) FROM home_messages WHERE id = :id")
    suspend fun getMessageContentLength(id: String): Int?

    /** 分块读取正文；单块长度远低于 CursorWindow 上限。 */
    @Query("SELECT substr(content, :start, :count) FROM home_messages WHERE id = :id")
    suspend fun readMessageContentChunk(id: String, start: Int, count: Int): String?

    @Query("UPDATE home_messages SET content = :content, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateMessageContent(id: String, content: String, updatedAt: Long)

    /** 跨会话按关键词搜索消息正文；conversationId 为 null 时搜索全部会话。 */
    @Query(
        "SELECT * FROM home_messages WHERE content LIKE :pattern ESCAPE '\\' " +
            "AND (:conversationId IS NULL OR conversation_id = :conversationId) " +
            "ORDER BY timestamp DESC LIMIT :limit"
    )
    suspend fun searchMessages(pattern: String, conversationId: String?, limit: Int): List<HomeMessageEntity>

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
