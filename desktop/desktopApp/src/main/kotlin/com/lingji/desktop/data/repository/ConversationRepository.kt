package com.lingji.desktop.data.repository

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.conversation.ChatContextPolicy
import com.lingji.agent.search.WebCitation
import com.lingji.agent.search.WebCitations
import com.lingji.agent.workflow.WorkflowCompletionReport
import com.lingji.desktop.data.db.LingjiDesktopDb
import java.sql.Connection
import java.util.UUID

data class DesktopConversation(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val activeLeafId: String?,
)

data class DesktopMessage(
    val id: String,
    val conversationId: String,
    val role: String,
    val content: String,
    val timestamp: Long,
    val parentId: String?,
    val toolCallsJson: String? = null,
    /** 本轮 `web_search` 被回答引用到的链接；没搜索为空（与旧数据同形）。 */
    val citations: List<WebCitation> = emptyList(),
    /** 本轮实测思考毫秒数；0 表示没开启思考，界面不显示「思考 xx 秒」。 */
    val thinkingMs: Long = 0L,
    val proactiveSource: String = "",
    val eventKey: String? = null,
)

/** 对话消息树；同步 JSON 原地补丁，绝不以 UI 数据类重建既有行。所有变更使用同一数据库事务。 */
class ConversationRepository(private val db: LingjiDesktopDb) {
    fun conversations(): List<DesktopConversation> = db.read { c ->
        c.createStatement().use { st ->
            st.executeQuery("SELECT id, updatedAt, data FROM home_conversations ORDER BY updatedAt DESC, id").use { rs ->
                buildList {
                    while (rs.next()) {
                        add(conversationValue(rs.getString(1), rs.getLong(2), parse(rs.getString(3))))
                    }
                }
            }
        }
    }

    fun conversation(id: String): DesktopConversation? = db.read { c ->
        conversationRow(c, id)?.let { conversationValue(id, it.updatedAt, it.json) }
    }

    fun messages(conversationId: String): List<DesktopMessage> = db.read { messages(it, conversationId) }

    fun create(title: String): DesktopConversation = db.write { c ->
        val id = UUID.randomUUID().toString()
        val now = nextTimestamp(c)
        val json = JsonObject().apply {
            addProperty("id", id)
            addProperty("title", title)
            addProperty("created_at", now)
            addProperty("updated_at", now)
            addProperty("active_leaf_id", null as String?)
        }
        c.prepareStatement("INSERT INTO home_conversations(id, updatedAt, data) VALUES(?, ?, ?)").use { ps ->
            ps.setString(1, id)
            ps.setLong(2, now)
            ps.setString(3, json.toString())
            ps.executeUpdate()
        }
        conversationValue(id, now, json)
    }

    /** 编辑 user 时传旧 user 的 parentId；重试时传原 user 的 id，旧支不覆盖。 */
    fun append(
        conversationId: String,
        role: String,
        content: String,
        parentId: String?,
        toolCallsJson: String? = null,
        citationsJson: String? = null,
        thinkingMs: Long = 0L,
    ): DesktopMessage = db.write { c ->
        val row = requireConversation(c, conversationId)
        val all = messages(c, conversationId)
        requireValidParent(all, parentId)
        val now = nextTimestamp(c, all.maxOfOrNull { it.timestamp } ?: 0L)
        val message = insertMessage(c, conversationId, role, content, parentId, toolCallsJson, now, citationsJson, thinkingMs)
        row.json.addProperty("active_leaf_id", message.id)
        updateConversation(c, conversationId, row.json, Math.addExact(now, 1L))
        message
    }

    /** 整回合线性落库，仅在全部插入成功后推进一次 leaf；空回合不修改会话。 */
    fun appendTurn(
        conversationId: String,
        parentId: String?,
        entries: List<Pair<String, String>>,
        /** 末条（本轮回答）的引用 JSON 与实测思考用时，来自共享层 AgentTurnSummary。 */
        assistantCitationsJson: String? = null,
        assistantThinkingMs: Long = 0L,
    ): List<DesktopMessage> = db.write { c ->
        val row = requireConversation(c, conversationId)
        val all = messages(c, conversationId)
        requireValidParent(all, parentId)
        if (entries.isEmpty()) return@write emptyList()
        val firstTime = nextTimestamp(c, all.maxOfOrNull { it.timestamp } ?: 0L)
        var parent = parentId
        val lastIndex = entries.lastIndex
        val inserted = entries.mapIndexed { index, (role, content) ->
            // 引用/思考用时属于这一回合的回答，只挂到末条，中途发言与工具行不带
            val tail = index == lastIndex
            insertMessage(
                c, conversationId, role, content, parent, null, Math.addExact(firstTime, index.toLong()),
                if (tail) assistantCitationsJson else null,
                if (tail) assistantThinkingMs else 0L
            )
                .also { parent = it.id }
        }
        row.json.addProperty("active_leaf_id", parent)
        updateConversation(c, conversationId, row.json, Math.addExact(inserted.last().timestamp, 1L))
        inserted
    }

