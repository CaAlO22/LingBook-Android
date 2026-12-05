package com.lingji.app.domain.tool

import com.google.gson.JsonArray
import com.lingji.agent.search.DeepSeekWebSearch
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.data.search.WebSearchConfigStore
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索开关与工具暴露的关系（安卓侧）。
 *
 * 开关关着时不能把 `web_search` 挂给模型：它必然返回「没有可用 Key」，
 * 只会白花一轮工具调用。开关开着时才进 schema。
 */
class WebSearchToolExposureTest {

    private val repo = mockk<SubjectRepository>()

    private fun registry(searchEnabled: Boolean): ToolRegistry {
        val store = mockk<WebSearchConfigStore>(relaxed = true)
        every { store.enabled } returns searchEnabled
        return createTestToolRegistry(repo, webSearchConfigStore = store)
    }

    private fun functionNames(tools: JsonArray): List<String> =
        tools.map {
            it.asJsonObject.getAsJsonObject("function").get("name").asString
        }

    @Test
    fun searchDisabledHidesWebSearch() {
        val registry = registry(searchEnabled = false)
        val names = registry.getAllTools().map { it.name }

        assertFalse(names.contains(DeepSeekWebSearch.PROXY_TOOL_NAME))
        assertFalse(functionNames(registry.toOpenAITools()).contains(DeepSeekWebSearch.PROXY_TOOL_NAME))
    }

    @Test
    fun searchEnabledExposesWebSearch() {
        val registry = registry(searchEnabled = true)
        val names = registry.getAllTools().map { it.name }

        assertTrue(names.contains(DeepSeekWebSearch.PROXY_TOOL_NAME))
        assertTrue(functionNames(registry.toOpenAITools()).contains(DeepSeekWebSearch.PROXY_TOOL_NAME))
    }

    @Test
    fun schemaSizeFollowsExposedTools() {
        val registry = registry(searchEnabled = true)

        // MCP 在这些用例里是空列表，schema 数量应与暴露的工具数一致
        assertEquals(registry.getAllTools().size, registry.toOpenAITools().size())
    }

    @Test
    fun disabledToolIsStillExecutableSoInFlightTurnsDoNotBreak() {
        // 用户在 agent 跑到一半时关掉开关：历史里已声明的工具仍能执行，只是不再对外声明。
        val registry = registry(searchEnabled = false)

        assertNotNull(registry.getTool(DeepSeekWebSearch.PROXY_TOOL_NAME))
    }

    @Test
    fun webSearchIsAllowedInSingleNoteScope() {
        assertTrue(ScopedToolRegistry.SINGLE_NOTE_TOOLS.contains(DeepSeekWebSearch.PROXY_TOOL_NAME))
    }

    @Test
    fun singleNoteScopeCarriesWebSearchWhenEnabled() {
        val scoped = ScopedToolRegistry(
            toolRegistry = registry(searchEnabled = true),
            subjectId = "subject-1",
            allowedToolNames = ScopedToolRegistry.SINGLE_NOTE_TOOLS
        )

        assertTrue(functionNames(scoped.toOpenAITools()).contains(DeepSeekWebSearch.PROXY_TOOL_NAME))
    }

    @Test
    fun singleNoteScopeHidesWebSearchWhenDisabled() {
        val scoped = ScopedToolRegistry(
            toolRegistry = registry(searchEnabled = false),
            subjectId = "subject-1",
            allowedToolNames = ScopedToolRegistry.SINGLE_NOTE_TOOLS
        )

        assertFalse(functionNames(scoped.toOpenAITools()).contains(DeepSeekWebSearch.PROXY_TOOL_NAME))
    }

    @Test
    fun webSearchSchemaDeclaresQueryAsRequired() {
        val tool = registry(searchEnabled = true).getTool(DeepSeekWebSearch.PROXY_TOOL_NAME)!!
        val schema = tool.toOpenAITool().asJsonObject.getAsJsonObject("function")

        assertEquals(DeepSeekWebSearch.PROXY_TOOL_NAME, schema.get("name").asString)
        assertEquals("query", schema.getAsJsonObject("parameters").getAsJsonArray("required")[0].asString)
        assertTrue(schema.getAsJsonObject("parameters").getAsJsonObject("properties").has("count"))
    }
}
