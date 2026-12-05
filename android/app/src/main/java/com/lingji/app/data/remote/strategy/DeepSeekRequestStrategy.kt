package com.lingji.app.data.remote.strategy

import com.google.gson.JsonArray
import com.lingji.agent.search.DeepSeekWebSearch
import com.lingji.app.data.remote.models.ChatMessage
import com.lingji.app.data.remote.models.ChatRequest
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.ThinkingLevel
import com.lingji.app.domain.provider.ProviderRegistry
import okhttp3.Request

class DeepSeekRequestStrategy : RequestStrategy {

    override fun applyHeaders(builder: Request.Builder, apiKey: String) {
        builder.header("Authorization", "Bearer $apiKey")
    }

    override fun buildChatRequestBody(
        settings: AISettings,
        messages: List<ChatMessage>,
        stream: Boolean,
        tools: JsonArray?,
        temperature: Double?
    ): ChatRequest {
        val model = settings.modelName.ifBlank {
            ProviderRegistry.config(settings.provider).defaultModelId
        }
        // 搜索开关在这里落到请求体：命中原生联网白名单就声明 deepseek_web_search，
        // 其余情况交给共享的 web_search 工具（路径二），判定见 DeepSeekWebSearch。
        val requestTools = DeepSeekWebSearch.resolveRequestTools(
            providerId = DeepSeekWebSearch.PROVIDER_ID,
            modelName = model,
            enabled = settings.webSearchEnabled,
            webSearchApiKey = settings.webSearchApiKey,
            primaryApiKey = settings.apiKey,
            tools = tools
        ).second
        return ChatRequest(
            model = model,
            messages = messages,
            temperature = temperature ?: 0.7,
            stream = stream,
            thinking = mapOf(
                "type" to if (settings.thinkingLevel == ThinkingLevel.OFF) "disabled" else "enabled"
            ),
            reasoningEffort = settings.thinkingLevel.toEffort(),
            tools = requestTools
        )
    }

    private fun ThinkingLevel.toEffort(): String? = when (this) {
        ThinkingLevel.OFF -> null
        ThinkingLevel.LOW -> "low"
        ThinkingLevel.ON, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH -> "high"
        ThinkingLevel.MAX -> "max"
    }
}