    fun rename(id: String, title: String) {
        db.write { c ->
            val row = requireConversation(c, id)
            row.json.addProperty("title", title)
            updateConversation(c, id, row.json, nextTimestamp(c))
        }
    }

    fun setLeaf(id: String, leafId: String?) {
        db.write { c ->
            val row = requireConversation(c, id)
            requireValidParent(messages(c, id), leafId)
            row.json.addProperty("active_leaf_id", leafId)
            updateConversation(c, id, row.json, nextTimestamp(c))
        }
    }

    /** 越界或消息已被同步删除时不切换；非 user 按整回合选择版本。 */
    fun switchVersion(conversationId: String, messageId: String, delta: Int) {
        db.write { c ->
            val row = conversationRow(c, conversationId) ?: return@write
            val all = messages(c, conversationId)
            val start = turnStart(all, messageId) ?: return@write
            val versions = siblings(all, messageId)
            val index = versions.indexOfFirst { it.id == start.id }
            val targetIndex = index.toLong() + delta.toLong()
            if (index < 0 || targetIndex !in 0L until versions.size.toLong() || delta == 0) return@write
            val leaf = latestLeaf(all, versions[targetIndex.toInt()].id) ?: return@write
            requireValidParent(all, leaf)
            row.json.addProperty("active_leaf_id", leaf)
            updateConversation(c, conversationId, row.json, nextTimestamp(c))
        }
    }

    fun deleteConversation(id: String) {
        db.write { c ->
            if (conversationRow(c, id) == null) return@write
            // 不依赖 JSON 解析子消息，确保所有分支（包括不可展示的同步行）均有墓碑。
            val ids = c.prepareStatement("SELECT id FROM home_messages WHERE conversation_id = ?").use { ps ->
                ps.setString(1, id)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
            val now = nextTimestamp(c)
            ids.forEach { recordTombstone(c, "home_messages", it, now) }
            recordTombstone(c, "home_conversations", id, now)
            c.prepareStatement("DELETE FROM home_messages WHERE conversation_id = ?").use { ps ->
                ps.setString(1, id)
                ps.executeUpdate()
            }
            c.prepareStatement("DELETE FROM home_conversations WHERE id = ?").use { ps ->
                ps.setString(1, id)
                ps.executeUpdate()
            }
        }
    }

    /** 删除所有后代分支；只删对话表，不回滚工具曾创建的笔记等副作用。 */
    fun deleteSubtree(conversationId: String, messageId: String) {
        db.write { c ->
            val row = conversationRow(c, conversationId) ?: return@write
            val all = messages(c, conversationId)
            val root = all.find { it.id == messageId } ?: return@write
            val children = all.groupBy { it.parentId }
            val deleted = mutableSetOf<String>()
            val pending = ArrayDeque<String>()
            pending.addLast(root.id)
            while (pending.isNotEmpty()) {
                val id = pending.removeLast()
                if (deleted.add(id)) children[id]?.forEach { pending.addLast(it.id) }
            }
            val survivors = all.filterNot { it.id in deleted }
            val oldLeaf = row.json.text("active_leaf_id")
            val effectiveLeaf = path(all, oldLeaf).lastOrNull()?.id
            val newLeaf = if (effectiveLeaf in deleted || (oldLeaf != null && all.none { it.id == oldLeaf })) {
                latestLeaf(survivors, root.parentId?.takeIf { parent -> survivors.any { it.id == parent } })
            } else oldLeaf
            val now = nextTimestamp(c)
            c.prepareStatement("DELETE FROM home_messages WHERE conversation_id = ? AND id = ?").use { ps ->
                deleted.forEach { id ->
                    recordTombstone(c, "home_messages", id, now)
                    ps.setString(1, conversationId)
                    ps.setString(2, id)
                    ps.executeUpdate()
                }
            }
            row.json.addProperty("active_leaf_id", newLeaf)
            updateConversation(c, conversationId, row.json, Math.addExact(now, 1L))
        }
    }

    private data class ConversationRow(val updatedAt: Long, val json: JsonObject)

    private fun conversationRow(c: Connection, id: String): ConversationRow? =
        c.prepareStatement("SELECT updatedAt, data FROM home_conversations WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs ->
                if (rs.next()) ConversationRow(rs.getLong(1), parse(rs.getString(2))) else null
            }
        }

