package com.lingji.app.data.remote

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lingji.app.data.remote.models.ChatMessage
import com.lingji.app.data.remote.models.ImageContentPart
import com.lingji.app.data.remote.models.ImageUrl
import com.lingji.app.data.remote.models.TextContentPart
import com.lingji.app.domain.tool.image.ConversationImageStore

/**
 * screenshot 工具的多模态注入：工具结果本身是文本，模型看不到图；
 * 这里把截屏图片作为紧随其后的 user 消息附上，视觉模型下一轮即可读图。
 */
object ScreenshotInjection {

    fun maybeInject(
        toolName: String,
        result: String,
        store: ConversationImageStore,
        gson: Gson,
        messages: MutableList<ChatMessage>
    ) {
        if (toolName != "screenshot") return
        val number = runCatching {
            gson.fromJson(result, JsonObject::class.java)?.get("image_number")?.asInt
        }.getOrNull() ?: return
        val uri = store.getImage(number) ?: return
        messages.add(
            ChatMessage(
                role = "user",
                content = listOf(
                    TextContentPart(text = "屏幕截图（图片#$number）："),
                    ImageContentPart(imageUrl = ImageUrl(uri))
                )
            )
        )
    }
}