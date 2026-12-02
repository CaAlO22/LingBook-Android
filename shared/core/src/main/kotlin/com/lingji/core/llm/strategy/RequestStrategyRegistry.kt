package com.lingji.core.llm.strategy

import com.lingji.core.model.APIProvider

object RequestStrategyRegistry {
    fun get(provider: APIProvider): RequestStrategy = when (provider) {
        APIProvider.OPENAI -> OpenAIRequestStrategy()
        APIProvider.DOUBAO -> VolcanoRequestStrategy()
        APIProvider.XIAOMI -> MimoRequestStrategy()
        APIProvider.BAILIAN -> BailianRequestStrategy()
        APIProvider.ZHIPU -> ZhipuRequestStrategy()
        APIProvider.DEEPSEEK -> DeepSeekRequestStrategy()
        APIProvider.KIMI -> KimiRequestStrategy()
        APIProvider.HUNYUAN -> HunyuanRequestStrategy()
    }
}
