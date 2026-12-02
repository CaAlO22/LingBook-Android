package com.lingji.app.domain.tool.conversation

import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.missingParameter
import com.lingji.app.domain.tool.objectNotFound
import com.lingji.app.domain.tool.paramInt
import com.lingji.app.domain.tool.paramString
import com.lingji.app.domain.tool.toolError
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 历史对话查询工具：让 agent 能列出、检索并回看用户与灵记过往的对话，
 * 回答「上次我们聊过什么」「之前那个方案是什么」这类问题时不必只依赖记忆库。
 */
object ConversationTools {

    private const val MAX_MESSAGE_CHARS = 1500
    private const val MAX_SNIPPET_CHARS = 300

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)

    private fun formatTime(millis: Long): String = timeFormat.format(Date(millis))

    /** LIKE 通配符转义，保证用户输入的关键词按字面匹配。 */
    private fun escapeLike(text: String): String =
        text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    /** 长消息只截取关键词附近的片段，避免返回整段工具输出。 */
    private fun snippet(content: String, keyword: String): String {
        if (content.length <= MAX_SNIPPET_CHARS) return content
        val index = content.indexOf(keyword, ignoreCase = true)
        if (index < 0) return content.take(MAX_SNIPPET_CHARS) + "…"
        val start = (index - MAX_SNIPPET_CHARS / 3).coerceAtLeast(0)
        val end = (start + MAX_SNIPPET_CHARS).coerceAtMost(content.length)
        return buildString {
            if (start > 0) append('…')
            append(content, start, end)
            if (end < content.length) append('…')
        }
    }

    fun create(dao: HomeChatDao): List<Tool> = listOf(
        ListConversations(dao),
        GetConversation(dao),
        SearchConversations(dao)
    )

    private class ListConversations(private val dao: HomeChatDao) : Tool {
        override val name = "list_conversations"
        override val description = "列出用户与灵记的历史对话（按最近更新排序），返回 id、标题、更新时间与消息数。" +
            "用户提到「上次 / 之前 / 以前聊过」或需要找回某次对话时，先调用本工具定位。"

        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "limit" to buildJsonObject {
                    "type" to "integer"
                    "description" to "最多返回多少条对话，默认 20，范围 1~50"
                }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val limit = (params.paramInt("limit") ?: 20).coerceIn(1, 50)
            val conversations = dao.getConversationsOnce()
                .sortedByDescending { it.updated_at }
                .take(limit)
            val withCounts = conversations.map { conv ->
                conv to dao.getMessagesOnce(conv.id).size
            }
            return buildJsonObject {
                "count" to withCounts.size
                "conversations" to buildJsonArray {
                    withCounts.forEach { (conv, messageCount) ->
                        +buildJsonObject {
                            "id" to conv.id
                            "title" to conv.title
                            "updated_at" to formatTime(conv.updated_at)
                            "message_count" to messageCount
                        }
                    }
                }
            }.toString()
        }
    }

    private class GetConversation(private val dao: HomeChatDao) : Tool {
        override val name = "get_conversation"
        override val description = "读取指定历史对话的消息内容（含用户、灵记与工具调用记录）。" +
            "id 必须来自 list_conversations 的返回，禁止编造。"

        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "id" to buildJsonObject { "type" to "string"; "description" to "对话 id（来自 list_conversations）" }
                "limit" to buildJsonObject {
                    "type" to "integer"
                    "description" to "最多返回多少条消息，默认 80，范围 1~200"
                }
            }
            "required" to buildJsonArray { +"id" }
        }

        override suspend fun execute(params: JsonObject): String {
            val id = params.paramString("id") ?: return missingParameter("id")
            val limit = (params.paramInt("limit") ?: 80).coerceIn(1, 200)
            val conversation = dao.getConversationById(id)
                ?: return objectNotFound("对话", id)
            val messages = dao.getMessagesOnce(id).sortedBy { it.timestamp }
            if (messages.isEmpty()) {
                return toolError(
                    ToolErrorCode.EXECUTION_FAILED,
                    "对话「${conversation.title}」没有消息记录",
                    "conversation_id" to id,
                    "suggestion" to "换一个对话查询"
                )
            }
            return buildJsonObject {
                "id" to conversation.id
                "title" to conversation.title
                "created_at" to formatTime(conversation.created_at)
                "updated_at" to formatTime(conversation.updated_at)
                "message_count" to messages.size
                "truncated" to (messages.size > limit)
                "messages" to buildJsonArray {
                    messages.take(limit).forEach { msg ->
                        +buildJsonObject {
                            "role" to msg.role
                            "time" to formatTime(msg.timestamp)
                            "content" to msg.content.take(MAX_MESSAGE_CHARS)
                        }
                    }
                }
            }.toString()
        }
    }

    private class SearchConversations(private val dao: HomeChatDao) : Tool {
        override val name = "search_conversations"
        override val description = "按关键词搜索用户与灵记的历史聊天记录（跨会话），返回匹配消息所在的对话 id、标题、角色、时间与内容片段。" +
            "用户提到「上次 / 之前 / 我说过」但不确定在哪次对话时，先用本工具按关键词搜索，再用 get_conversation 读取完整上下文。"

        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "keyword" to buildJsonObject {
                    "type" to "string"
                    "description" to "要搜索的关键词或短语，按字面匹配"
                }
                "conversation_id" to buildJsonObject {
                    "type" to "string"
                    "description" to "可选：限定在某个对话内搜索，id 来自 list_conversations"
                }
                "limit" to buildJsonObject {
                    "type" to "integer"
                    "description" to "最多返回多少条消息，默认 20，范围 1~50"
                }
            }
            "required" to buildJsonArray { +"keyword" }
        }

        override suspend fun execute(params: JsonObject): String {
            val keyword = params.paramString("keyword")?.trim().orEmpty()
            if (keyword.isEmpty()) return missingParameter("keyword")
            val limit = (params.paramInt("limit") ?: 20).coerceIn(1, 50)
            val conversationId = params.paramString("conversation_id")?.trim()?.takeIf { it.isNotEmpty() }
            val messages = dao.searchMessages("%${escapeLike(keyword)}%", conversationId, limit)
            if (messages.isEmpty()) {
                return buildJsonObject {
                    "count" to 0
                    "message" to "没有找到包含「$keyword」的聊天记录"
                }.toString()
            }
            val titles = dao.getConversationsOnce().associate { it.id to it.title }
            return buildJsonObject {
                "count" to messages.size
                "results" to buildJsonArray {
                    messages.forEach { msg ->
                        +buildJsonObject {
                            "conversation_id" to msg.conversation_id
                            "conversation_title" to (titles[msg.conversation_id] ?: "")
                            "message_id" to msg.id
                            "role" to msg.role
                            "time" to formatTime(msg.timestamp)
                            "content" to snippet(msg.content, keyword)
                        }
                    }
                }
            }.toString()
        }
    }
}
