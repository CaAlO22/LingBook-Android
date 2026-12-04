package com.lingji.desktop.data.repository

import com.lingji.desktop.data.db.LingjiDesktopDb
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URI
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

data class AgentMemory(
    val id: String,
    val content: String,
    val category: String,
    val createdAt: Long,
    val updatedAt: Long,
)

data class McpServer(
    val id: String,
    val name: String,
    val url: String,
    val token: String,
    val enabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
) {
    // 避免调试日志意外输出 Bearer token 或 URL 中的查询凭证。
    override fun toString(): String = "McpServer(id=$id, name=$name, enabled=$enabled)"
}

data class MemorySaveResult(val memory: AgentMemory, val duplicate: Boolean = false, val evicted: Int = 0)

/** 本地附加数据，不参与现有同步、不更改主库 schema_version；由主会话持有并关闭 db。 */
class AgentExtrasRepository(private val db: LingjiDesktopDb) {
    private val lock = Any()
    private val mutableMemories = MutableStateFlow<List<AgentMemory>>(emptyList())
    private val mutableServers = MutableStateFlow<List<McpServer>>(emptyList())
    val memories: StateFlow<List<AgentMemory>> = mutableMemories.asStateFlow()
    val servers: StateFlow<List<McpServer>> = mutableServers.asStateFlow()

