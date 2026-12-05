package com.lingji.agent.search

/** 开启搜索时使用的 DeepSeek Key 来自哪里。 */
enum class DeepSeekKeySource {
    /** 复用「模型配置」里已存在的 DeepSeek 配置，用户无需重复输入。 */
    EXISTING_MODEL_CONFIG,

    /** 用户在搜索设置里单独填入的 DeepSeek API Key。 */
    USER_INPUT,

    /** 一处都没有，无法开启。 */
    UNAVAILABLE
}

/** 开关校验不通过的原因。 */
enum class WebSearchBlockReason {
    /** 没有任何 DeepSeek Key。 */
    NO_KEY,

    /** Key 形态明显不合法（空/含空白/过短），不必浪费一次网络请求。 */
    INVALID_KEY,

    /** 还没有做过连接测试。 */
    NOT_TESTED,

    /** 连接测试失败。 */
    CONNECTION_FAILED
}

/**
 * 搜索开关的校验结论。
 *
 * 只有 [allowed] 为 true 时才允许把开关置为已开启；[allowed] 为 false 时
 * UI 必须回滚开关并展示 [reasonText]，不允许保存为已开启。
 */
data class WebSearchActivation(
    val allowed: Boolean,
    val apiKey: String = "",
    val keySource: DeepSeekKeySource = DeepSeekKeySource.UNAVAILABLE,
    val blockReason: WebSearchBlockReason? = null,
    /** 供应商或本端给出的可读原因，失败时展示给用户。 */
    val reasonText: String = ""
)

/**
 * 「开启搜索前必须校验 DeepSeek API Key」的纯逻辑（单一真源）。
 *
 * 规则：
 * 1. 现有模型配置里已有可用的 DeepSeek Key → 直接复用，不需要用户重复输入；
 * 2. 否则使用用户当场填入的 Key；
 * 3. 无论 Key 来自哪里，都必须「测试连接成功」才允许开启；
 *    形态明显不合法的 Key 先本地拦下，避免无谓的网络往返与计费；
 * 4. 任一环节不满足都返回不允许，UI 据此回滚开关。
 *
 * 说明：这里不把 DeepSeek 的 Key 前缀写死成 `sk-`。官方文档没有声明固定格式，
 * 写死会在密钥格式调整时误伤真实可用的 Key；形态校验只做「非空、无空白、长度足够」。
 */
object WebSearchGate {

    /** 明显过短的字符串不会是有效密钥；留出余量，避免误杀。 */
    private const val MIN_KEY_LENGTH = 12

    /** 从模型配置列表里挑一个可用的 DeepSeek Key（取第一个填了 Key 的）。 */
    fun existingDeepSeekKey(configs: List<DeepSeekKeyCandidate>): String? =
        configs.firstOrNull { it.isDeepSeek && isWellFormed(it.apiKey) }?.apiKey?.trim()

    /**
     * 决定使用哪个 Key。已有的优先，缺失才用用户输入的。
     */
    fun resolveKeySource(existingKey: String?, userInputKey: String?): Pair<DeepSeekKeySource, String> {
        val existing = existingKey?.trim().orEmpty()
        if (isWellFormed(existing)) return DeepSeekKeySource.EXISTING_MODEL_CONFIG to existing
        val input = userInputKey?.trim().orEmpty()
        if (isWellFormed(input)) return DeepSeekKeySource.USER_INPUT to input
        // 两个都不可用时，把「用户填了但形态不对」的原始输入带回给上层做更准确的提示。
        return DeepSeekKeySource.UNAVAILABLE to input.ifEmpty { existing }
    }

    /** 密钥形态粗校验：非空、无空白字符、长度足够。 */
    fun isWellFormed(apiKey: String?): Boolean {
        val key = apiKey?.trim().orEmpty()
        if (key.length < MIN_KEY_LENGTH) return false
        return !key.any { it.isWhitespace() }
    }

    /**
     * 完整校验。[connectionTested] 为 null 表示用户还没点过「测试连接」。
     *
     * @param existingKey 现有模型配置中可用的 DeepSeek Key（可为空）
     * @param userInputKey 用户在搜索设置里填入的 Key（可为空）
     * @param connectionTested 连接测试结果：null 未测；true 通过；false 失败
     * @param failureText 连接失败时供应商返回的说明
     */
    fun validate(
        existingKey: String?,
        userInputKey: String?,
        connectionTested: Boolean?,
        failureText: String = ""
    ): WebSearchActivation {
        val (source, key) = resolveKeySource(existingKey, userInputKey)
        if (source == DeepSeekKeySource.UNAVAILABLE) {
            return if (userInputKey.isNullOrBlank() && existingKey.isNullOrBlank()) {
                WebSearchActivation(
                    allowed = false,
                    blockReason = WebSearchBlockReason.NO_KEY,
                    reasonText = "还没有可用的 DeepSeek API Key：请添加一个 DeepSeek 模型配置，或在这里填入 Key"
                )
            } else {
                WebSearchActivation(
                    allowed = false,
                    keySource = source,
                    blockReason = WebSearchBlockReason.INVALID_KEY,
                    reasonText = "API Key 看起来不完整：请检查是否有多余空格或换行，长度也不应少于 $MIN_KEY_LENGTH 个字符"
                )
            }
        }
        return when (connectionTested) {
            null -> WebSearchActivation(
                allowed = false,
                apiKey = key,
                keySource = source,
                blockReason = WebSearchBlockReason.NOT_TESTED,
                reasonText = "请先「测试连接」成功后再开启搜索工具"
            )

            false -> WebSearchActivation(
                allowed = false,
                apiKey = key,
                keySource = source,
                blockReason = WebSearchBlockReason.CONNECTION_FAILED,
                reasonText = failureText.ifBlank { "连接测试失败，请确认 Key 是否有效、账号是否有余额" }
            )

            true -> WebSearchActivation(
                allowed = true,
                apiKey = key,
                keySource = source
            )
        }
    }

    /** [existingDeepSeekKey] 的输入项：只关心「是不是 DeepSeek」和「有没有 Key」。 */
    data class DeepSeekKeyCandidate(
        val isDeepSeek: Boolean,
        val apiKey: String
    )
}
