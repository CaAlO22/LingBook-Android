package com.lingji.app.domain.tool

import com.google.gson.JsonObject
import com.lingji.app.data.repository.SubjectRepository
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRegistryTest {

    private val repo = mockk<SubjectRepository>()

    private val registry = createTestToolRegistry(repo)

    @Test
    fun getAllTools_returnsRegisteredTools() {
        assertTrue(registry.getAllTools().size >= 28)
    }

    @Test
    fun getTool_returnsToolByName() {
        assertNotNull(registry.getTool("list_subjects"))
        assertNotNull(registry.getTool("create_page"))
        assertNotNull(registry.getTool("summarize_all_notes"))
        assertNotNull(registry.getTool("list_todos"))
        assertNotNull(registry.getTool("add_todo"))
        assertNotNull(registry.getTool("update_todo"))
        assertNotNull(registry.getTool("delete_todo"))
        assertNotNull(registry.getTool("set_todo_list_reminder"))
    }

    @Test
    fun getTool_unknownReturnsNull() {
        assertEquals(null, registry.getTool("nonexistent"))
    }

    @Test
    fun executeTool_unknownReturnsStructuredError() = runTest {
        val result = registry.executeTool("nonexistent", JsonObject())
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("\"code\":\"UNKNOWN_TOOL\""))
        assertTrue(result.contains("nonexistent"))
    }

    @Test
    fun toOpenAITools_returnsJsonArray() {
        val arr = registry.toOpenAITools()
        assertEquals(registry.getAllTools().size, arr.size())
        val first = arr[0].asJsonObject
        assertEquals("function", first.get("type").asString)
        assertNotNull(first.getAsJsonObject("function").get("name"))
    }

    @Test
    fun todoToolsAreInSingleNoteScope() {
        assertTrue(ScopedToolRegistry.SINGLE_NOTE_TOOLS.containsAll(
            setOf("list_todos", "add_todo", "update_todo", "delete_todo")
        ))
    }

    @Test
    fun toolNamesAreUnique() {
        val names = registry.getAllTools().map { it.name }
        assertEquals(names.size, names.toSet().size)
    }
}
