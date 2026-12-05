package com.lingji.core.llm

import com.lingji.agent.search.DeepSeekKeySource
import com.lingji.agent.search.WebSearchBlockReason
import com.lingji.agent.search.WebSearchGate
import com.lingji.agent.search.WebSearchGate.DeepSeekKeyCandidate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 「开启搜索工具前必须校验 DeepSeek API Key」的单测。
 *
 * 覆盖需求的三个硬条件：已配置 DeepSeek 模型时直接复用 Key；未配置时必须用户自填；
 * 无论哪种来源，只有连接测试通过才允许开启，否则给出可读原因供 UI 回滚开关。
 */
class WebSearchActivationTest {

    private val validKey = "sk-lingji-deepseek-0123456789"

    private fun candidate(isDeepSeek: Boolean, apiKey: String) =
        DeepSeekKeyCandidate(isDeepSeek = isDeepSeek, apiKey = apiKey)

    @Test
    fun `复用模型配置里的 DeepSeek Key`() {
        val configs = listOf(
            candidate(isDeepSeek = false, apiKey = "other-provider-key-1234"),
            candidate(isDeepSeek = true, apiKey = validKey)
        )

        assertEquals(validKey, WebSearchGate.existingDeepSeekKey(configs))
    }

    @Test
    fun `非 DeepSeek 配置与空 Key 都不算可复用`() {
        val configs = listOf(
            candidate(isDeepSeek = false, apiKey = "other-provider-key-1234"),
            candidate(isDeepSeek = true, apiKey = "   ")
        )

        assertEquals(null, WebSearchGate.existingDeepSeekKey(configs))
    }

    @Test
    fun `已有配置优先于用户输入，避免重复输入`() {
        val (source, key) = WebSearchGate.resolveKeySource(existingKey = validKey, userInputKey = "sk-user-typed-key")

        assertEquals(DeepSeekKeySource.EXISTING_MODEL_CONFIG, source)
        assertEquals(validKey, key)
    }

    @Test
    fun `没有可复用配置时才用用户填入的 Key`() {
        val (source, key) = WebSearchGate.resolveKeySource(existingKey = null, userInputKey = "  sk-user-typed-key  ")

        assertEquals(DeepSeekKeySource.USER_INPUT, source)
        assertEquals("sk-user-typed-key", key)
    }

    @Test
    fun `一处都没有时不允许开启`() {
        val result = WebSearchGate.validate(
            existingKey = null,
            userInputKey = "",
            connectionTested = true
        )

        assertFalse(result.allowed)
        assertEquals(WebSearchBlockReason.NO_KEY, result.blockReason)
        assertTrue(result.reasonText.isNotBlank())
    }

    @Test
    fun `形态不合法的 Key 本地拦下，不浪费网络请求`() {
        val result = WebSearchGate.validate(
            existingKey = null,
            userInputKey = "sk short",
            connectionTested = null
        )

        assertFalse(result.allowed)
        assertEquals(WebSearchBlockReason.INVALID_KEY, result.blockReason)
        // 形态没过就不该走到「未测试」这一步，UI 直接提示 Key 有问题
        assertTrue(result.apiKey.isEmpty())
    }

    @Test
    fun `没测过连接时不允许开启`() {
        val result = WebSearchGate.validate(
            existingKey = validKey,
            userInputKey = "",
            connectionTested = null
        )

        assertFalse(result.allowed)
        assertEquals(WebSearchBlockReason.NOT_TESTED, result.blockReason)
        assertEquals(validKey, result.apiKey)
    }

    @Test
    fun `连接测试失败时不允许开启并回显供应商原因`() {
        val result = WebSearchGate.validate(
            existingKey = null,
            userInputKey = validKey,
            connectionTested = false,
            failureText = "DeepSeek API Key 无效或未填写"
        )

        assertFalse(result.allowed)
        assertEquals(WebSearchBlockReason.CONNECTION_FAILED, result.blockReason)
        assertEquals("DeepSeek API Key 无效或未填写", result.reasonText)
    }

    @Test
    fun `连接测试失败且没有原因文本时给出兜底说明`() {
        val result = WebSearchGate.validate(
            existingKey = validKey,
            userInputKey = "",
            connectionTested = false
        )

        assertFalse(result.allowed)
        assertTrue(result.reasonText.isNotBlank())
    }

    @Test
    fun `测试通过后才允许开启并带上生效的 Key`() {
        val result = WebSearchGate.validate(
            existingKey = validKey,
            userInputKey = "",
            connectionTested = true
        )

        assertTrue(result.allowed)
        assertEquals(validKey, result.apiKey)
        assertEquals(DeepSeekKeySource.EXISTING_MODEL_CONFIG, result.keySource)
        assertEquals(null, result.blockReason)
    }

    @Test
    fun `密钥形态校验只认非空无空白且够长，不写死前缀`() {
        assertTrue(WebSearchGate.isWellFormed("anything-long-enough"))
        assertFalse(WebSearchGate.isWellFormed("short"))
        assertFalse(WebSearchGate.isWellFormed("sk-with space inside-key"))
        assertFalse(WebSearchGate.isWellFormed(null))
    }
}
