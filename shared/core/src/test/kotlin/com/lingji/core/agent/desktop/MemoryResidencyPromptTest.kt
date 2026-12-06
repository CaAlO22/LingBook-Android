package com.lingji.core.agent.desktop

import com.lingji.agent.prompt.MemoryResidency
import com.lingji.agent.prompt.SystemPromptBuilder
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 记忆按类别常驻系统提示词的口径。
 *
 * 档案 / 偏好 / 事件三类全量注入，事实仍走 search_memory：常驻类别一旦定错，
 * 要么模型看不到本该知道的稳定信息，要么把量最大的兜底类别永久塞进每条提示词。
 * 这里把「谁常驻、谁检索」和分段结构钉住，改任何一端都会立刻失败。
 */
class MemoryResidencyPromptTest {

    private val memories = listOf(
        "profile" to "用户叫小林",
        "preference" to "习惯晚上十点后不聊工作",
        "event" to "用户 2026-12-08 出差",
        "fact" to "用户的项目代号是灯塔"
    )

    private fun prompt(entries: List<Pair<String, String>> = memories) = SystemPromptBuilder.build(
        scope = SystemPromptBuilder.Scope.GLOBAL,
        memories = entries,
        assistantEnabled = false,
        device = WindowsDeviceProfile(),
        now = 0L
    )

    /** 只认收尾标签：记忆规则那段正文里会提到 `<long_term_memory>` 这个标签名，开标签不能当证据。 */
    private fun hasMemoryBlock(text: String) = text.contains("</long_term_memory>")

    @Test
    fun residentCategories_areGroupedByTitleIntoLongTermMemory() {
        val text = prompt()

        assertTrue(text.contains("<user_profile>\n- 用户叫小林\n</user_profile>"), "档案单独成段")
        assertTrue(text.contains("【偏好】\n- 习惯晚上十点后不聊工作"), "偏好按类别成组")
        assertTrue(text.contains("【事件】\n- 用户 2026-12-08 出差"), "事件按类别成组")
        assertTrue(text.indexOf("【偏好】") < text.indexOf("【事件】"), "偏好排在事件之前")
    }

    @Test
    fun facts_stayOutOfThePromptAndPointToSearch() {
        val text = prompt()

        assertFalse(text.contains("用户的项目代号是灯塔"), "事实不常驻")
        assertTrue(text.contains("事实（fact）类记忆不常驻"), "规则要写明事实靠检索")
    }

    @Test
    fun noEntriesWithoutProfile_leaveNoEmptyLongTermMemoryBlock() {
        val text = prompt(listOf("fact" to "用户的项目代号是灯塔"))

        assertFalse(hasMemoryBlock(text), "没有常驻条目就不该有空段落")
        assertTrue(text.contains("暂无档案"), "档案为空时保留占位说明")
    }

    @Test
    fun singleNoteScope_keepsTheSameMemorySections() {
        val text = SystemPromptBuilder.build(
            scope = SystemPromptBuilder.Scope.SINGLE_NOTE,
            memories = memories,
            assistantEnabled = false,
            device = WindowsDeviceProfile(),
            now = 0L
        )

        assertTrue(hasMemoryBlock(text))
        assertFalse(text.contains("用户的项目代号是灯塔"))
    }

    @Test
    fun residencyTable_listsExactlyThreeCategories() {
        assertTrue(MemoryResidency.RESIDENT.any { it.first == "profile" && it.second == "档案" })
        assertTrue(MemoryResidency.GROUPED.map { it.first } == listOf("preference", "event"))
        assertFalse(MemoryResidency.GROUPED.any { it.first == "profile" }, "档案不在分组段里重复")
    }
}
