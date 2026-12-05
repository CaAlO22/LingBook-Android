package com.lingji.app.data.remote.strategy

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.search.DeepSeekWebSearch
import com.lingji.agent.search.WebSearchMode
import com.lingji.app.data.remote.models.ChatMessage
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.APIProvider
import com.lingji.app.domain.model.ThinkingLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 安卓侧的搜索请求构造：两条路径都落在同一个策略里。
 *
 * 判定逻辑本身在共享层（`DeepSeekWebSearch`，已在 :core 单测覆盖），
 * 这里守住的是「安卓的策略确实把共享判定写进了请求体」这一端接线。
 */
class DeepSeekWebSearchRequestTest {

    private val strategy = DeepSeekRequestStrategy()

    private fun settings(
        model: String,
        searchEnabled: Boolean,
        searchApiKey: String = "",
        apiKey: String = "sk-primary-deepseek-key"
    ) = AISettings(
        provider = APIProvider.DEEPSEEK,
        apiKey = apiKey,
        modelName = model,
        thinkingLevel = ThinkingLevel.OFF,
        webSearchEnabled = searchEnabled,
        webSearchApiKey = searchApiKey
    )

    private fun build(
        model: String,
        searchEnabled: Boolean,
        tools: JsonArray? = null,
        searchApiKey: String = "",
        apiKey: String = "sk-primary-deepseek-key"
    ) = strategy.buildChatRequestBody(
        settings = settings(model, searchEnabled, searchApiKey, apiKey),
        messages = listOf(ChatMessage("user", "查一下今天的新闻")),
        stream = false,
        tools = tools,
        temperature = null
    )

    private fun functionTools(vararg names: String): JsonArray = JsonArray().apply {
        names.forEach { name ->
            add(JsonObject().apply {
                addProperty("type", "function")
                add("function", JsonObject().apply { addProperty("name", name) })
            })
        }
    }

    private fun declaresNativeWebSearch(body: Any?): Boolean {
        val json = Gson().toJson(body)
        return json.contains(DeepSeekWebSearch.NATIVE_TOOL_TYPE)
    }

    @Test
    fun pathOneDeclaresNativeWebSearchForAllowlistedModel() {
        val body = build(model = "deepseek-flash", searchEnabled = true)

        assertTrue(Gson().toJson(body), declaresNativeWebSearch(body))
    }

    @Test
    fun pathOneKeepsNativeWebSearchAlongsideAgentTools() {
        // 实测（真实 Key，2026-12-05）：flash + 原生联网工具 + 几十个 function tools 返回 200，
        // 两边都照常工作；退回路径二反而要让模型多调一次按次收费的搜索接口。
        val body = build(
            model = "deepseek-flash",
            searchEnabled = true,
            tools = functionTools("list_subjects", "add_todo", "update_todo")
        )
        val json = Gson().toJson(body)

        assertTrue(json, json.contains(DeepSeekWebSearch.NATIVE_TOOL_TYPE))
        assertTrue(json, json.contains("\"list_subjects\""))
        assertTrue(json, json.contains("\"add_todo\""))
    }

    @Test
    fun pathOneStripsPaidProxyToolFromRequestBody() {
        val json = Gson().toJson(
            build(
                model = "deepseek-flash",
                searchEnabled = true,
                tools = functionTools("web_search", "click")
            )
        )

        assertTrue(json, json.contains(DeepSeekWebSearch.NATIVE_TOOL_TYPE))
        // 原生轮次不给出收费工具名，模型没有可调用它的路径
        assertFalse(json, json.contains("\"web_search\""))
        assertTrue(json, json.contains("\"click\""))
    }

    @Test
    fun legacyDeepSeekModelNamesAlsoUseNativeWebSearch() {
        // 旧名仍由 V4.1-Flash 承接（价格页脚注 1），实测带原生声明返回 200
        listOf("deepseek-v4-flash", "deepseek-chat", "deepseek-reasoner").forEach { model ->
            val json = Gson().toJson(build(model = model, searchEnabled = true))
            assertTrue(model, json.contains(DeepSeekWebSearch.NATIVE_TOOL_TYPE))
        }
    }

    @Test
    fun nonAllowlistedDeepSeekModelKeepsRequestUntouched() {
        val body = build(model = "deepseek-v4-pro", searchEnabled = true, tools = functionTools("list_pages"))
        val json = Gson().toJson(body)

        assertFalse(json, json.contains(DeepSeekWebSearch.NATIVE_TOOL_TYPE))
        assertTrue(json, json.contains("\"list_pages\""))
    }

    @Test
    fun disabledToggleSendsNoSearchDeclaration() {
        val json = Gson().toJson(build(model = "deepseek-flash", searchEnabled = false))

        assertFalse(json, json.contains(DeepSeekWebSearch.NATIVE_TOOL_TYPE))
    }

    @Test
    fun missingKeyDegradesToOff() {
        // 主模型 Key 与搜索 Key 都空着：宁可不开搜索，也不发必然失败的请求
        val body = build(model = "deepseek-flash", searchEnabled = true, searchApiKey = "", apiKey = "")

        assertNull(body.tools)
    }

    @Test
    fun dedicatedSearchKeyIsUsedWhenPrimaryModelIsNotDeepSeek() {
        // 主模型不是 DeepSeek 时，搜索 Key 来自设置里单独填的那枚，走路径二代跑
        val (mode, tools) = DeepSeekWebSearch.resolveRequestTools(
            providerId = APIProvider.OPENAI.name,
            modelName = "gpt-6-astra",
            enabled = true,
            webSearchApiKey = "sk-dedicated-deepseek-key",
            primaryApiKey = "sk-openai-key",
            tools = null
        )

        assertEquals(WebSearchMode.DEEPSEEK_PROXY, mode)
        assertFalse(declaresNativeWebSearch(tools))
        assertTrue(DeepSeekWebSearch.shouldExposeProxyTool(mode))
    }
}
