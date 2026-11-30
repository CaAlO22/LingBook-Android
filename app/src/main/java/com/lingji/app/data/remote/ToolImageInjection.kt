package com.lingji.app.data.remote

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lingji.app.data.remote.models.ChatMessage
import com.lingji.app.data.remote.models.ImageContentPart
import com.lingji.app.data.remote.models.ImageUrl
import com.lingji.app.data.remote.models.TextContentPart
import com.lingji.app.domain.tool.image.ConversationImageStore

/**
 * 工具结果的多模态注入：工具结果本身是文本，模型看不到图。
 * 结果 JSON 里带 image_number（screenshot）或 image_numbers（MCP 图片）时收集对应图片，
 * 等同一批工具全部执行完后再统一追加一条 user 消息——
 * OpenAI 兼容接口要求同一 assistant 的全部 tool 消息连续，图片不能插在中间。
 */
object ToolImageInjection {

    /** 工具图片消息的引导文本，用于区分用户自己发送的图片。 */
    private const val TOOL_IMAGE_HEADER = "工具返回的图片："

    /** 解析单条工具结果里的图片编号，返回可注入的图片 part（无图时为空）。 */
    fun imageParts(
        result: String,
        store: ConversationImageStore,
        gson: Gson
    ): List<ImageContentPart> {
        if (!result.startsWith("{")) return emptyList()
        val obj = runCatching { gson.fromJson(result, JsonObject::class.java) }.getOrNull()
            ?: return emptyList()
        val numbers = mutableListOf<Int>()
        obj.get("image_number")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()?.let(numbers::add)
        }
        obj.getAsJsonArray("image_numbers")?.forEach { element ->
            runCatching { element.asInt }.getOrNull()?.let(numbers::add)
        }
        if (numbers.isEmpty()) return emptyList()
        return numbers.mapNotNull { n ->
            store.getImage(n)?.let { ImageContentPart(imageUrl = ImageUrl(it)) }
        }
    }

    /** 一批工具执行完后统一注入一条图片消息，保证 tool 消息序列连续。 */
    fun appendImages(parts: List<ImageContentPart>, messages: MutableList<ChatMessage>) {
        if (parts.isEmpty()) return
        val content = mutableListOf<Any>(TextContentPart(text = TOOL_IMAGE_HEADER))
        content.addAll(parts)
        messages.add(ChatMessage(role = "user", content = content))
    }

    /**
     * 信息岛：历史上下文的工具图片裁剪。
     * 只保留历史中最新 [keepLatest] 张由工具产生的图片，更早的工具图片直接从消息中丢弃，
     * 原位替换为占位文本，避免多轮截图 / MCP 图片累积撑爆上下文。
     * 用户自己输入的图片不满足工具图片消息特征，全部原样保留。
     */
    fun pruneHistoryToolImages(
        messages: List<ChatMessage>,
        keepLatest: Int = 2
    ): List<ChatMessage> {
        // 按出现顺序收集所有工具图片所在的（消息下标, part 下标）
        val slots = mutableListOf<Pair<Int, Int>>()
        messages.forEachIndexed { messageIndex, message ->
            if (message.role != "user") return@forEachIndexed
            val parts = message.content as? List<*> ?: return@forEachIndexed
            if (!isToolImageMessage(parts)) return@forEachIndexed
            parts.forEachIndexed { partIndex, part ->
                if (part is ImageContentPart) slots.add(messageIndex to partIndex)
            }
        }
        if (slots.size <= keepLatest) return messages

        // 保留下标靠后（更新）的 keepLatest 张，其余按消息分组等待替换
        val droppedByMessage = slots.dropLast(keepLatest)
            .groupBy({ it.first }, { it.second })
        return messages.mapIndexed { messageIndex, message ->
            val droppedParts = droppedByMessage[messageIndex] ?: return@mapIndexed message
            val original = message.content as List<*>
            val kept = original.filterIndexed { partIndex, part ->
                !(partIndex in droppedParts && part is ImageContentPart)
            }
            val stillHasImage = kept.any { it is ImageContentPart }
            val placeholder = if (stillHasImage) {
                TextContentPart(text = "[已省略 ${droppedParts.size} 张较早的工具图片]")
            } else {
                // 本条消息的图片全部被裁剪：整条消息收敛成一句占位说明
                TextContentPart(text = "[此处曾有 ${droppedParts.size} 张工具图片，已从上下文省略]")
            }
            val content = if (stillHasImage) kept + placeholder else listOf(placeholder)
            message.copy(content = content)
        }
    }

    private fun isToolImageMessage(parts: List<*>): Boolean {
        val header = parts.firstOrNull() as? TextContentPart ?: return false
        return header.text.startsWith(TOOL_IMAGE_HEADER)
    }
}