    private fun requireConversation(c: Connection, id: String): ConversationRow =
        requireNotNull(conversationRow(c, id)) { "Conversation does not exist: $id" }

    private fun updateConversation(c: Connection, id: String, json: JsonObject, now: Long) {
        json.addProperty("updated_at", now)
        c.prepareStatement("UPDATE home_conversations SET updatedAt = ?, data = ? WHERE id = ?").use { ps ->
            ps.setLong(1, now)
            ps.setString(2, json.toString())
            ps.setString(3, id)
            check(ps.executeUpdate() == 1) { "Conversation was deleted: $id" }
        }
    }

    private fun messages(c: Connection, conversationId: String): List<DesktopMessage> =
        c.prepareStatement("SELECT id, data FROM home_messages WHERE conversation_id = ?").use { ps ->
            ps.setString(1, conversationId)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val json = parse(rs.getString(2))
                        // 索引列为归属依据，JSON 中伪造的 id / conversation_id 不参与树导航。
                        add(DesktopMessage(
                            id = rs.getString(1), conversationId = conversationId,
                            role = json.text("role").orEmpty(), content = json.text("content").orEmpty(),
                            timestamp = json.number("timestamp") ?: 0L, parentId = json.text("parent_id"),
                            toolCallsJson = json.text("tool_calls_json"),
                            // 键名与安卓实体字段一致，云端同步过来的行两端都能直接读
                            citations = WebCitations.decode(json.text("citations_json")),
                            thinkingMs = json.number("thinking_ms") ?: 0L,
                            proactiveSource = json.text("proactive_type").orEmpty(),
                            eventKey = json.text("event_key"),
                        ))
                    }
                }.sortedWith(messageOrder)
            }
        }

    private fun insertMessage(
        c: Connection, conversationId: String, role: String, content: String,
        parentId: String?, toolCallsJson: String?, now: Long,
        citationsJson: String? = null, thinkingMs: Long = 0L,
    ): DesktopMessage {
        val message = DesktopMessage(
            UUID.randomUUID().toString(), conversationId, role, content, now, parentId, toolCallsJson,
            WebCitations.decode(citationsJson), thinkingMs
        )
        val json = JsonObject().apply {
            addProperty("id", message.id)
            addProperty("conversation_id", conversationId)
            addProperty("role", role)
            addProperty("content", content)
            addProperty("timestamp", now)
            addProperty("updatedAt", now)
            addProperty("parent_id", parentId)
            addProperty("tool_calls_json", toolCallsJson)
            addProperty("proactive_type", "")
            addProperty("proactive_level", "")
            addProperty("event_key", null as String?)
            addProperty("read_at", 0L)
            // 回答气泡的派生数据：与安卓同键名，云同步后两端显示一致
            addProperty("citations_json", citationsJson)
            addProperty("thinking_ms", thinkingMs)
        }
        c.prepareStatement("INSERT INTO home_messages(id, conversation_id, updatedAt, data) VALUES(?, ?, ?, ?)").use { ps ->
            ps.setString(1, message.id)
            ps.setString(2, conversationId)
            ps.setLong(3, now)
            ps.setString(4, json.toString())
            ps.executeUpdate()
        }
        return message
    }

    private fun requireValidParent(messages: List<DesktopMessage>, parentId: String?) {
        val byId = messages.associateBy { it.id }
        val seen = mutableSetOf<String>()
        var id = parentId
        while (id != null) {
            require(seen.add(id)) { "Cyclic message ancestry: $id" }
            val parent = requireNotNull(byId[id]) { "Parent/leaf is not in this conversation: $id" }
            id = parent.parentId
        }
    }

    /** 严格大于持久化行、墓碑与聊天同步水位线；重启、时钟回拨及同毫秒写入均不漏同步。 */
    private fun nextTimestamp(c: Connection, floor: Long = 0L): Long {
        val previous = c.createStatement().use { st ->
            st.executeQuery(
                """
                SELECT MAX(t) FROM (
                    SELECT MAX(updatedAt) AS t FROM home_conversations
                    UNION ALL SELECT MAX(updatedAt) FROM home_messages
                    UNION ALL SELECT MAX(deletedAt) FROM sync_tombstones
                        WHERE tbl IN ('home_conversations', 'home_messages')
                    UNION ALL SELECT COALESCE(
                        (SELECT CAST(value AS INTEGER) FROM meta WHERE key = 'sync_wm_chat'),
                        (SELECT CAST(value AS INTEGER) FROM meta WHERE key = 'sync_wm_notes'), 0)
                )
                """.trimIndent()
            ).use { rs -> rs.next(); rs.getLong(1) }
        }
        return maxOf(System.currentTimeMillis(), Math.addExact(maxOf(previous, floor), 1L))
    }

    private fun recordTombstone(c: Connection, table: String, id: String, now: Long) {
        c.prepareStatement(
            "INSERT INTO sync_tombstones(tbl, id, deletedAt) VALUES(?, ?, ?) " +
                "ON CONFLICT(tbl, id) DO UPDATE SET deletedAt = MAX(deletedAt, excluded.deletedAt)"
        ).use { ps ->
            ps.setString(1, table)
            ps.setString(2, id)
            ps.setLong(3, now)
            ps.executeUpdate()
        }
    }

    companion object {
        private val messageOrder = compareBy<DesktopMessage> { it.timestamp }.thenBy { it.id }

        /** null / 已失效 leaf 与 Android 一样回退到最新行；混合会话时不猜测归属。 */
        fun path(messages: List<DesktopMessage>, leafId: String?): List<DesktopMessage> {
            var current = anchor(messages, leafId) ?: return emptyList()
            val byId = messages.filter { it.conversationId == current.conversationId }.associateBy { it.id }
            val result = mutableListOf<DesktopMessage>()
            val seen = mutableSetOf<String>()
            while (seen.add(current.id)) {
                result.add(current)
                current = byId[current.parentId] ?: break
            }
            return result.asReversed()
        }

        /** 沿 timestamp / id 最新子行下探；无起点时按 Android 规则使用最新行。 */
        fun latestLeaf(messages: List<DesktopMessage>, startId: String?): String? {
            if (startId == null) return anchor(messages, null)?.id
            var current = messages.singleOrNull { it.id == startId } ?: return null
            val children = messages.filter { it.conversationId == current.conversationId }.groupBy { it.parentId }
            val seen = mutableSetOf(current.id)
            while (true) {
                val next = children[current.id]?.maxWithOrNull(messageOrder) ?: break
                if (!seen.add(next.id)) break
                current = next
            }
            return current.id
        }

        private fun isContextOnly(message: DesktopMessage): Boolean =
            WorkflowCompletionReport.isContextMessage(message.role, message.content) ||
                ChatContextPolicy.isInternalNotice(message.role, message.eventKey)

        fun isVisibleMessage(message: DesktopMessage): Boolean = !isContextOnly(message)

        /** 折叠上下文节点后的父 id；回执不参与版本导航。 */
        private fun uiParentId(
            message: DesktopMessage,
            byId: Map<String, DesktopMessage>
        ): String? {
            var parentId = message.parentId
            val seen = mutableSetOf<String>()
            while (parentId != null && seen.add(parentId)) {
                val parent = byId[parentId] ?: return parentId
                if (!isContextOnly(parent)) return parentId
                parentId = parent.parentId
            }
            return parentId
        }

        /** user 返回自身；其它角色上溯到 user 后的首行（包括 tool / note / system，跳过回执）。 */
        fun turnStart(messages: List<DesktopMessage>, messageId: String): DesktopMessage? {
            var current = messages.singleOrNull { it.id == messageId } ?: return null
            if (current.role == "user") return current
            val byId = messages.filter { it.conversationId == current.conversationId }.associateBy { it.id }
            var start = current
            val seen = mutableSetOf<String>()
            while (seen.add(current.id)) {
                val parent = byId[current.parentId] ?: return start
                if (parent.role == "user") return start
                if (!isContextOnly(parent)) start = parent
                current = parent
            }
            return null
        }

        fun siblings(messages: List<DesktopMessage>, messageId: String): List<DesktopMessage> {
            val start = turnStart(messages, messageId) ?: return emptyList()
            val scoped = messages.filter { it.conversationId == start.conversationId }
            val byId = scoped.associateBy { it.id }
            val parentId = uiParentId(start, byId)
            return scoped.filter {
                uiParentId(it, byId) == parentId && if (start.role == "user") {
                    it.role == "user"
                } else {
                    it.role != "user" && !isContextOnly(it) && turnStart(scoped, it.id)?.id == it.id
                }
            }.sortedWith(messageOrder)
        }

        private fun anchor(messages: List<DesktopMessage>, id: String?): DesktopMessage? =
            messages.singleOrNull { it.id == id } ?: messages
                .takeIf { rows -> rows.map { it.conversationId }.distinct().size <= 1 }
                ?.maxWithOrNull(messageOrder)

        private fun parse(data: String): JsonObject = JsonParser.parseString(data).asJsonObject
        private fun JsonObject.text(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
        private fun JsonObject.number(key: String): Long? = text(key)?.toLongOrNull()
        private fun conversationValue(id: String, updatedAt: Long, json: JsonObject) = DesktopConversation(
            id, json.text("title").orEmpty(), json.number("created_at") ?: 0L, updatedAt, json.text("active_leaf_id"),
        )
    }
}
