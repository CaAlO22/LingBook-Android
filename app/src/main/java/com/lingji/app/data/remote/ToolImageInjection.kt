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
 * 结果 JSON 里带 image_number（screenshot）或 image_numbers（MCP 图片）时，
 * 把对应图片作为紧随其后的 user 消息附上，视觉模型下一轮即可读图。
 */
object ToolImageInjection {

    fun maybeInject(
        result: String,
        store: ConversationImageStore,
        gson: Gson,
        messages: MutableList<ChatMessage>
    ) {
        if (!result.startsWith("{")) return
        val obj = runCatching { gson.fromJson(result, JsonObject::class.java) }.getOrNull() ?: return
        val numbers = mutableListOf<Int>()
        obj.get("image_number")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()?.let(numbers::add)
        }
        obj.getAsJsonArray("image_numbers")?.forEach { element ->
            runCatching { element.asInt }.getOrNull()?.let(numbers::add)
        }
        if (numbers.isEmpty()) return
        val parts = mutableListOf<Any>(TextContentPart(text = "工具返回的图片："))
        numbers.forEach { n ->
            store.getImage(n)?.let { parts.add(ImageContentPart(imageUrl = ImageUrl(it))) }
        }
        if (parts.size > 1) {
            messages.add(ChatMessage(role = "user", content = parts))
        }
    }
}