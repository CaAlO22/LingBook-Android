package com.lingji.core.agent.desktop

import com.lingji.agent.prompt.SystemPromptBuilder
import com.lingji.agent.tool.MemoryToolSupport
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 记忆使用规则与 search_memory 返回口径必须对得上：
 * 提示词里说的是「没命中会看到这句、失败会看到那句」，两处引用同一常量，
 * 避免一端改词后模型被要求「坦率说印象不深」这类含糊说法，转而自行编造。
 */
class MemoryPromptRuleTest {

    private fun prompt(scope: SystemPromptBuilder.Scope) = SystemPromptBuilder.build(
        scope = scope,
        memories = emptyList(),
        assistantEnabled = false,
        device = WindowsDeviceProfile(),
        now = 0L
    )

    @Test
    fun bothScopes_quoteTheExactEmptyAndFailureInstructions() {
        listOf(SystemPromptBuilder.Scope.GLOBAL, SystemPromptBuilder.Scope.SINGLE_NOTE).forEach { scope ->
            val text = prompt(scope)
            assertTrue(text.contains(MemoryToolSupport.SEARCH_EMPTY_HINT), "$scope 提示词应写明空结果口径")
            assertTrue(text.contains(MemoryToolSupport.SEARCH_FAILED_HINT), "$scope 提示词应写明检索失败口径")
            assertFalse(text.contains("坦率说印象不深"), "$scope 提示词不应再留含糊说法")
        }
    }

    @Test
    fun retrievalRule_stillForbidsFabrication() {
        val text = prompt(SystemPromptBuilder.Scope.GLOBAL)
        assertTrue(text.contains("绝不编造"), "记忆规则要明确要求不编造")
        assertTrue(text.contains("search_memory"), "记忆规则要指向实际工具")
    }
}