    init {
        db.write { c ->
            c.createStatement().use { st ->
                st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS agent_memories (
                        id TEXT PRIMARY KEY NOT NULL, content TEXT NOT NULL, category TEXT NOT NULL,
                        createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS mcp_servers (
                        id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, url TEXT NOT NULL,
                        token TEXT NOT NULL, enabled INTEGER NOT NULL,
                        createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_agent_memories_category ON agent_memories(category, createdAt)")
            }
        }
        reload()
    }

    fun reload() = synchronized(lock) {
        db.read { c ->
            mutableMemories.value = readMemories(c)
            mutableServers.value = readServers(c)
        }
    }

    fun profile(): List<String> = memories.value.filter { it.category == "profile" }.map { it.content }
    fun server(id: String): McpServer? = servers.value.firstOrNull { it.id == id }

    /** 去重/容量检查/淘汰/写入在同一事务内；profile 满额拒绝，其他类别淘汰最旧项。 */
    fun saveMemory(id: String? = null, content: String, category: String = "fact"): MemorySaveResult = synchronized(lock) {
        val text = content.trim()
        require(text.isNotEmpty()) { "记忆内容不能为空" }
        require(category in MEMORY_LIMITS) { "未知记忆分类：$category" }
        val (result, rows) = db.write { c ->
            val all = readMemories(c)
            val previous = id?.let { key -> all.firstOrNull { it.id == key } ?: error("记忆已不存在") }
            val duplicate = all.firstOrNull { it.content == text && it.id != id }
            if (duplicate != null) {
                require(id == null) { "相同内容的记忆已存在" }
                return@write MemorySaveResult(duplicate, duplicate = true) to all
            }
            val peers = all.filter { it.category == category && it.id != id }
            val limit = MEMORY_LIMITS.getValue(category)
            require(category != "profile" || peers.size < limit) { "用户档案已满（$limit 条），请先合并或删除已有条目" }
            val now = maxOf(System.currentTimeMillis(), (previous?.updatedAt ?: 0) + 1)
            val memory = AgentMemory(id ?: UUID.randomUUID().toString(), text, category, previous?.createdAt ?: now, now)
            c.prepareStatement("""
                INSERT INTO agent_memories(id, content, category, createdAt, updatedAt) VALUES(?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET content=excluded.content, category=excluded.category, updatedAt=excluded.updatedAt
            """.trimIndent()).use { st ->
                st.setString(1, memory.id); st.setString(2, text); st.setString(3, category)
                st.setLong(4, memory.createdAt); st.setLong(5, now)
                st.executeUpdate()
            }
            // 移动/编辑旧记忆时也保证本次保存的条目存活，不因 createdAt 较早而立即淘汰自身。
            val overflow = peers.take((peers.size + 1 - limit).coerceAtLeast(0))
            overflow.forEach { delete(c, "agent_memories", it.id) }
            MemorySaveResult(memory, evicted = overflow.size) to readMemories(c)
        }
        mutableMemories.value = rows
        result
    }

    fun deleteMemory(id: String): AgentMemory? = synchronized(lock) {
        val (deleted, rows) = db.write { c ->
            val existing = readMemories(c).firstOrNull { it.id == id }
            delete(c, "agent_memories", id)
            existing to readMemories(c)
        }
        mutableMemories.value = rows
        deleted
    }

    fun saveServer(
        id: String? = null, name: String, url: String, token: String = "", enabled: Boolean = true,
    ): McpServer = synchronized(lock) {
        require(name.isNotBlank()) { "服务器名称不能为空" }
        validateMcpUrl(url.trim())
        require(token.none { it == '\r' || it == '\n' }) { "Token 不能包含换行" }
        val (saved, rows) = db.write { c ->
            val previous = id?.let { key -> readServers(c).firstOrNull { it.id == key } ?: error("服务器已不存在") }
            val now = maxOf(System.currentTimeMillis(), (previous?.updatedAt ?: 0) + 1)
            val server = McpServer(id ?: UUID.randomUUID().toString(), name.trim(), url.trim(), token.trim(), enabled, previous?.createdAt ?: now, now)
            c.prepareStatement("""
                INSERT INTO mcp_servers(id, name, url, token, enabled, createdAt, updatedAt) VALUES(?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET name=excluded.name, url=excluded.url, token=excluded.token,
                    enabled=excluded.enabled, updatedAt=excluded.updatedAt
            """.trimIndent()).use { st ->
                st.setString(1, server.id); st.setString(2, server.name); st.setString(3, server.url)
                st.setString(4, server.token); st.setInt(5, if (enabled) 1 else 0)
                st.setLong(6, server.createdAt); st.setLong(7, now)
                st.executeUpdate()
            }
            server to readServers(c)
        }
        mutableServers.value = rows
        saved
    }

    fun setServerEnabled(id: String, enabled: Boolean): McpServer = synchronized(lock) {
        val server = server(id) ?: error("服务器已不存在")
        saveServer(id, server.name, server.url, server.token, enabled)
    }

    fun deleteServer(id: String) = synchronized(lock) {
        val rows = db.write { c ->
            delete(c, "mcp_servers", id)
            readServers(c)
        }
        mutableServers.value = rows
    }

    private fun readMemories(c: Connection): List<AgentMemory> = c.createStatement().use { st ->
        st.executeQuery("SELECT * FROM agent_memories ORDER BY createdAt, id").use { rs ->
            buildList { while (rs.next()) add(AgentMemory(rs.getString("id"), rs.getString("content"), rs.getString("category"), rs.getLong("createdAt"), rs.getLong("updatedAt"))) }
        }
    }

    private fun readServers(c: Connection): List<McpServer> = c.createStatement().use { st ->
        st.executeQuery("SELECT * FROM mcp_servers ORDER BY createdAt, id").use { rs ->
            buildList { while (rs.next()) add(rs.server()) }
        }
    }

    private fun ResultSet.server() = McpServer(getString("id"), getString("name"), getString("url"), getString("token"), getInt("enabled") != 0, getLong("createdAt"), getLong("updatedAt"))

    private fun delete(c: Connection, table: String, id: String) {
        c.prepareStatement("DELETE FROM $table WHERE id = ?").use { st -> st.setString(1, id); st.executeUpdate() }
    }

    companion object {
        val MEMORY_LIMITS: Map<String, Int> = linkedMapOf("profile" to 20, "preference" to 30, "event" to 30, "fact" to 50)
    }
}

internal fun validateMcpUrl(url: String): URI {
    val uri = try { URI(url) } catch (_: Exception) { throw IllegalArgumentException("MCP URL 格式无效") }
    require(uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null) {
        "请输入 http(s) MCP 地址；认证请使用 Token，不支持 URL 用户信息或片段"
    }
    return uri
}
