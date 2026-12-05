package com.lingji.app.domain.tool.page

import com.lingji.agent.image.InMemoryImageStore
import com.google.gson.JsonObject
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.model.NotebookPage
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PageToolsTest {

    private val repo = mockk<SubjectRepository>()
    private val imageStore = InMemoryImageStore()
    private val tools = PageTools.create(repo, imageStore)
    private val toolMap = tools.associateBy { it.name }

    private val testSubject = Subject(
        id = "s1", title = "Math", type = SubjectType.NOTEBOOK,
        pages = listOf(
            NotebookPage(id = "p1", title = "Page 1", content = "Content 1"),
            NotebookPage(id = "p2", title = "Page 2", content = "Content 2")
        )
    )

    private val fragmentSubject = Subject(id = "s2", title = "Random Notes", type = SubjectType.FRAGMENT)
    private val todoSubject = Subject(id = "s3", title = "每日委托", type = SubjectType.TODO)

    @Test
    fun create_returnsFiveTools() {
        assertEquals(5, tools.size)
    }

    @Test
    fun list_pages_fragmentType_returnsError() = runTest {
        coEvery { repo.getSubjectByIdOnce("s2") } returns fragmentSubject
        val params = JsonObject().apply { addProperty("subject_id", "s2") }
        val result = toolMap["list_pages"]!!.execute(params)
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("碎片笔记不支持页面操作"))
    }

    @Test
    fun get_page_fragmentType_returnsError() = runTest {
        coEvery { repo.getSubjectByIdOnce("s2") } returns fragmentSubject
        val params = JsonObject().apply {
            addProperty("subject_id", "s2")
            addProperty("page_id", "p1")
        }
        val result = toolMap["get_page"]!!.execute(params)
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("碎片笔记不支持页面操作"))
    }

    @Test
    fun create_page_fragmentType_returnsError() = runTest {
        coEvery { repo.getSubjectByIdOnce("s2") } returns fragmentSubject
        val params = JsonObject().apply {
            addProperty("subject_id", "s2")
            addProperty("title", "New Page")
        }
        val result = toolMap["create_page"]!!.execute(params)
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("碎片笔记不支持页面操作"))
    }

    @Test
    fun update_page_fragmentType_returnsError() = runTest {
        coEvery { repo.getSubjectByIdOnce("s2") } returns fragmentSubject
        val params = JsonObject().apply {
            addProperty("subject_id", "s2")
            addProperty("page_id", "p1")
            addProperty("title", "Updated Title")
        }
        val result = toolMap["update_page"]!!.execute(params)
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("碎片笔记不支持页面操作"))
    }

    @Test
    fun delete_page_fragmentType_returnsError() = runTest {
        coEvery { repo.getSubjectByIdOnce("s2") } returns fragmentSubject
        val params = JsonObject().apply {
            addProperty("subject_id", "s2")
            addProperty("page_id", "p1")
        }
        val result = toolMap["delete_page"]!!.execute(params)
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("碎片笔记不支持页面操作"))
    }

    // ── TODO 类型同样不能写页面（原实现漏了这一条脏数据路径） ──

    @Test
    fun create_page_todoType_isRejectedWithStructuredError() = runTest {
        coEvery { repo.getSubjectByIdOnce("s3") } returns todoSubject
        val params = JsonObject().apply {
            addProperty("subject_id", "s3")
            addProperty("title", "New Page")
        }
        val result = toolMap["create_page"]!!.execute(params)
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("\"code\":\"UNSUPPORTED_FOR_SUBJECT_TYPE\""))
        assertTrue(result.contains("\"subject_type\":\"TODO\""))
        assertTrue(result.contains("add_todo"))
        coVerify(exactly = 0) { repo.addPage(any(), any()) }
    }

    @Test
    fun list_pages_returnsArray() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns testSubject
        val params = JsonObject().apply { addProperty("subject_id", "s1") }
        val result = toolMap["list_pages"]!!.execute(params)
        assertTrue(result.contains("\"id\":\"p1\""))
        assertTrue(result.contains("\"title\":\"Page 1\""))
    }

    @Test
    fun get_page_returnsContent() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns testSubject
        val params = JsonObject().apply {
            addProperty("subject_id", "s1")
            addProperty("page_id", "p1")
        }
        val result = toolMap["get_page"]!!.execute(params)
        assertTrue(result.contains("\"id\":\"p1\""))
        assertTrue(result.contains("\"content\":\"Content 1\""))
    }

    @Test
    fun get_page_byIndex_returnsSecondPage() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns testSubject
        val params = JsonObject().apply {
            addProperty("subject_id", "s1")
            addProperty("page_index", 1)
        }
        val result = toolMap["get_page"]!!.execute(params)
        assertTrue(result.contains("\"id\":\"p2\""))
        assertTrue(result.contains("\"content\":\"Content 2\""))
    }

    @Test
    fun get_page_byTitle_returnsPage() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns testSubject
        val params = JsonObject().apply {
            addProperty("subject_id", "s1")
            addProperty("page_title", "Page 1")
        }
        val result = toolMap["get_page"]!!.execute(params)
        assertTrue(result.contains("\"id\":\"p1\""))
    }

    @Test
    fun get_page_withoutLocator_returnsStructuredError() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns testSubject
        val params = JsonObject().apply { addProperty("subject_id", "s1") }
        val result = toolMap["get_page"]!!.execute(params)
        assertTrue(result.contains("\"code\":\"MISSING_PARAMETER\""))
        assertTrue(result.contains("page_id"))
    }

    @Test
    fun get_page_notFound_returnsError() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns testSubject
        val params = JsonObject().apply {
            addProperty("subject_id", "s1")
            addProperty("page_id", "nope")
        }
        val result = toolMap["get_page"]!!.execute(params)
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("\"code\":\"OBJECT_NOT_FOUND\""))
    }

    @Test
    fun create_page_callsAddPage() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns testSubject
        coEvery { repo.addPage("s1", any()) } returns Unit
        val params = JsonObject().apply {
            addProperty("subject_id", "s1")
            addProperty("title", "New Page")
        }
        val result = toolMap["create_page"]!!.execute(params)
        coVerify { repo.addPage("s1", any()) }
        assertTrue(result.contains("\"id\""))
    }

    @Test
    fun update_page_callsUpdatePage() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns testSubject
        coEvery { repo.updatePage("s1", any()) } returns Unit
        val params = JsonObject().apply {
            addProperty("subject_id", "s1")
            addProperty("page_id", "p1")
            addProperty("title", "Updated Title")
        }
        val result = toolMap["update_page"]!!.execute(params)
        assertTrue(result.contains("\"success\":true"))
        coVerify { repo.updatePage("s1", any()) }
    }

    @Test
    fun delete_page_callsDeletePage() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns testSubject
        coEvery { repo.deletePage("s1", "p1") } returns Unit
        val params = JsonObject().apply {
            addProperty("subject_id", "s1")
            addProperty("page_id", "p1")
        }
        val result = toolMap["delete_page"]!!.execute(params)
        assertTrue(result.contains("\"success\":true"))
        coVerify { repo.deletePage("s1", "p1") }
    }
}
