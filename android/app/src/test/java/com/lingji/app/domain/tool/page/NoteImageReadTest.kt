package com.lingji.app.domain.tool.page

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.loop.ToolImageInjection
import com.lingji.agent.tool.NoteImageSupport
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.model.NotebookPage
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「agent 读不到笔记里的图片」的复现与回归。
 *
 * 复现方式（修复前）：给一篇 NOTEBOOK 的页面正文塞一张 `![图示](data:image/png;base64,...)`，
 * 再让 agent 调 get_page —— 返回体是 `stripDataImages` 后的「[图片1]」，
 * 模型只知道这里有图，永远拿不到像素，只能凭空编「图片显示的是……」。
 *
 * 修复后：图片走对话 ImageStore → `image_numbers` → AgentLoop 的多模态注入。
 * 这里连注入侧一起验，确保编号真的能被 ToolImageInjection 解析成图片 part。
 */
class NoteImageReadTest {

    private val repo = mockk<SubjectRepository>()
    private val store = InMemoryImageStore()
    private val png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUg=="

    private fun page(content: String) = Subject(
        id = "s1",
        title = "相册",
        type = SubjectType.NOTEBOOK,
        pages = listOf(NotebookPage(id = "p1", title = "第一页", content = content))
    )

    private fun params(vararg pairs: Pair<String, Any>): JsonObject = JsonObject().apply {
        pairs.forEach { (k, v) ->
            when (v) {
                is String -> addProperty(k, v)
                is Number -> addProperty(k, v)
                is Boolean -> addProperty(k, v)
                else -> addProperty(k, v.toString())
            }
        }
    }

    private fun tools() = PageTools.create(repo, store).associateBy { it.name }

    @Test
    fun getPage_returnsImageNumbersAndPlaceholder() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns page("看图\n![图示]($png)\n后面还有字")

        val out = tools().getValue("get_page").execute(params("subject_id" to "s1", "page_index" to 0))
        println("ANDROID get_page => $out")

        assertTrue(out, out.contains("\"content\":\"看图\\n[图片#1]\\n后面还有字\""))
        assertTrue(out, out.contains("\"image_numbers\":[1]"))
        assertFalse("返回体不该再夹 base64", out.contains("base64"))
        // 图片本身完整入册，没有被截断
        assertEquals(png, store.getImage(1))

        // 注入侧真的能凭编号还原成多模态 part
        val parts = ToolImageInjection.imageParts(out, store, Gson())
        assertEquals(1, parts.size)
        assertEquals(png, parts.first().imageUrl.url)
    }

    @Test
    fun getPage_withoutImages_keepsOldShape() = runTest {
        val plain = page("纯文字页面")
        coEvery { repo.getSubjectByIdOnce("s1") } returns plain

        val out = tools().getValue("get_page").execute(params("subject_id" to "s1", "page_index" to 0))

        // 没有图片时返回体形态与改动前一致：不多任何 image_* 字段
        assertEquals(
            """{"id":"p1","title":"第一页","content":"纯文字页面","updated_at":${plain.pages!!.first().updatedAt}}""",
            out
        )
        assertFalse(out, out.contains("image_numbers"))
        assertEquals(0, store.getImageCount())
    }

    @Test
    fun getPage_capsImagesPerResultAndReportsOmitted() = runTest {
        val many = (1..6).joinToString("\n") { "![第${it}张](data:image/png;base64,IMG$it)" }
        coEvery { repo.getSubjectByIdOnce("s1") } returns page(many)

        val out = tools().getValue("get_page").execute(params("subject_id" to "s1", "page_index" to 0))
        println("ANDROID get_page(cap) => $out")

        val numbers = Gson().fromJson(out, JsonObject::class.java).getAsJsonArray("image_numbers").map { it.asInt }
        assertEquals(NoteImageSupport.MAX_IMAGES_PER_RESULT, numbers.size)
        assertTrue(out, out.contains("\"image_omitted\":2"))
        // 超出上限的图只留占位，绝不出现被截断的数据
        assertTrue(out, out.contains("未注入"))
        assertFalse(out, out.contains("base64"))
        assertEquals(NoteImageSupport.MAX_IMAGES_PER_RESULT, store.getImageCount())
    }

    @Test
    fun getAggregatedNote_alsoInjectsInlineImages() = runTest {
        val subject = Subject(
            id = "s9",
            title = "碎片",
            type = SubjectType.FRAGMENT,
            aggregatedNote = "# 碎片\n![图]($png)"
        )
        coEvery { repo.getSubjectByIdOnce("s9") } returns subject
        val noteTools = com.lingji.app.domain.tool.note.NoteTools.create(repo, store).associateBy { it.name }

        val out = noteTools.getValue("get_aggregated_note").execute(params("subject_id" to "s9"))

        assertTrue(out, out.contains("[图片#1]"))
        assertTrue(out, out.contains("\"image_numbers\":[1]"))
        assertEquals(png, store.getImage(1))
    }

    /** 非标准 data URI（缺 ;base64,）也必须被剥离，raw 数据不能进模型上下文。 */
    @Test
    fun extract_stripsNonStandardDataUri() {
        val payload = NoteImageSupport.extract("前 ![x](data:image/png,RAW) 后", store)
        assertEquals("前 [图片] 后", payload.text)
        assertEquals(0, store.getImageCount())
    }
}
