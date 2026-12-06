package com.lingji.desktop.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.tool.MemoryToolSupport
import com.lingji.desktop.data.agent.DesktopAgentExtras
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.repository.AgentExtrasRepository
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 桌面 search_memory 的空结果与检索异常口径（与安卓 `MemorySearchResultTest` 断言同一批共享文案）。
 *
 * 桌面检索读的是仓储的内存快照，正常跑不会抛，所以这里通过 [DesktopAgentExtras] 的
 * `memoryRows` 参数注入失败源，把「无法确认」这条分支也测住——它不能退化成空数组让模型自行发挥。
 */
class MemorySearchResultTest {

    @TempDir lateinit var dir: Path

    private fun json(vararg values: Pair<String, String>) = JsonObject().apply {
        values.forEach { (key, value) -> addProperty(key, value) }
    }

    @Test fun `empty hit carries explicit no fabrication instruction`() = runBlocking {
        val db = LingjiDesktopDb(dir.resolve("empty.db").toFile())
        val extras = DesktopAgentExtras(AgentExtrasRepository(db))
        try {
            val tool = extras.memoryTools().first { it.name == "search_memory" }
            val result = JsonParser.parseString(tool.execute(json("query" to "团子"))).asJsonObject

            assertEquals(0, result.getAsJsonArray("results").size())
            assertEquals(MemoryToolSupport.SEARCH_EMPTY_MESSAGE, result.get("message").asString)
            assertTrue(result.get("message").asString.contains("请勿编造"))
            assertTrue(tool.description.contains(MemoryToolSupport.SEARCH_EMPTY_HINT))
            assertTrue(tool.description.contains(MemoryToolSupport.SEARCH_FAILED_HINT))
        } finally { extras.close(); db.close() }
    }

    @Test fun `retrieval failure says it cannot confirm and forbids fabrication`() = runBlocking {
        val db = LingjiDesktopDb(dir.resolve("failure.db").toFile())
        val extras = DesktopAgentExtras(AgentExtrasRepository(db)) { throw IllegalStateException("记忆库读取失败") }
        try {
            val result = extras.memoryTools().first { it.name == "search_memory" }.execute(json("query" to "团子"))

            assertTrue(result.startsWith("Error: "))
            assertTrue(result.contains("EXECUTION_FAILED"))
            assertTrue(result.contains(MemoryToolSupport.SEARCH_FAILED_HINT))
            assertTrue(result.contains("记忆库读取失败"))
            assertFalse(result.contains(MemoryToolSupport.SEARCH_EMPTY_HINT))
        } finally { extras.close(); db.close() }
    }

    @Test fun `cancelled retrieval propagates instead of becoming a tool error`() = runBlocking {
        val db = LingjiDesktopDb(dir.resolve("cancel.db").toFile())
        val extras = DesktopAgentExtras(AgentExtrasRepository(db)) { throw kotlinx.coroutines.CancellationException("已停止") }
        try {
            val tool = extras.memoryTools().first { it.name == "search_memory" }
            val thrown = runCatching { tool.execute(json("query" to "团子")) }.exceptionOrNull()

            assertTrue(thrown is kotlinx.coroutines.CancellationException, "期望 CancellationException 原样上抛，实际 $thrown")
        } finally { extras.close(); db.close() }
    }

    @Test fun `hits return the usual payload without an empty-result message`() = runBlocking {
        val db = LingjiDesktopDb(dir.resolve("hit.db").toFile())
        val extras = DesktopAgentExtras(AgentExtrasRepository(db))
        try {
            val tools = extras.memoryTools().associateBy { it.name }
            tools.getValue("remember").execute(json("content" to "用户的猫叫团子", "category" to "event"))
            val result = JsonParser.parseString(tools.getValue("search_memory").execute(json("query" to "团子"))).asJsonObject
            val first = result.getAsJsonArray("results")[0].asJsonObject

            assertEquals("用户的猫叫团子", first.get("content").asString)
            assertEquals("event", first.get("category").asString)
            assertTrue(first.has("created_at"))
            assertFalse(result.has("message"), "命中时不应附带空结果提示")
        } finally { extras.close(); db.close() }
    }
}
