package com.lingji.core.agent.desktop

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.loop.ToolImageInjection
import com.lingji.core.model.NotebookPage
import com.lingji.core.model.Subject
import com.lingji.core.model.SubjectType
import com.lingji.core.model.fullNoteContent
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 断言失败时把整串实际值打出来，方便从 test-results XML 直接读金标准差异。 */
private fun assertContains(haystack: String, needle: String) =
    assertTrue(haystack.contains(needle), "缺少片段：$needle；实际：$haystack")

/**
 * 桌面端的移动工具与笔记图片读取，与手机端逐字节对齐（仓库约定：同名同参同返回）。
 *
 * 这里的金标准串与安卓 `AgentMoveToolsTest` / `NoteImageReadTest` 完全相同：
 * 任何一端改动渲染口径，两边就会有一侧变红，这正是把渲染逻辑放进共享层的意义。
 */
class DesktopMoveAndImageTest {

    private val png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUg=="

    private class FakeStore(
        val subjects: MutableList<Subject>,
        val folders: MutableList<com.lingji.core.model.Folder>
    ) : DesktopNoteStore {
        var moveSubjectCalls = 0
        var moveFolderCalls = 0
        var lastSubjectFolder: String? = "?"
        var lastFolderParent: String? = "?"

        override suspend fun listSubjects() = subjects.map { NoteSubject(it.id, it.title, it.type.name, it.folderId) }
        override suspend fun listFolders() = folders.map { NoteFolder(it.id, it.name, it.parentId, it.orderIndex) }
        override suspend fun createSubject(title: String, type: String) = NoteSubject("new", title, type)
        override suspend fun createPage(subjectId: String, title: String, content: String): NotePage? = null

        override suspend fun getSubject(subjectId: String): NoteDetail? {
            val s = subjects.firstOrNull { it.id == subjectId } ?: return null
            return NoteDetail(
                id = s.id,
                title = s.title,
                type = s.type.name,
                folderId = s.folderId,
                pages = s.pages.orEmpty().map { NotePageContent(it.id, it.title, it.content, it.updatedAt) },
                body = s.fullNoteContent()
            )
        }

        override suspend fun moveSubject(subjectId: String, folderId: String?): Boolean {
            val index = subjects.indexOfFirst { it.id == subjectId }
            if (index < 0) return false
            if (folderId != null && folders.none { it.id == folderId }) return false
            moveSubjectCalls++
            lastSubjectFolder = folderId
            subjects[index] = subjects[index].copy(folderId = folderId)
            return true
        }

        override suspend fun moveFolder(folderId: String, parentId: String?): Boolean {
            val index = folders.indexOfFirst { it.id == folderId }
            if (index < 0) return false
            if (parentId != null && folders.none { it.id == parentId }) return false
            moveFolderCalls++
            lastFolderParent = parentId
            folders[index] = folders[index].copy(parentId = parentId)
            return true
        }
    }

    private val school = com.lingji.core.model.Folder(id = "f-school", name = "学校", parentId = null, orderIndex = 1)
    private val math = com.lingji.core.model.Folder(id = "f-math", name = "数学", parentId = "f-school", orderIndex = 0)
    private val desk = com.lingji.core.model.Folder(id = "f-desk", name = "书桌", parentId = null, orderIndex = 2)

