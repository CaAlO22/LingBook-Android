package com.lingji.agent.llm

import com.google.gson.JsonArray
import com.google.gson.annotations.SerializedName

/**
 * OpenAI 兼容的对话模型（单一真源）。
 * 安卓 `data/remote/models/ChatModels.kt` 与桌面 `core/llm/models/ChatModels.kt`
 * 均以 typealias 指向本文件，网络层字段保持不变。
 */
sealed class ContentPart {
    abstract val type: String
}

data class TextContentPart(
    override val type: String = "text",
    val text: String
) : ContentPart()

data class ImageUrl(
    val url: String
)

data class ImageContentPart(
    override val type: String = "image_url",
    @SerializedName("image_url") val imageUrl: ImageUrl
) : ContentPart()

data class ToolCallFunction(
    val name: String,
    val arguments: String
)

data class ToolCall(
    val id: String,
    val type: String = "function",
    val function: ToolCallFunction
)

data class ChatMessage(
    val role: String,
    val content: Any? = null,
    val reasoning_content: String? = null,
    val tool_calls: List<ToolCall>? = null,
    @SerializedName("tool_call_id") val toolCallId: String? = null,
    /**
     * 服务端联网工具（`deepseek_web_search`）给出的引用注解。
     *
     * 只出现在响应里：非流式在 `message.annotations`，流式在**带 finish_reason 的最后一个
     * chunk 的 `delta.annotations`**（官方文档「Chat Completions API → 流式输出」）。
     * 请求侧永远不填——`AgentLoop` 重建 assistant 历史消息时不带这个字段，
     * 文档也说回传时会忽略引用。没引用时服务端不返回该字段，这里就是 null。
     */
    val annotations: List<ChatAnnotation>? = null
)

/** `annotations[]` 的一项。除 `url_citation` 外目前没别的类型，未知类型直接丢弃。 */
data class ChatAnnotation(
    val type: String? = null,
    val url_citation: UrlCitation? = null
)

/**
 * 一条被回答引用到的网页。
 *
 * `start_index` / `end_index` 按正文的 Unicode 码点定位引用位置，本仓库把引用统一
 * 列在气泡末尾，不用这两个下标，因此也不建模（少两个字段少两处空值判断）。
 */
data class UrlCitation(
    val url: String? = null,
    val title: String? = null
)

/**
 * 宽松解析响应里的 `annotations` 数组。
 *
 * 网络层的流式 chunk 是逐行手撸的 `JsonObject`（安卓与桌面两份 `streamChatWithTools`），
 * 所以这里只吃 `JsonArray`、形状不对就当没有，绝不让一次异形返回把整轮回答打断。
 */
object ChatAnnotations {

    /** 官方文档中该注解的固定类型值。 */
    const val URL_CITATION = "url_citation"

    fun parse(array: JsonArray?): List<ChatAnnotation> {
        if (array == null || array.isEmpty) return emptyList()
        return array.mapNotNull { element ->
            if (!element.isJsonObject) return@mapNotNull null
            val obj = element.asJsonObject
            val type = obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
            if (type != URL_CITATION) return@mapNotNull null
            val citation = obj.get(URL_CITATION)?.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            ChatAnnotation(
                type = type,
                url_citation = UrlCitation(
                    url = citation.get("url")?.takeIf { it.isJsonPrimitive }?.asString,
                    title = citation.get("title")?.takeIf { it.isJsonPrimitive }?.asString
                )
            )
        }
    }
}

data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val temperature: Double = 0.7,
    val stream: Boolean = false,
    val thinking: Map<String, String>? = null,
    @SerializedName("enable_thinking") val enableThinking: Boolean? = null,
    @SerializedName("reasoning_effort") val reasoningEffort: String? = null,
    val tools: JsonArray? = null
)

data class ChatResponse(
    val choices: List<Choice>? = null,
    val error: ChatError? = null
)

data class Choice(
    val message: ChatMessage? = null,
    val delta: ChatMessage? = null,
    val reasoning_content: String? = null
)

data class ChatError(
    val message: String? = null
)
