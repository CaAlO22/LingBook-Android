package com.lingji.desktop.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.desktop.data.agent.DesktopAgentExtras
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.repository.AgentExtrasRepository
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentExtrasRepositoryTest {
    @TempDir lateinit var dir: Path

    @Test fun `memory and MCP CRUD persist across reopen without touching existing meta`() {
        val file = dir.resolve("local-extras.db").toFile()
        val db = LingjiDesktopDb(file)
        val repository = AgentExtrasRepository(db)
        db.write { c -> c.createStatement().use { it.executeUpdate("INSERT INTO meta(key, value) VALUES('unrelated-config', 'keep')") } }
        val memory = repository.saveMemory(content = "用户喜欢纸质书", category = "preference").memory
        val server = repository.saveServer(name = "本地假服务", url = "http://127.0.0.1:12345/mcp", token = "local-fixture-token")
        val updated = repository.saveMemory(memory.id, "用户喜欢纸质小说", "profile").memory
        val updatedServer = repository.saveServer(server.id, "改名的假服务", "http://127.0.0.1:12346/mcp", "changed-fixture-token", false)
        assertEquals(memory.createdAt, updated.createdAt)
        assertTrue(updated.updatedAt > memory.updatedAt)
        assertEquals(server.createdAt, updatedServer.createdAt)
        assertTrue(updatedServer.updatedAt > server.updatedAt)
        assertFalse(updatedServer.toString().contains("changed-fixture-token"))
        db.close()

        val reopened = LingjiDesktopDb(file)
        try {
            val loaded = AgentExtrasRepository(reopened)
            assertEquals(listOf(updated), loaded.memories.value)
            assertEquals(listOf(updatedServer), loaded.servers.value)
            assertEquals(listOf(updated.content), loaded.profile())
            // 同库再次构造必须幂等，不清空任何数据。
            assertEquals(loaded.memories.value, AgentExtrasRepository(reopened).memories.value)
            reopened.read { c -> c.createStatement().use { st ->
                st.executeQuery("SELECT value FROM meta WHERE key='unrelated-config'").use { rs -> assertTrue(rs.next()); assertEquals("keep", rs.getString(1)) }
            } }
            assertTrue(loaded.setServerEnabled(server.id, true).enabled)
            assertEquals(updated, loaded.deleteMemory(memory.id))
            assertNull(loaded.deleteMemory(memory.id))
            loaded.deleteServer(server.id)
        } finally { reopened.close() }
        val finalDb = LingjiDesktopDb(file)
        try {
            val empty = AgentExtrasRepository(finalDb)
            assertTrue(empty.memories.value.isEmpty())
            assertTrue(empty.servers.value.isEmpty())
        } finally { finalDb.close() }
    }

    @Test fun `memory policy deduplicates rejects full profile and evicts oldest facts atomically`() {
        val db = LingjiDesktopDb(dir.resolve("policy.db").toFile())
        try {
            val repository = AgentExtrasRepository(db)
            val original = repository.saveMemory(content = "用户爱猫", category = "preference")
            val duplicate = repository.saveMemory(content = " 用户爱猫 ", category = "fact")
            assertTrue(duplicate.duplicate)
            assertEquals(original.memory, duplicate.memory)
            repeat(20) { repository.saveMemory(content = "用户档案 $it", category = "profile") }
            assertFailsWith<IllegalArgumentException> { repository.saveMemory(content = "档案溢出", category = "profile") }
            assertFailsWith<IllegalArgumentException> { repository.saveMemory(original.memory.id, "移动到满档案", "profile") }
            assertEquals(original.memory, repository.memories.value.first { it.id == original.memory.id })
            repeat(50) { repository.saveMemory(content = "事实 $it") }
            val oldest = repository.memories.value.first { it.category == "fact" }
            val overflow = repository.saveMemory(content = "新事实")
            assertEquals(1, overflow.evicted)
            assertEquals(50, repository.memories.value.count { it.category == "fact" })
            assertFalse(repository.memories.value.any { it.id == oldest.id })
            val moved = repository.saveMemory(original.memory.id, "用户爱猫，移到事实", "fact")
            assertEquals(1, moved.evicted)
            assertTrue(repository.memories.value.any { it.id == original.memory.id && it.category == "fact" })
            assertEquals(20, repository.profile().size)
        } finally { db.close() }
    }

    @Test fun `invalid inputs do not mutate repository`() {
        val db = LingjiDesktopDb(dir.resolve("validation.db").toFile())
        try {
            val repository = AgentExtrasRepository(db)
            assertFailsWith<IllegalArgumentException> { repository.saveMemory(content = " ") }
            assertFailsWith<IllegalArgumentException> { repository.saveMemory(content = "记忆", category = "wrong") }
            listOf("file:///tmp/mcp", "https://user:pass@example.com/mcp", "not-a-url").forEach { url ->
                assertFailsWith<IllegalArgumentException> { repository.saveServer(name = "假服务", url = url) }
            }
            assertFailsWith<IllegalArgumentException> { repository.saveServer(name = "假服务", url = "http://localhost/mcp", token = "x\r\nAuthorization: y") }
            assertTrue(repository.memories.value.isEmpty())
            assertTrue(repository.servers.value.isEmpty())
        } finally { db.close() }
    }

    @Test fun `shared memory tools remember search forget and profile contract`() = runBlocking {
        val db = LingjiDesktopDb(dir.resolve("tools.db").toFile())
        val extras = DesktopAgentExtras(AgentExtrasRepository(db))
        try {
            val tools = extras.memoryTools().associateBy { it.name }
            assertEquals(setOf("remember", "search_memory", "forget_memory"), tools.keys)
            val remembered = JsonParser.parseString(tools.getValue("remember").execute(json("content" to "用户的猫叫团子", "category" to "profile"))).asJsonObject
            val id = remembered.get("id").asString
            assertEquals(listOf("用户的猫叫团子"), extras.profile())
            val result = JsonParser.parseString(tools.getValue("search_memory").execute(json("query" to "团子"))).asJsonObject
            assertEquals(id, result.getAsJsonArray("results")[0].asJsonObject.get("id").asString)
            assertNotNull(remembered.get("created_at"))
            assertTrue(tools.getValue("remember").execute(json("content" to "bad", "category" to "invalid")).contains("INVALID_PARAMETER"))
            assertTrue(tools.getValue("remember").execute(JsonObject()).contains("MISSING_PARAMETER"))
            assertTrue(tools.getValue("forget_memory").execute(json("id" to id)).contains("\"deleted\":true"))
            assertTrue(extras.profile().isEmpty())
            assertTrue(tools.getValue("forget_memory").execute(json("id" to id)).contains("OBJECT_NOT_FOUND"))
        } finally { extras.close(); db.close() }
    }

    private fun json(vararg values: Pair<String, String>) = JsonObject().apply { values.forEach { (key, value) -> addProperty(key, value) } }
}
