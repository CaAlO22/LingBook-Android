package com.lingji.core.provider.deepseek

import com.lingji.core.model.ThinkingLevel
import com.lingji.core.provider.ProviderConfig
import com.lingji.core.provider.ProviderModel

object DeepSeekConfig : ProviderConfig {
    const val DEEPSEEK_URL = "https://api.deepseek.com"

    override val id = "DEEPSEEK"
    override val displayNameKey = "provider_deepseek"
    override val defaultBaseUrl = DEEPSEEK_URL
    override val defaultModelId = "deepseek-flash"
    override val models = listOf(
        ProviderModel(
            id = "deepseek-flash",
            name = "DeepSeek-V4.1-Flash",
            description = "最新旗舰，1M 上下文，原生多模态，性能与成本全面超越 V4-Pro",
            supportsVision = true
        ),
        ProviderModel(
            id = "deepseek-v4-pro",
            name = "DeepSeek-V4-Pro",
            description = "上一代旗舰，1M 上下文，通用对话、推理与 Agent 任务"
        )
    )
    /** DeepSeek 支持 thinking.type 开关 + reasoning_effort（low/high/max）。 */
    override val defaultThinkingLevels = listOf(
        ThinkingLevel.OFF,
        ThinkingLevel.LOW,
        ThinkingLevel.HIGH,
        ThinkingLevel.MAX
    )
    override val authHeaderName = "Authorization"
    override val authHeaderPrefix = "Bearer "

    /** DeepSeek 官方余额查询接口：GET https://api.deepseek.com/user/balance。 */
    override val balancePath = "/user/balance"
}
