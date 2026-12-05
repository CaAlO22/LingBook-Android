package com.lingji.app.domain.tool.subject

import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.SubjectSummaryDao
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.model.TempTodo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubjectToolsTest {

    private val repo = mockk<SubjectRepository>()
    private val summaryDao = mockk<SubjectSummaryDao>()
    private val tools = SubjectTools.create(repo, summaryDao)
    private val toolMap = tools.associateBy { it.name }

    init {
        // list_subjects / get_subject 现在会读文件夹归属，严格 mock 需要显式打桩
        coEvery { repo.getAllFolders() } returns flowOf(emptyList())
    }

    @Test
    fun create_returnsFiveTools() {
        assertEquals(5, tools.size)
        assertTrue(toolMap.containsKey("list_subjects"))
        assertTrue(toolMap.containsKey("get_subject"))
        assertTrue(toolMap.containsKey("create_subject"))
        assertTrue(toolMap.containsKey("delete_subject"))
        assertTrue(toolMap.containsKey("rename_subject"))
    }

    @Test
    fun list_subjects_returnsJsonArray() = runTest {
        coEvery { repo.getAllSubjects() } returns flowOf(
            listOf(
                Subject(id = "s1", title = "Math", type = SubjectType.NOTEBOOK),
                Subject(id = "s2", title = "Physics", type = SubjectType.FRAGMENT)
            )
        )
        val result = toolMap["list_subjects"]!!.execute(JsonObject())
        assertTrue(result.contains("\"id\":\"s1\""))
        assertTrue(result.contains("\"title\":\"Math\""))
        assertTrue(result.contains("\"type\":\"NOTEBOOK\""))
    }

    /**
     * 临时代办的载体笔记只在界面展示层被过滤，工具层读的是仓储原始列表，
     * 所以 agent 仍能在笔记列表里看到并定位它（用户说「看下我的临时代办」时可用）。
     */
    @Test
    fun list_subjects_still_includes_temp_todo_carrier_note() = runTest {
        coEvery { repo.getAllSubjects() } returns flowOf(
            listOf(
                Subject(id = "s1", title = "Math", type = SubjectType.NOTEBOOK),
                Subject(id = TempTodo.SUBJECT_ID, title = TempTodo.TITLE, type = SubjectType.TODO)
            )
        )
        val result = toolMap["list_subjects"]!!.execute(JsonObject())
        assertTrue(result, result.contains("\"id\":\"${TempTodo.SUBJECT_ID}\""))
        assertTrue(result, result.contains("\"title\":\"${TempTodo.TITLE}\""))
    }

    @Test
    fun get_subject_returnsOverview() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns Subject(
            id = "s1", title = "Math", type = SubjectType.NOTEBOOK,
            fragments = listOf(), unmergedFragments = listOf(),
            pages = listOf()
        )
        val params = JsonObject().apply { addProperty("subject_id", "s1") }
        val result = toolMap["get_subject"]!!.execute(params)
        assertTrue(result.contains("\"id\":\"s1\""))
        assertTrue(result.contains("\"title\":\"Math\""))
        assertTrue(result.contains("\"todo_count\":0"))
    }

    @Test
    fun get_subject_notFound_returnsStructuredError() = runTest {
        coEvery { repo.getSubjectByIdOnce("nope") } returns null
        val params = JsonObject().apply { addProperty("subject_id", "nope") }
        val result = toolMap["get_subject"]!!.execute(params)
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("\"code\":\"SUBJECT_NOT_FOUND\""))
    }

    @Test
    fun create_subject_callsRepoInsert() = runTest {
        coEvery { repo.insert(any()) } returns Unit
        val params = JsonObject().apply {
            addProperty("title", "New Note")
            addProperty("type", "notebook")
        }
        val result = toolMap["create_subject"]!!.execute(params)
        coVerify { repo.insert(any()) }
        assertTrue(result.contains("\"id\""))
        assertTrue(result.contains("\"title\":\"New Note\""))
    }

    /** Agent 之前只能建 NOTEBOOK / FRAGMENT，无法创建待办笔记。 */
    @Test
    fun create_subject_todo_createsTodoType() = runTest {
        var captured: Subject? = null
        coEvery { repo.insert(any()) } answers { captured = firstArg(); Unit }
        val params = JsonObject().apply {
            addProperty("title", "每日委托")
            addProperty("type", "todo")
        }
        val result = toolMap["create_subject"]!!.execute(params)
        assertTrue(result.contains("\"type\":\"TODO\""))
        assertEquals(SubjectType.TODO, captured?.type)
    }

    @Test
    fun create_subject_unknownType_returnsInvalidParameter() = runTest {
        val params = JsonObject().apply {
            addProperty("title", "x")
            addProperty("type", "KANBAN")
        }
        val result = toolMap["create_subject"]!!.execute(params)
        assertTrue(result.contains("\"code\":\"INVALID_PARAMETER\""))
        coVerify(exactly = 0) { repo.insert(any()) }
    }

    @Test
    fun delete_subject_callsRepoDelete() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns Subject(id = "s1", title = "Math", type = SubjectType.NOTEBOOK)
        coEvery { repo.delete("s1") } returns Unit
        coEvery { summaryDao.deleteBySubjectId("s1") } returns Unit
        val params = JsonObject().apply { addProperty("subject_id", "s1") }
        val result = toolMap["delete_subject"]!!.execute(params)
        assertTrue(result.contains("\"success\":true"))
        coVerify { repo.delete("s1") }
        coVerify { summaryDao.deleteBySubjectId("s1") }
    }

    @Test
    fun delete_subject_missingId_doesNotDelete() = runTest {
        coEvery { repo.getSubjectByIdOnce("gone") } returns null
        val params = JsonObject().apply { addProperty("subject_id", "gone") }
        val result = toolMap["delete_subject"]!!.execute(params)
        assertTrue(result.contains("\"code\":\"SUBJECT_NOT_FOUND\""))
        coVerify(exactly = 0) { repo.delete(any()) }
    }

    @Test
    fun rename_subject_callsRepoRename() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns Subject(id = "s1", title = "Math", type = SubjectType.NOTEBOOK)
        coEvery { repo.rename("s1", "New Title") } returns Unit
        val params = JsonObject().apply {
            addProperty("subject_id", "s1")
            addProperty("new_title", "New Title")
        }
        val result = toolMap["rename_subject"]!!.execute(params)
        assertTrue(result.contains("\"success\":true"))
        coVerify { repo.rename("s1", "New Title") }
    }
}
