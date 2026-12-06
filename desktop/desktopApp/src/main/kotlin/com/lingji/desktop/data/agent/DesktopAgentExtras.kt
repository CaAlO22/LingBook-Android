package com.lingji.desktop.data.agent

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.image.ImageStore
import com.lingji.agent.tool.MemoryToolSupport
import com.lingji.agent.tool.Tool
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.missingParameter
import com.lingji.agent.tool.objectNotFound
import com.lingji.agent.tool.paramInt
import com.lingji.agent.tool.paramString
import com.lingji.agent.tool.toolError
import com.lingji.desktop.data.repository.AgentExtrasRepository
import com.lingji.desktop.data.repository.AgentMemory
import com.lingji.desktop.data.repository.McpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 独立于全局导航和 agent runner；主入口负责构造、刷新、注入工具及应用退出时 close。
 *
 * [memoryRows] 是记忆检索的数据源，默认取仓储的内存快照；抽成参数只为了能把「读不到」
 * 这条异常分支测出来（桌面检索走内存 StateFlow，正常跑几乎不会抛，代码不能因此假设它不会抛）。
 */
class DesktopAgentExtras(
    val repository: AgentExtrasRepository,
    private val memoryRows: () -> List<AgentMemory> = { repository.memories.value }
) : AutoCloseable {
    data class ServerState(val status: String, val message: String = "", val toolCount: Int = 0)
    private data class Connection(val server: McpServer, val client: DesktopMcpClient, val generation: Long, val tools: List<McpToolDef> = emptyList())
    private val lock = Any()
    private val connections = mutableMapOf<String, Connection>()
    private val generations = mutableMapOf<String, Long>()
    private val mutableStates = MutableStateFlow<Map<String, ServerState>>(emptyMap())
    val states: StateFlow<Map<String, ServerState>> = mutableStates.asStateFlow()
    val memories = repository.memories
    val servers = repository.servers
    private var closed = false

    /** category → content 的全部长期记忆，供系统提示词按类别分组常驻注入（哪些类别常驻由共享层决定）。 */
    fun memoryContext(): List<Pair<String, String>> = repository.memories.value.map { it.category to it.content }

    suspend fun saveMemory(id: String? = null, content: String, category: String = "fact") =
        withContext(Dispatchers.IO) { repository.saveMemory(id, content, category) }

    suspend fun deleteMemory(id: String) = withContext(Dispatchers.IO) { repository.deleteMemory(id) }

    /** 只持久化并废弃旧连接。调用方随后 connect(id)，避免把“保存”误当连接测试。 */
    suspend fun saveServer(id: String? = null, name: String, url: String, token: String = "", enabled: Boolean = true): McpServer {
        return withContext(Dispatchers.IO) {
            repository.saveServer(id, name, url, token, enabled).also { disconnect(it.id) }
        }
    }

    suspend fun setServerEnabled(id: String, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            repository.setServerEnabled(id, enabled)
            disconnect(id) // 即使返回 UI dispatcher 时取消，已提交的禁用也必须关闭连接。
        }
        if (enabled) connect(id)
    }

    suspend fun deleteServer(id: String) {
        withContext(Dispatchers.IO) {
            repository.deleteServer(id)
            disconnect(id)
        }
    }

    /** 握手并加载工具；false 的失败原因在 states 中，取消始终向上抛出。 */
    suspend fun connect(serverId: String): Boolean {
        val connection = synchronized(lock) {
            check(!closed) { "桌面记忆/MCP 服务已关闭" }
            val server = repository.server(serverId) ?: error("MCP 服务器已不存在")
            require(server.enabled) { "请先启用 MCP 服务器" }
            disconnectLocked(serverId)
            val generation = generations.getValue(serverId)
            Connection(server, DesktopMcpClient(server.url, server.token), generation).also {
                connections[serverId] = it
                mutableStates.value = mutableStates.value + (serverId to ServerState("connecting", "正在握手并获取工具列表"))
            }
        }
        try {
            connection.client.initialize()
            val tools = connection.client.listTools()
            synchronized(lock) {
                if (!isCurrent(connection)) {
                    connection.client.close()
                    return false
                }
                connections[serverId] = connection.copy(tools = tools)
                mutableStates.value = mutableStates.value + (serverId to ServerState("connected", "已完成握手和工具发现；未执行工具测试", tools.size))
            }
            return true
        } catch (e: CancellationException) {
            synchronized(lock) {
                if (generations[serverId] == connection.generation) {
                    connections.remove(serverId)
                    mutableStates.value = mutableStates.value + (serverId to ServerState("idle", "连接已取消"))
                }
            }
            connection.client.close()
            throw e
        } catch (e: Exception) {
            synchronized(lock) {
                if (generations[serverId] == connection.generation) {
                    connections.remove(serverId)
                    mutableStates.value = mutableStates.value + (serverId to ServerState("error", safeMessage(e, connection.server)))
                }
            }
            connection.client.close()
            return false
        }
    }

    fun disconnect(serverId: String) = synchronized(lock) { disconnectLocked(serverId) }

    private fun disconnectLocked(serverId: String) {
        generations[serverId] = (generations[serverId] ?: 0) + 1
        connections.remove(serverId)?.client?.close()
        mutableStates.value = mutableStates.value - serverId
    }

    private fun isCurrent(connection: Connection): Boolean = !closed &&
        generations[connection.server.id] == connection.generation &&
        repository.server(connection.server.id) == connection.server && connection.server.enabled

    /** 刷新启用配置；保留有效连接，清理禁用/删除/已编辑连接，失败可再次刷新重试。 */
    suspend fun refreshEnabled() {
        withContext(Dispatchers.IO) { repository.reload() }
        val toConnect = synchronized(lock) {
            check(!closed) { "桌面记忆/MCP 服务已关闭" }
            connections.values.filterNot(::isCurrent).map { it.server.id }.forEach(::disconnectLocked)
            mutableStates.value = mutableStates.value.filterKeys { repository.server(it)?.enabled == true }
            servers.value.filter { it.enabled && connections[it.id] == null }.map { it.id }
        }
        coroutineScope { toConnect.map { id -> async { connect(id) } }.awaitAll() }
    }

    /** 快照工具使用会话级 ImageStore；旧快照在编辑/禁用/删除/重连后不可再执行。 */
    fun tools(images: ImageStore): List<Tool> = synchronized(lock) {
        connections.values.filter { isCurrent(it) && states.value[it.server.id]?.status == "connected" }
            .sortedBy { it.server.id }.flatMap { connection ->
                connection.tools.map { definition ->
                    object : Tool {
                        override val name = "mcp__${connection.server.id.replace("-", "")}__${sanitize(definition.name).take(16)}_" +
                            java.util.UUID.nameUUIDFromBytes(definition.name.toByteArray(Charsets.UTF_8)).toString().take(8)
                        override val description = "[MCP:${connection.server.name}] ${definition.description}"
                        override val parameters = definition.inputSchema.deepCopy()
                        override suspend fun execute(params: JsonObject): String {
                            if (!synchronized(lock) { isCurrent(connection) }) {
                                return toolError(ToolErrorCode.MCP_NOT_CONNECTED, "MCP 服务器已断开或配置已更改，请重新获取工具")
                            }
                            return try {
                                val result = connection.client.callTool(definition.name, params)
                                if (!synchronized(lock) { isCurrent(connection) }) {
                                    return toolError(ToolErrorCode.MCP_NOT_CONNECTED, "调用期间 MCP 配置已更改，已丢弃旧连接结果")
                                }
                                when {
                                    result.isError -> toolError(ToolErrorCode.MCP_CALL_FAILED, result.text)
                                    result.images.isEmpty() -> result.text
                                    else -> JsonObject().apply {
                                        addProperty("text", result.text)
                                        add("image_numbers", JsonArray().apply { images.addImages(result.images).forEach { add(it) } })
                                    }.toString()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                val message = safeMessage(e, connection.server)
                                synchronized(lock) {
                                    if (isCurrent(connection)) {
                                        disconnectLocked(connection.server.id)
                                        mutableStates.value = mutableStates.value + (connection.server.id to ServerState("error", message))
                                    }
                                }
                                toolError(ToolErrorCode.MCP_CALL_FAILED, message, "suggestion" to "请在 MCP 页面重新连接")
                            }
                        }
                    }
                }
            }
    }

    fun memoryTools(): List<Tool> = listOf(
        memoryTool("remember",
            "记录一条关于用户的长期信息，content 用第三人称短句。category 为 profile（称呼/生日等用户档案）、preference（稳定偏好）、event（重要事件）或 fact（其他事实，默认）。" +
                "不要把任务步骤或开关设置记为偏好；不记一次性闲聊。健康、财务、他人隐私须先征得用户同意。档案最多 20 条，其他类别满时淘汰最旧项，同类信息尽量合并。" +
                "涉及时间就写成明确日期（如「用户 2026-12-08 出差」），不要写「明天」「3 天后」「下周」这类相对说法。",
            """{"type":"object","properties":{"content":{"type":"string","description":"要记住的第三人称短句；时间写成明确日期（如 2026-12-08）"},"category":{"type":"string","enum":["profile","preference","event","fact"]}},"required":["content"]}"""
        ) { params ->
            val content = params.paramString("content") ?: return@memoryTool missingParameter("content")
            val category = params.paramString("category") ?: "fact"
            val saved = repository.saveMemory(content = content, category = category)
            memoryJson(saved.memory).apply {
                if (saved.duplicate) addProperty("note", "这条信息已经记过了，无需重复记录")
                if (saved.evicted > 0) {
                    addProperty("evicted", saved.evicted)
                    addProperty("note", "已到类别上限，自动淘汰最旧的 ${saved.evicted} 条记忆")
                }
            }.toString()
        },
        memoryTool("search_memory",
            "按关键词检索过往记忆，返回按相关度排序的条目及时间。档案、偏好、事件已随系统提示词常驻，本工具用来查事实（fact）类条目，也用来定位要改写或删除的条目 id。" +
                "用户提到上次/之前/我说过，或话题涉及计划、偏好、人际关系时，先看已注入的记忆，没有再检索；" +
                "没有命中时返回体会写明「${MemoryToolSupport.SEARCH_EMPTY_HINT}」，检索失败时写明「${MemoryToolSupport.SEARCH_FAILED_HINT}」，" +
                "两种情况都照实说明，不要编造。",
            """{"type":"object","properties":{"query":{"type":"string","description":"想回忆的内容"},"limit":{"type":"integer","description":"默认 5，最大 20"}},"required":["query"]}"""
        ) { params ->
            val query = params.paramString("query") ?: return@memoryTool missingParameter("query")
            val limit = (params.paramInt("limit") ?: 5).coerceIn(1, 20)
            val clean = query.filterNot(Char::isWhitespace)
            val grams = if (clean.length < 2) setOf(clean) else clean.windowed(2).toSet()
            // 读取失败与「读到了但没命中」分别给不同文案，避免模型把空数组当成可以自己补的留白。
            val source = try {
                memoryRows()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@memoryTool toolError(
                    ToolErrorCode.EXECUTION_FAILED,
                    MemoryToolSupport.searchFailedMessage(e.message),
                    "tool_name" to "search_memory",
                    "suggestion" to "如实告知用户暂时无法确认，不要编造记忆内容；必要时稍后重试"
                )
            }
            val rows = source.mapNotNull { memory ->
                val score = grams.count { it in memory.content } + if (query in memory.content) 5 else 0
                if (score > 0) memory to score else null
            }.sortedWith(compareByDescending<Pair<AgentMemory, Int>> { it.second }.thenByDescending { it.first.updatedAt }).take(limit)
            JsonObject().apply {
                add("results", JsonArray().apply { rows.forEach { add(memoryJson(it.first)) } })
                if (rows.isEmpty()) addProperty("message", MemoryToolSupport.SEARCH_EMPTY_MESSAGE)
            }.toString()
        },
        memoryTool("forget_memory",
            "删除指定记忆。先用 search_memory 定位 id；用户要求忘掉/删除记忆时必须实际调用并如实反馈。",
            """{"type":"object","properties":{"id":{"type":"string","description":"search_memory 或 remember 返回的记忆 id"}},"required":["id"]}"""
        ) { params ->
            val id = params.paramString("id") ?: return@memoryTool missingParameter("id")
            val deleted = repository.deleteMemory(id) ?: return@memoryTool objectNotFound("记忆", id)
            JsonObject().apply {
                addProperty("deleted", true); addProperty("id", id); addProperty("content", deleted.content)
            }.toString()
        },
    )

    private fun memoryTool(toolName: String, text: String, schema: String, action: (JsonObject) -> String): Tool = object : Tool {
        override val name = toolName
        override val description = text
        override val parameters = JsonParser.parseString(schema).asJsonObject
        override suspend fun execute(params: JsonObject): String = withContext(Dispatchers.IO) {
            try { action(params) }
            catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { toolError(ToolErrorCode.INVALID_PARAMETER, e.message ?: "参数无效") }
            catch (e: Exception) { toolError(ToolErrorCode.EXECUTION_FAILED, e.message ?: "记忆操作失败") }
        }
    }

    private fun memoryJson(memory: AgentMemory) = JsonObject().apply {
        addProperty("id", memory.id); addProperty("content", memory.content); addProperty("category", memory.category)
        addProperty("created_at", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(memory.createdAt)))
    }

    private fun sanitize(name: String): String = name.map { if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-') it else '_' }.joinToString("")
    private fun safeMessage(e: Exception, server: McpServer): String = (e.message ?: "MCP 操作失败")
        .replace(server.url, "[MCP 地址]").let { if (server.token.isBlank()) it else it.replace(server.token, "[已遮盖]") }

    override fun close() = synchronized(lock) {
        if (!closed) {
            closed = true
            connections.keys.toList().forEach(::disconnectLocked)
            mutableStates.value = emptyMap()
        }
    }
}
