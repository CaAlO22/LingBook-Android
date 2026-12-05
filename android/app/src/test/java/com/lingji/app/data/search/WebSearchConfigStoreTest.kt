package com.lingji.app.data.search

import android.content.Context
import android.content.SharedPreferences
import com.lingji.app.domain.model.APIProvider
import com.lingji.app.domain.model.ModelConfig
import com.lingji.app.domain.model.ThinkingLevel
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索配置的 Key 复用与自动关闭（SharedPreferences 存储）。
 *
 * 这里用 mocked SharedPreferences 而不是 Robolectric：要验的只是
 * 「优先复用模型配置里的 DeepSeek Key」这条策略，与 Android 框架无关。
 * 开关不落 Room，是为了不动数据库版本（见 WebSearchConfigStore 的类注释）。
 */
class WebSearchConfigStoreTest {

    /** 写进 prefs 的值，优先于初始快照，模拟「先写后读」的真实时序。 */
    private val written = mutableMapOf<String, Any?>()

    private fun storeWith(initial: Map<String, Any?>): WebSearchConfigStore {
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putBoolean(any(), any()) } answers {
            written[firstArg()] = secondArg<Boolean>()
            editor
        }
        every { editor.putString(any(), any()) } answers {
            written[firstArg()] = secondArg<String>()
            editor
        }
        every { editor.remove(any()) } answers {
            // 真实 prefs 移除后读不到值；这里写 null 占位，让读取回落到默认值而不是初始快照
            written[firstArg<String>()] = null
            editor
        }

        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getBoolean(any(), any()) } answers {
            val key = firstArg<String>()
            ((if (written.containsKey(key)) written[key] else initial[key]) as? Boolean) ?: secondArg()
        }
        every { prefs.getString(any(), any()) } answers {
            val key = firstArg<String>()
            ((if (written.containsKey(key)) written[key] else initial[key]) as? String) ?: secondArg()
        }
        every { prefs.edit() } returns editor

        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        return WebSearchConfigStore(context)
    }

    private fun config(id: String, provider: APIProvider, apiKey: String) = ModelConfig(
        id = id,
        alias = id,
        provider = provider,
        baseUrl = "https://api.deepseek.com",
        apiKey = apiKey,
        modelName = "deepseek-flash",
        thinkingLevel = ThinkingLevel.OFF,
        createdAt = 0L,
        updatedAt = 0L
    )

    @Test
    fun reusesKeyFromDeepSeekModelConfig() {
        val store = storeWith(mapOf("custom_api_key" to "sk-user-typed-key"))
        val configs = listOf(
            config("openai", APIProvider.OPENAI, "sk-openai-key"),
            config("ds", APIProvider.DEEPSEEK, "sk-from-deepseek-config")
        )

        // 已有可用的 DeepSeek 模型配置 → 直接复用，用户不必再输一遍
        assertEquals("sk-from-deepseek-config", store.resolveApiKey(configs))
        assertEquals("ds", store.reusableKeyConfigId(configs))
    }

    @Test
    fun fallsBackToCustomKeyWhenNoDeepSeekConfigured() {
        val store = storeWith(mapOf("custom_api_key" to "  sk-user-typed-key  "))

        assertEquals(
            "sk-user-typed-key",
            store.resolveApiKey(listOf(config("openai", APIProvider.OPENAI, "sk-openai-key")))
        )
    }

    @Test
    fun noKeyAnywhereMeansNothingToReuse() {
        val store = storeWith(emptyMap())

        assertNull(store.resolveApiKey(listOf(config("ds", APIProvider.DEEPSEEK, "   "))))
        assertNull(store.reusableKeyFromConfigs(listOf(config("ds", APIProvider.DEEPSEEK, ""))))
    }

    @Test
    fun clearingTestStateRemovesStalePass() {
        val store = storeWith(
            mapOf(
                "enabled" to true,
                "last_test_ok" to true,
                "last_test_msg" to "连接测试成功"
            )
        )

        assertTrue(store.lastTestPassed)
        store.clearTestState()

        assertFalse(store.lastTestPassed)
        assertEquals("", store.lastTestMessage)
    }

    @Test
    fun autoDisablesWhenReusedKeyIsDeleted() {
        val store = storeWith(
            mapOf(
                "enabled" to true,
                "custom_api_key" to "",
                "last_test_ok" to true,
                "last_test_msg" to "连接测试成功"
            )
        )

        // 复用的 DeepSeek 配置被删掉后，留下的「已开启」只会让每轮搜索注定失败
        assertTrue(store.enforceKeyAvailability(listOf(config("openai", APIProvider.OPENAI, "sk-openai-key"))))
        assertFalse(store.enabled)
        assertFalse(store.lastTestPassed)
    }

    @Test
    fun keepsToggleWhenCustomKeyStillWorks() {
        val store = storeWith(
            mapOf("enabled" to true, "custom_api_key" to "sk-standalone-deepseek-key")
        )

        assertFalse(
            store.enforceKeyAvailability(listOf(config("openai", APIProvider.OPENAI, "sk-openai-key")))
        )
        assertTrue(store.enabled)
    }

    @Test
    fun disabledToggleIsLeftAloneByAvailabilityCheck() {
        val store = storeWith(emptyMap())

        assertFalse(store.enforceKeyAvailability(emptyList()))
        assertTrue(written.isEmpty())
    }
}
