package com.lingji.app.data.mcp

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.McpServerDao
import com.lingji.app.data.db.entities.McpServerEntity
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.image.ConversationImageStore
import com.lingji.app.domain.tool.toolError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * MCP 服务器连接与工具缓存。已连接服务器的工具以 mcp__<服务器>__<工具> 命名
 * 动态并入 agent 工具集；执行时按命名路由回对应服务器。
 */
@Singleton
class McpManager @Inject constructor(
    private val serverDao: McpServerDao,
    private val imageStore: ConversationImageStore
) {
    data class ServerState(val status: String, val message: String, val toolCount: Int)

    private val clients = ConcurrentHashMap<String, McpClient>()
    private val toolCache = ConcurrentHashMap<String, List<McpToolDef>>()
    private val serverNames = ConcurrentHashMap<String, String>()
    private val connectLock = Mutex()
    // 每次 connect/disconnect 递增；握手完成后只有仍是最新一代才允许写入缓存
    private val generations = ConcurrentHashMap<String, Long>()

    private val _states = MutableStateFlow<Map<String, ServerState>>(emptyMap())
    val states: StateFlow<Map<String, ServerState>> = _states

    private fun setState(serverId: String, state: ServerState) {
        _states.value = _states.value + (serverId to state)
    }

    private fun nextGeneration(serverId: String): Long =
        generations.merge(serverId, 1L, Long::plus) ?: 1L

    /** 连接并拉取工具列表；失败记录错误状态。 */
    suspend fun connect(server: McpServerEntity): Boolean {
        val generation = nextGeneration(server.id)
        setState(server.id, ServerState("connecting", "", 0))
        return connectLock.withLock {
            // 排队期间已有更新的连接/断开请求，本次直接作废
            if (generations[server.id] != generation) return@withLock false
            try {
                val client = McpClient(server.url, server.token)
                client.initialize()
                val tools = client.listTools()
                // 握手期间被禁用、删除或重连：丢弃结果并关闭连接
                val stillEnabled = serverDao.getByIdOnce(server.id)?.enabled == true
                if (generations[server.id] != generation || !stillEnabled) {
                    client.close()
                    return@withLock false
                }
                clients[server.id] = client
                toolCache[server.id] = tools
                serverNames[server.id] = server.name
                setState(server.id, ServerState("connected", "", tools.size))
                true
            } catch (t: Throwable) {
                clients.remove(server.id)
                toolCache.remove(server.id)
                serverNames.remove(server.id)
                setState(server.id, ServerState("error", t.message ?: "连接失败", 0))
                false
            }
        }
    }

    fun disconnect(serverId: String) {
        // 递增代号，使尚未完成的握手结果失效
        nextGeneration(serverId)
        clients.remove(serverId)?.close()
        toolCache.remove(serverId)
        serverNames.remove(serverId)
        _states.value = _states.value - serverId
    }

    /** 应用打开时连接所有启用的服务器。 */
    suspend fun refreshEnabled() {
        serverDao.getEnabledOnce().forEach { connect(it) }
    }

    private fun sanitize(name: String): String =
        name.map { if (it.isLetterOrDigit() || it == '_' || it == '-') it else '_' }.joinToString("")

    private fun exposedName(serverId: String, toolName: String): String =
        // 附加 serverId 短后缀：不同服务器重名（含清洗后同名）时工具名仍唯一
        "mcp__${sanitize(serverNames[serverId] ?: serverId).take(20)}_${serverId.take(6)}__$toolName"

    /** 已连接服务器的工具 schema（OpenAI function-calling 格式）。 */
    fun openAITools(): JsonArray = JsonArray().apply {
        toolCache.forEach { (serverId, tools) ->
            val serverName = serverNames[serverId] ?: serverId
            tools.forEach { tool ->
                add(buildJsonObject {
                    "type" to "function"
                    "function" to buildJsonObject {
                        "name" to exposedName(serverId, tool.name)
                        "description" to "[MCP:$serverName] ${tool.description}"
                        "parameters" to tool.inputSchema
                    }
                })
            }
        }
    }

    fun hasTools(): Boolean = toolCache.isNotEmpty()

    /** 按暴露名路由执行；服务器未连接时返回结构化错误。 */
    suspend fun execute(exposed: String, params: JsonObject): String {
        for ((serverId, tools) in toolCache) {
            val tool = tools.find { exposedName(serverId, it.name) == exposed } ?: continue
            val client = clients[serverId]
                ?: return toolError(
                    ToolErrorCode.MCP_NOT_CONNECTED,
                    "MCP 服务器已断开",
                    "suggestion" to "请用户在 设置 → MCP 服务器 中重新连接"
                )
            return try {
                val result = client.callTool(tool.name, params)
                when {
                    result.isError -> "Error: ${result.text}"
                    result.images.isEmpty() -> result.text
                    else -> {
                        // 图片存入对话图片存储，结果带编号，由 ToolImageInjection 注入多模态消息
                        val numbers = imageStore.addImages(result.images)
                        buildJsonObject {
                            "text" to result.text
                            "image_numbers" to buildJsonArray { numbers.forEach { +it } }
                        }.toString()
                    }
                }
            } catch (t: Throwable) {
                toolError(
                    ToolErrorCode.MCP_CALL_FAILED,
                    "MCP 调用失败：${t.message}",
                    "suggestion" to "稍后重试；持续失败请用户检查服务器状态"
                )
            }
        }
        return toolError(
            ToolErrorCode.MCP_NOT_CONNECTED,
            "找不到 MCP 工具「$exposed」（服务器可能未连接或已禁用）",
            "suggestion" to "请用户在 设置 → MCP 服务器 中连接对应服务器后重试"
        )
    }
}