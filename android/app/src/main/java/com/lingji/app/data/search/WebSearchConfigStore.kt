package com.lingji.app.data.search

import android.content.Context
import com.lingji.agent.search.DeepSeekKeySource
import com.lingji.app.domain.model.APIProvider
import com.lingji.app.domain.model.ModelConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 「搜索工具」的本地配置（SharedPreferences）。
 *
 * 刻意不进 Room：`settings` 表加一列就要 bump 数据库版本并写迁移，
 * 而这只是一个供应商侧能力的开关加一枚密钥，不值得动 schema。
 * 同一套做法在仓库里已有先例（`SyncConfigStore` 把同步开关与令牌放这里）。
 *
 * 键值语义：
 * - [enabled]：总开关。只有在 [com.lingji.agent.search.WebSearchGate] 校验通过
 *   且连接测试成功后才会被写成 true，UI 负责失败时回滚。
 * - [customApiKey]：用户单独填入的 DeepSeek Key。模型配置里已有可用的 DeepSeek Key 时
 *   不写这一项（复用即可），避免同一枚密钥存两处、改一处漏一处。
 */
@Singleton
class WebSearchConfigStore @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 搜索工具总开关。 */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    /** 用户单独填写的 DeepSeek API Key（仅在没有可复用的模型配置时才用）。 */
    var customApiKey: String
        get() = prefs.getString(KEY_CUSTOM_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_API_KEY, value.trim()).apply()

    /** 上次校验通过时 Key 的来源，用于设置页说明「复用了哪个模型配置」。 */
    var keySource: String
        get() = prefs.getString(KEY_SOURCE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SOURCE, value).apply()

    /** 上次校验通过时复用的模型配置 id；为空表示用的是单独填写的 Key。 */
    var keyModelConfigId: String
        get() = prefs.getString(KEY_MODEL_CONFIG_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MODEL_CONFIG_ID, value).apply()

    /** 最近一次连接测试的结果说明，仅供设置页回显。 */
    var lastTestMessage: String
        get() = prefs.getString(KEY_LAST_TEST_MSG, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_TEST_MSG, value).apply()

    var lastTestPassed: Boolean
        get() = prefs.getBoolean(KEY_LAST_TEST_OK, false)
        set(value) = prefs.edit().putBoolean(KEY_LAST_TEST_OK, value).apply()

    private fun reusableConfig(configs: List<ModelConfig>): ModelConfig? =
        configs.firstOrNull { it.provider == APIProvider.DEEPSEEK && it.apiKey.isNotBlank() }

    /**
     * 模型配置里可直接复用的 DeepSeek Key（取第一个填了 Key 的）；没有则 null。
     *
     * 单独拆出来是因为设置页要区分「复用」与「用户自己填」两种来源：
     * 复用时不该把这枚 Key 再抄一份写进搜索设置，否则改一处漏一处。
     */
    fun reusableKeyFromConfigs(configs: List<ModelConfig>): String? =
        reusableConfig(configs)?.apiKey?.trim()?.takeIf { it.isNotEmpty() }

    /** 复用来源对应的模型配置 id，供设置页说明「复用了哪一条配置」；非复用场景为空串。 */
    fun reusableKeyConfigId(configs: List<ModelConfig>): String = reusableConfig(configs)?.id ?: ""

    /**
     * 解析当前生效的 DeepSeek Key。
     *
     * 优先复用模型配置里已有的 DeepSeek Key（需求：不重复输入），
     * 找不到才退回用户单独填写的那枚。返回 null 表示无可用 Key，开关必须关掉。
     */
    fun resolveApiKey(configs: List<ModelConfig>): String? =
        reusableKeyFromConfigs(configs) ?: customApiKey.trim().takeIf { it.isNotEmpty() }

    /** 记录本次校验采用的来源，供设置页展示。 */
    fun recordKeySource(source: DeepSeekKeySource, modelConfigId: String) {
        prefs.edit()
            .putString(KEY_SOURCE, source.name)
            .putString(KEY_MODEL_CONFIG_ID, modelConfigId)
            .apply()
    }

    /** 关闭开关时清掉测试痕迹，避免下次一进设置页就显示「上次已通过」。 */
    fun clearTestState() {
        prefs.edit()
            .remove(KEY_LAST_TEST_OK)
            .remove(KEY_LAST_TEST_MSG)
            .apply()
    }

    /**
     * 模型配置里的 DeepSeek Key 被删掉或改空后，把开关一起关掉。
     *
     * 返回是否发生了自动关闭，调用方据此提示用户。
     */
    fun enforceKeyAvailability(configs: List<ModelConfig>): Boolean {
        if (!enabled) return false
        if (resolveApiKey(configs) != null) return false
        enabled = false
        clearTestState()
        return true
    }

    companion object {
        private const val PREFS_NAME = "web_search_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_CUSTOM_API_KEY = "custom_api_key"
        private const val KEY_SOURCE = "key_source"
        private const val KEY_MODEL_CONFIG_ID = "key_model_config_id"
        private const val KEY_LAST_TEST_OK = "last_test_ok"
        private const val KEY_LAST_TEST_MSG = "last_test_msg"
    }
}
