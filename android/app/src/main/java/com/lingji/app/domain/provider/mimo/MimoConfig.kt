package com.lingji.app.domain.provider.mimo

import com.google.gson.JsonObject
import com.lingji.app.R
import com.lingji.app.domain.model.ThinkingLevel
import com.lingji.app.domain.provider.ProviderConfig
import com.lingji.app.domain.provider.ProviderModel
import com.lingji.app.domain.provider.balanceCurrencySymbol
import com.lingji.app.domain.provider.booleanOrNull
import com.lingji.app.domain.provider.stringOrNull

object MimoConfig : ProviderConfig {
    const val PAY_AS_YOU_GO_URL = "https://api.xiaomimimo.com/v1"
    const val TOKEN_PLAN_URL = "https://token-plan-cn.xiaomimimo.com/v1"

    override val id = "XIAOMI"
    override val displayNameRes = R.string.provider_mimo
    override val defaultBaseUrl = PAY_AS_YOU_GO_URL
    override val defaultModelId = "mimo-v2.6-pro"
    override val models = listOf(
        ProviderModel(
            id = "mimo-v2.6-pro",
            name = "MiMo-V2.6-Pro",
            description = "最新旗舰推理模型，全模态，面向长程任务与高价值工作",
            supportsVision = true
        ),
        ProviderModel(
            id = "mimo-v2.6-flash",
            name = "MiMo-V2.6-Flash",
            description = "全模态高效推理，高智能低成本，适合规模化调用",
            supportsVision = true
        ),
        ProviderModel(
            id = "mimo-v2.6-pro-ultraspeed",
            name = "MiMo-V2.6-Pro-UltraSpeed",
            description = "V2.6-Pro 旗舰性能，最高 20 倍推理速度，面向强实时场景",
            supportsVision = true
        )
    )
    /** MiMo 只支持 thinking.type 开关，没有强度档位；默认档位由通用规则推导为 ON（开启）。 */
    override val defaultThinkingLevels = listOf(ThinkingLevel.OFF, ThinkingLevel.ON)
    /**
     * MiMo 在多轮工具调用中依赖完整的历史 reasoning_content；
     * 开启思考时由各 Agent 循环原样回传，关闭思考时仍剥离。
     */
    override val requiresReasoningHistory = true
    override val authHeaderName = "api-key"
    override val authHeaderPrefix = ""

    /** MiMo 官方余额查询接口：GET https://api.xiaomimimo.com/v1/platform/balance。 */
    override val balancePath = "/platform/balance"

    /** MiMo 返回现金 / 赠金 / 授信三段余额，与 DeepSeek 的充值+赠金结构不同，单独解析。 */
    override fun formatBalance(json: JsonObject): String {
        val info = runCatching { json.getAsJsonArray("balance_infos")?.firstOrNull()?.asJsonObject }
            .getOrNull() ?: return "余额信息为空"
        val symbol = balanceCurrencySymbol(info.stringOrNull("currency"))
        val total = info.stringOrNull("total_available") ?: "-"
        val parts = listOfNotNull(
            info.stringOrNull("cash_balance")?.let { "现金 $symbol$it" },
            info.stringOrNull("gift_balance")?.let { "赠金 $symbol$it" },
            info.stringOrNull("credit_available")?.let { "授信 $symbol$it" }
        )
        val frozen = info.stringOrNull("frozen_balance")
            ?.takeIf { it.toDoubleOrNull()?.let { v -> v > 0.0 } == true }
        val text = buildString {
            append(symbol).append(total)
            if (parts.isNotEmpty()) append("（").append(parts.joinToString(" + ")).append("）")
            if (frozen != null) append("，冻结 $symbol$frozen")
        }
        return if (json.booleanOrNull("is_available") == false) "账户余额不可用 · $text" else text
    }
}
