package com.lingji.core.agent.desktop

import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import com.lingji.agent.prompt.SystemPromptBuilder
import com.lingji.agent.tool.Tool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 桌面端「agent 看不到文件夹」的回归：与手机端 AgentFolderVisibilityTest 用同一组数据，
 * 断言两端 list_folders / list_subjects 的返回体逐字段一致。
 */
class DesktopFolderVisibilityTest {

    private val school = NoteFolder(id = "f-school", name = "学校", parentId = null, orderIndex = 1)
    private val math = NoteFolder(id = "f-math", name = "数学", parentId = "f-school", orderIndex = 0)

    private val notes = listOf(
        NoteSubject("s1", "几何", "NOTEBOOK", folderId = "f-math"),
        NoteSubject("s2", "语文", "NOTEBOOK", folderId = "f-school"),
        NoteSubject("s3", "随笔", "FRAGMENT", folderId = null)
    )

    private class FakeStore(
        private val subjects: List<NoteSubject>,
        private val folders: List<NoteFolder>
    ) : DesktopNoteStore {
        override suspend fun listSubjects() = subjects
        override suspend fun createSubject(title: String, type: String) = NoteSubject("new", title, type)
        override suspend fun createPage(subjectId: String, title: String, content: String) = NotePage("p", title)
        override suspend fun listFolders() = folders
    }

    private fun toolsFor(subjects: List<NoteSubject>, folders: List<NoteFolder>): Map<String, Tool> =
        DesktopNoteTools.create(FakeStore(subjects, folders)).associateBy { it.name }

    private val tools = toolsFor(notes, listOf(school, math))

    @Test
    fun listFolders_isRegisteredWithObjectSchema() = runBlocking {
        val tool = tools["list_folders"]
        assertTrue(tool != null, "桌面 agent 工具里必须有 list_folders")
        assertEquals("object", tool!!.parameters.get("type").asString)
    }

    @Test
    fun listFolders_returnsDepthFirstTreeWithCounts() = runBlocking {
        val json = tools.getValue("list_folders").execute(JsonObject())
        println("DESKTOP list_folders => $json")

        assertTrue(json.contains("\"name\":\"学校\""), json)
        assertTrue(json.contains("\"name\":\"数学\""), json)
        assertTrue(json.contains("\"path\":\"学校 / 数学\""), json)
        assertTrue(json.contains("\"parent_id\":\"f-school\""), json)
        assertTrue(json.contains("\"note_count\":1"), json)
        assertTrue(json.contains("\"subfolder_count\":1"), json)
        // 顶层「学校」orderIndex 更大，先输出；子文件夹 depth 为 1
        assertTrue(json.indexOf("\"name\":\"学校\"") < json.indexOf("\"name\":\"数学\""), json)
        assertTrue(json.contains("\"depth\":1"), json)
        // 顶层不带 parent_id：只有「数学」那一项有
        assertEquals(1, Regex("\"parent_id\"").findAll(json).count(), json)
    }

    @Test
    fun listSubjects_exposesFolderIdAndName() = runBlocking {
        val json = tools.getValue("list_subjects").execute(JsonObject())
        println("DESKTOP list_subjects => $json")
        assertTrue(json.contains("\"folder_id\":\"f-math\""), json)
        assertTrue(json.contains("\"folder_name\":\"数学\""), json)
    }

    /** 悬空归属：文件夹已删除时回落到「无归属」，与首页展示一致。 */
    @Test
    fun danglingFolderId_reportsNoFolder() = runBlocking {
        val dangling = toolsFor(listOf(NoteSubject("s9", "孤儿", "NOTEBOOK", folderId = "gone")), listOf(school))

        val subjects = dangling.getValue("list_subjects").execute(JsonObject())
        assertTrue(subjects.contains("\"id\":\"s9\""), subjects)
        assertFalse(subjects.contains("folder_name"), subjects)

        val folders = dangling.getValue("list_folders").execute(JsonObject())
        assertFalse(folders.contains("gone"), "返回体不该引用已删除的文件夹：$folders")
    }

    /** 空库时不能报错，返回空数组。 */
    @Test
    fun emptyLibrary_returnsEmptyArrays() = runBlocking {
        val empty = toolsFor(emptyList(), emptyList())
        assertEquals("[]", empty.getValue("list_folders").execute(JsonObject()))
        assertEquals("[]", empty.getValue("list_subjects").execute(JsonObject()))
    }

    /** parentId 成环（脏数据）时不能无限递归。 */
    @Test
    fun cyclicParentId_doesNotHang() = runBlocking {
        val a = NoteFolder("fa", "A", parentId = "fb", orderIndex = 0)
        val b = NoteFolder("fb", "B", parentId = "fa", orderIndex = 0)
        val json = toolsFor(emptyList(), listOf(a, b)).getValue("list_folders").execute(JsonObject())
        assertEquals("[]", json, "互为父级的两个文件夹没有顶层入口，不应展开成死循环")
    }

    /** 模型得先知道「文件夹」这个概念才会去查层级，全局作用域的提示词必须点到 list_folders。 */
    @Test
    fun globalPrompt_pointsAtFolderTool() {
        val prompt = SystemPromptBuilder.build(
            scope = SystemPromptBuilder.Scope.GLOBAL,
            memories = emptyList(),
            assistantEnabled = false,
            device = WindowsDeviceProfile(),
            now = 0L
        )
        assertTrue(prompt.contains("list_folders"), "全局提示词应引导模型先还原文件夹层级")
    }

    /** 单笔记作用域里 ScopedToolRegistry 不暴露 list_folders，提示词也不能提一个调不到的工具。 */
    @Test
    fun singleNotePrompt_doesNotAdvertiseFolderTool() {
        val prompt = SystemPromptBuilder.build(
            scope = SystemPromptBuilder.Scope.SINGLE_NOTE,
            memories = emptyList(),
            assistantEnabled = false,
            device = WindowsDeviceProfile(),
            now = 0L
        )
        assertFalse(prompt.contains("list_folders"), "单笔记作用域不应提到 list_folders")
    }
}
