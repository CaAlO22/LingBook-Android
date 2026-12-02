package com.lingji.desktop.data.repository

import com.google.gson.Gson
import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import com.lingji.core.model.ThinkingLevel
import com.lingji.core.provider.ProviderRegistry
import com.lingji.desktop.data.db.LingjiDesktopDb

/**
 * AI 设置持久化：存在 meta 表（key = ai_settings），JSON 仅包含桌面端使用的字段。
 * 用独立 DTO 而不是直接序列化 AISettings，避免 Gson 反序列化 Kotlin 默认值失效。
 */
class SettingsRepository(private val db: LingjiDesktopDb) {

    private val gson = Gson()

    private data class Stored(
        val provider: String? = null,
        val baseUrl: String? = null,
        val apiKey: String? = null,
        val modelName: String? = null,
        val thinkingLevel: String? = null,
    )

    fun load(): AISettings {
        val stored = db.read { c ->
            c.prepareStatement("SELECT value FROM meta WHERE key = 'ai_settings'").use { ps ->
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        runCatching { gson.fromJson(rs.getString(1), Stored::class.java) }.getOrNull()
                    } else null
                }
            }
        }
        val provider = runCatching { APIProvider.valueOf(stored?.provider.orEmpty()) }
            .getOrDefault(APIProvider.OPENAI)
        val config = ProviderRegistry.config(provider)
        return AISettings(
            provider = provider,
            baseUrl = stored?.baseUrl?.takeIf { it.isNotBlank() } ?: config.defaultBaseUrl,
            apiKey = stored?.apiKey.orEmpty(),
            modelName = stored?.modelName?.takeIf { it.isNotBlank() } ?: config.defaultModelId,
            thinkingLevel = runCatching { ThinkingLevel.valueOf(stored?.thinkingLevel.orEmpty()) }
                .getOrDefault(config.defaultThinkingLevel),
        )
    }

    fun save(settings: AISettings) {
        val stored = Stored(
            provider = settings.provider.name,
            baseUrl = settings.baseUrl,
            apiKey = settings.apiKey,
            modelName = settings.modelName,
            thinkingLevel = settings.thinkingLevel.name,
        )
        db.write { c ->
            c.prepareStatement("INSERT OR REPLACE INTO meta(key, value) VALUES('ai_settings', ?)").use { ps ->
                ps.setString(1, gson.toJson(stored))
                ps.executeUpdate()
            }
        }
    }
}
