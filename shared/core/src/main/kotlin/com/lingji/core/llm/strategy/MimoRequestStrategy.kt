package com.lingji.core.llm.strategy

import com.google.gson.JsonArray
import com.lingji.core.llm.models.ChatMessage
import com.lingji.core.llm.models.ChatRequest
import com.lingji.core.model.AISettings
import com.lingji.core.model.ThinkingLevel
import com.lingji.core.provider.ProviderRegistry
import okhttp3.Request

class MimoRequestStrategy : RequestStrategy {

    override fun applyHeaders(builder: Request.Builder, apiKey: String) {
        builder.header("api-key", apiKey)
    }

    override fun buildChatRequestBody(
        settings: AISettings,
        messages: List<ChatMessage>,
        stream: Boolean,
        tools: JsonArray?,
        temperature: Double?
    ): ChatRequest = ChatRequest(
        model = settings.modelName.ifBlank {
            ProviderRegistry.config(settings.provider).defaultModelId
        },
        messages = messages,
        temperature = temperature ?: 0.7,
        stream = stream,
        thinking = mapOf(
            "type" to if (settings.thinkingLevel == ThinkingLevel.OFF) "disabled" else "enabled"
        ),
        tools = tools
    )
}