    private fun store() = FakeStore(
        subjects = mutableListOf(
            Subject(id = "s1", title = "几何", type = SubjectType.NOTEBOOK, folderId = null, pages = mutableListOf())
        ),
        folders = mutableListOf(school, math, desk)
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

    private fun tools(imageStore: InMemoryImageStore = InMemoryImageStore()) =
        DesktopNoteTools.create(store(), imageStore).associateBy { it.name }

    @Test
    fun moveTools_areRegisteredWithSameParametersAsPhone() {
        val map = tools()
        assertTrue(map.keys.containsAll(listOf("move_subject_to_folder", "move_folder_to_folder")))
        assertEquals(
            listOf("subject_id", "target_folder_id"),
            map.getValue("move_subject_to_folder").parameters.getAsJsonObject("properties").keySet().sorted()
        )
        assertEquals(
            listOf("folder_id", "target_folder_id"),
            map.getValue("move_folder_to_folder").parameters.getAsJsonObject("properties").keySet().sorted()
        )
        // 描述与手机端共用同一份常量，杜绝「桌面端多说一句」的漂移
        assertEquals(com.lingji.agent.tool.MoveSupport.MOVE_SUBJECT_DESCRIPTION, map.getValue("move_subject_to_folder").description)
        assertEquals(com.lingji.agent.tool.MoveSupport.MOVE_FOLDER_DESCRIPTION, map.getValue("move_folder_to_folder").description)
    }

    @Test
    fun moveSubjectToFolder_returnsPhoneGoldenBody() = runBlocking {
        val store = store()
        val tool = DesktopNoteTools.create(store, InMemoryImageStore()).first { it.name == "move_subject_to_folder" }

        val out = tool.execute(params("subject_id" to "s1", "target_folder_id" to "f-math"))

        assertEquals("f-math", store.lastSubjectFolder)
        assertEquals("""{"success":true,"subject_id":"s1","location":"学校 / 数学","folder_id":"f-math"}""", out)
    }

    @Test
    fun moveSubjectToRoot_returnsPhoneGoldenBody() = runBlocking {
        val store = store().apply {
            subjects[0] = subjects[0].copy(folderId = "f-math")
        }
        val tool = DesktopNoteTools.create(store, InMemoryImageStore()).first { it.name == "move_subject_to_folder" }

        val out = tool.execute(params("subject_id" to "s1"))

        assertEquals(null, store.lastSubjectFolder)
        assertEquals("""{"success":true,"subject_id":"s1","location":"根目录"}""", out)
    }

    @Test
    fun moveSubject_missingTarget_errorsWithoutWriting() = runBlocking {
        val store = store()
        val tool = DesktopNoteTools.create(store, InMemoryImageStore()).first { it.name == "move_subject_to_folder" }

        val out = tool.execute(params("subject_id" to "s1", "target_folder_id" to "f-ghost"))

        assertContains(out, "\"code\":\"OBJECT_NOT_FOUND\"")
        assertEquals(0, store.moveSubjectCalls)
        assertEquals("?", store.lastSubjectFolder)
    }

    @Test
    fun moveFolderToFolder_returnsPhoneGoldenBody() = runBlocking {
        val store = store()
        val tool = DesktopNoteTools.create(store, InMemoryImageStore()).first { it.name == "move_folder_to_folder" }

        val out = tool.execute(params("folder_id" to "f-math", "target_folder_id" to "f-desk"))

        assertEquals("f-desk", store.lastFolderParent)
        assertEquals(
            """{"success":true,"folder_id":"f-math","path":"书桌 / 数学","location":"书桌","parent_id":"f-desk"}""",
            out
        )
    }

    @Test
    fun moveFolder_intoDescendant_isRejected() = runBlocking {
        val store = store()
        val tool = DesktopNoteTools.create(store, InMemoryImageStore()).first { it.name == "move_folder_to_folder" }

        val loop = tool.execute(params("folder_id" to "f-school", "target_folder_id" to "f-math"))
        val self = tool.execute(params("folder_id" to "f-school", "target_folder_id" to "f-school"))

        assertContains(loop, "成环")
        assertContains(self, "它自己里面")
        assertEquals(0, store.moveFolderCalls)
    }

    @Test
    fun listPages_matchesPhoneShape() = runBlocking {
        val store = store().apply {
            subjects[0] = subjects[0].copy(
                pages = mutableListOf(
                    NotebookPage(id = "p1", title = "第一页", content = "A", updatedAt = 11L),
                    NotebookPage(id = "p2", title = "第二页", content = "B", updatedAt = 22L)
                )
            )
        }
        val tool = DesktopNoteTools.create(store, InMemoryImageStore()).first { it.name == "list_pages" }

        assertEquals("""[{"id":"p1","title":"第一页","order":0},{"id":"p2","title":"第二页","order":1}]""", tool.execute(params("subject_id" to "s1")))
    }

    @Test
    fun getPage_injectsInlineImageLikePhone() = runBlocking {
        val store = store().apply {
            subjects[0] = subjects[0].copy(
                pages = mutableListOf(NotebookPage(id = "p1", title = "第一页", content = "看图\n![图示]($png)", updatedAt = 11L))
            )
        }
        val imageStore = InMemoryImageStore()
        val tool = DesktopNoteTools.create(store, imageStore).first { it.name == "get_page" }

        val out = tool.execute(params("subject_id" to "s1", "page_index" to 0))
        println("DESKTOP get_page => $out")

        assertEquals("""{"id":"p1","title":"第一页","content":"看图\n[图片#1]","updated_at":11,"image_numbers":[1]}""", out)
        assertEquals(png, imageStore.getImage(1))
        val parts = ToolImageInjection.imageParts(out, imageStore, Gson())
        assertEquals(1, parts.size)
        assertEquals(png, parts.first().imageUrl.url)
    }

    @Test
    fun getAggregatedNote_injectsImagesFromBody() = runBlocking {
        val store = store().apply {
            subjects[0] = subjects[0].copy(
                pages = mutableListOf(NotebookPage(id = "p1", title = "标题", content = "![图]($png)", updatedAt = 5L))
            )
        }
        val imageStore = InMemoryImageStore()
        val tool = DesktopNoteTools.create(store, imageStore).first { it.name == "get_aggregated_note" }

        val out = tool.execute(params("subject_id" to "s1"))

        assertContains(out, "[图片#1]")
        assertContains(out, "\"image_numbers\":[1]")
        assertEquals(png, imageStore.getImage(1))
    }

    @Test
    fun nonNotebookSubject_isRejectedForPageTools() = runBlocking {
        val store = store().apply {
            subjects[0] = subjects[0].copy(type = SubjectType.FRAGMENT)
        }
        val tool = DesktopNoteTools.create(store, InMemoryImageStore()).first { it.name == "get_page" }

        val out = tool.execute(params("subject_id" to "s1", "page_index" to 0))

        assertContains(out, "\"code\":\"UNSUPPORTED_FOR_SUBJECT_TYPE\"")
        assertFalse(out.contains("image_numbers"), out)
    }

    /** 无视觉模型：不注入图片，但必须给出一条明确说明，不能静默丢弃。 */
    @Test
    fun toolImageInjection_degradedNoteIsExplicit() {
        val imageStore = InMemoryImageStore()
        val out = """{"content":"看图\n[图片#1]","image_numbers":[1,2]}"""
        val messages = mutableListOf<com.lingji.agent.llm.ChatMessage>()

        assertEquals(listOf(1, 2), ToolImageInjection.referencedImageNumbers(out, Gson()))
        ToolImageInjection.appendUnsupportedNote(ToolImageInjection.referencedImageNumbers(out, Gson()), messages)

        assertEquals(1, messages.size)
        val text = (messages.first().content as List<*>).first() as com.lingji.agent.llm.TextContentPart
        assertContains(text.text, "工具附图说明")
        assertContains(text.text, "2 张图片")
        assertContains(text.text, "1、2")
        val content = messages.first().content as List<*>
        assertTrue(content.none { it is com.lingji.agent.llm.ImageContentPart }, content.toString())
        assertEquals(0, imageStore.getImageCount())
    }

    /** 普通文本结果、错误串、非 JSON 结果都不该被当成附图。 */
    @Test
    fun toolImageInjection_ignoresNonImageResults() {
        assertEquals(emptyList<Int>(), ToolImageInjection.referencedImageNumbers("not json", Gson()))
        assertEquals(emptyList<Int>(), ToolImageInjection.referencedImageNumbers("""{"content":"无图"}""", Gson()))
        assertEquals(
            listOf(7),
            ToolImageInjection.referencedImageNumbers("""{"image_number":7}""", Gson())
        )
    }
}
