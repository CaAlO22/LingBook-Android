package com.lingji.app.domain.tool.memory

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.tool.MemoryToolSupport
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.entities.AgentMemoryEntity
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * search_memory 的空结果与检索异常口径。
 *
 * 只回一个空 `results` 数组时，模型会顺着用户问题「回忆」出不存在的条目，
 * 因此无命中与读库失败都必须在返回体里写清不能编造；命中时的返回结构保持原样。
 * 文案取自共享层 `MemoryToolSupport`，与桌面端断言同一常量，避免两端措辞漂移。
 */
class MemorySearchResultTest {

    private val dao = mockk<AgentMemoryDao>()

    private val tool by lazy { MemoryTools.create(dao).first { it.name == "search_memory" } }

    private fun memory(content: String, category: String = "fact") = AgentMemoryEntity(
        id = "memory-${content.hashCode()}",
        content = content,
        category = category,
        createdAt = 1L,
        updatedAt = 1L
    )

    private suspend fun search(vararg values: Pair<String, String>) = tool.execute(
        JsonObject().apply { values.forEach { (key, value) -> addProperty(key, value) } }
    )

    @Test
    fun emptyResult_carriesExplicitNoFabricationInstructionInsteadOfBareEmptyArray() = runTest {
        coEvery { dao.getAllOnce() } returns listOf(memory("用户喜欢纸质书"))

        val result = JsonParser.parseString(search("query" to "团子")).asJsonObject

        assertTrue(result.getAsJsonArray("results").isEmpty)
        assertEquals(MemoryToolSupport.SEARCH_EMPTY_MESSAGE, result.get("message").asString)
        assertTrue(result.get("message").asString.contains("请勿编造"))
    }

    @Test
    fun emptyMemoryTable_alsoReturnsTheNoFabricationInstruction() = runTest {
        coEvery { dao.getAllOnce() } returns emptyList()

        val result = JsonParser.parseString(search("query" to "团子")).asJsonObject

        assertTrue(result.getAsJsonArray("results").isEmpty)
        assertEquals(MemoryToolSupport.SEARCH_EMPTY_MESSAGE, result.get("message").asString)
    }

    @Test
    fun retrievalFailure_saysItCannotConfirmAndForbidsFabrication() = runTest {
        coEvery { dao.getAllOnce() } throws IllegalStateException("db corrupt")

        val result = search("query" to "团子")

        assertTrue(result.startsWith("Error: "))
        assertTrue(result.contains("EXECUTION_FAILED"))
        assertTrue(result.contains(MemoryToolSupport.SEARCH_FAILED_HINT))
        assertTrue(result.contains("db corrupt"))
        assertFalse(result.contains(MemoryToolSupport.SEARCH_EMPTY_HINT))
    }

    @Test
    fun cancellation_stillPropagatesInsteadOfBecomingAToolError() = runTest {
        coEvery { dao.getAllOnce() } throws CancellationException("用户已停止")

        val thrown = runCatching { search("query" to "团子") }.exceptionOrNull()

        assertTrue("期望 CancellationException 原样上抛，实际 $thrown", thrown is CancellationException)
    }

    @Test
    fun hits_returnSamePayloadAsBeforeWithoutTheEmptyMessage() = runTest {
        val entry = memory("用户养了一只叫团子的猫", "event")
        coEvery { dao.getAllOnce() } returns listOf(entry)

        val result = JsonParser.parseString(search("query" to "团子")).asJsonObject
        val first = result.getAsJsonArray("results")[0].asJsonObject

        assertEquals(entry.id, first.get("id").asString)
        assertEquals(entry.content, first.get("content").asString)
        assertEquals("event", first.get("category").asString)
        assertTrue(first.has("created_at"))
        assertFalse("命中时不应附带空结果提示", result.has("message"))
    }

    @Test
    fun toolDescription_tellsTheModelWhatAnEmptyHitLooksLike() {
        assertTrue(tool.description.contains(MemoryToolSupport.SEARCH_EMPTY_HINT))
        assertTrue(tool.description.contains(MemoryToolSupport.SEARCH_FAILED_HINT))
    }
}
