package com.lingji.app.domain.tool.folder

import com.google.gson.JsonObject
import com.lingji.agent.prompt.SystemPromptBuilder
import com.lingji.app.data.agent.AndroidPhoneProfile
import com.lingji.app.data.db.dao.SubjectSummaryDao
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.model.Folder
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.tool.ScopedToolRegistry
import com.lingji.app.domain.tool.createTestToolRegistry
import com.lingji.app.domain.tool.subject.SubjectTools
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「agent 看不到文件夹」的最小复现与回归。
 *
 * 复现方式：构造首页 1 个顶层文件夹 + 1 个子文件夹、3 篇笔记（分别在子文件夹 / 顶层文件夹 / 无归属），
 * 然后让 agent 的工具层回答「我的文件夹里都有什么」。
 * 修复前：ToolRegistry 里没有任何文件夹工具，list_subjects 也不返回 folder_id，
 * 模型只能看到一串扁平笔记，用户问「X 文件夹里有什么」必然答不出。
 */
class AgentFolderVisibilityTest {

    private val repo = mockk<SubjectRepository>()
    private val summaryDao = mockk<SubjectSummaryDao>()

    private val school = Folder(id = "f-school", name = "学校", parentId = null, orderIndex = 1)
    private val math = Folder(id = "f-math", name = "数学", parentId = "f-school", orderIndex = 0)
    private val folders = listOf(school, math)

    private val subjects = listOf(
        Subject(id = "s1", title = "几何", type = SubjectType.NOTEBOOK, folderId = "f-math"),
        Subject(id = "s2", title = "语文", type = SubjectType.NOTEBOOK, folderId = "f-school"),
        Subject(id = "s3", title = "随笔", type = SubjectType.FRAGMENT, folderId = null)
    )

    private fun stub() {
        coEvery { repo.getAllSubjects() } returns flowOf(subjects)
        coEvery { repo.getAllFolders() } returns flowOf(folders)
    }

    @Test
    fun folderTools_areRegistered() {
        val names = FolderTools.create(repo).map { it.name }
        assertTrue("agent 工具里必须有文件夹工具，实际：$names", names.contains("list_folders"))
    }

    @Test
    fun list_folders_returnsTreeWithCounts() = runTest {
        stub()
        val tool = FolderTools.create(repo).first { it.name == "list_folders" }
        val json = tool.execute(JsonObject())
        // 取证用：实际返回体收在 test-results 的 XML <system-out>
        println("ANDROID list_folders => $json")

        assertTrue(json, json.contains("\"name\":\"学校\""))
        assertTrue(json, json.contains("\"name\":\"数学\""))
        // 直接子项计数，与首页 FolderItem 的口径一致
        assertTrue(json, json.contains("\"note_count\":1"))
        assertTrue(json, json.contains("\"subfolder_count\":1"))
    }

    @Test
    fun list_folders_marksTopLevelByParentId() = runTest {
        stub()
        val tool = FolderTools.create(repo).first { it.name == "list_folders" }
        val json = tool.execute(JsonObject())
        // 数学是学校的子文件夹，agent 需要据此还原层级
        assertTrue(json, json.contains("\"parent_id\":\"f-school\""))
    }

    @Test
    fun list_subjects_exposesFolderIdAndName() = runTest {
        stub()
        val tool = SubjectTools.create(repo, summaryDao).first { it.name == "list_subjects" }
        val json = tool.execute(JsonObject())
        assertTrue(json, json.contains("\"folder_id\":\"f-math\""))
        assertTrue(json, json.contains("\"folder_name\":\"数学\""))
    }

    /**
     * 脏数据兜底：folderId 指向已不存在的文件夹时，界面上这篇笔记回落到首页，
     * agent 看到的路径也必须回落成「无归属」，否则会报告一个用户点不到的文件夹。
     */
    @Test
    fun list_subjects_danglingFolderId_fallsBackToNoFolder() = runTest {
        coEvery { repo.getAllSubjects() } returns
            flowOf(listOf(Subject(id = "s9", title = "孤儿", type = SubjectType.NOTEBOOK, folderId = "gone")))
        coEvery { repo.getAllFolders() } returns flowOf(folders)

        val tool = SubjectTools.create(repo, summaryDao).first { it.name == "list_subjects" }
        val json = tool.execute(JsonObject())
        assertTrue(json, json.contains("\"id\":\"s9\""))
        assertTrue(json, !json.contains("\"folder_name\""))
    }

    @Test
    fun get_subject_exposesFolderName() = runTest {
        val subject = subjects.first()
        coEvery { repo.getSubjectByIdOnce("s1") } returns subject
        coEvery { repo.getAllFolders() } returns flowOf(folders)

        val tool = SubjectTools.create(repo, summaryDao).first { it.name == "get_subject" }
        val json = tool.execute(JsonObject().apply { addProperty("subject_id", "s1") })
        assertTrue(json, json.contains("\"folder_name\":\"数学\""))
    }

    /** list_folders 无必填参数，保持与 list_subjects 一致的零参数调用。 */
    @Test
    fun list_folders_hasNoRequiredParameters() {
        val tool = FolderTools.create(repo).first { it.name == "list_folders" }
        assertEquals(
            "object",
            tool.parameters.get("type").asString
        )
        assertTrue(
            "list_folders 不应该有必填参数",
            tool.parameters.getAsJsonArray("required") == null ||
                tool.parameters.getAsJsonArray("required").size() == 0
        )
    }

    /**
     * 两端一致性：与桌面 DesktopFolderVisibilityTest 在同一组数据上抓到的返回体逐字节相同。
     * 仓库约定「同名同参同返回」，渲染逻辑已收敛到 shared/agent 的 FolderTreeSupport。
     */
    @Test
    fun list_folders_output_matchesDesktopByteForByte() = runTest {
        stub()
        val tool = FolderTools.create(repo).first { it.name == "list_folders" }
        assertEquals(
            "[{\"id\":\"f-school\",\"name\":\"学校\",\"path\":\"学校\",\"note_count\":1,\"subfolder_count\":1,\"depth\":0}," +
                "{\"id\":\"f-math\",\"name\":\"数学\",\"path\":\"学校 / 数学\",\"parent_id\":\"f-school\"," +
                "\"note_count\":1,\"subfolder_count\":0,\"depth\":1}]",
            tool.execute(JsonObject())
        )
    }

    /** 有工具类不等于修好：必须真的进 toOpenAITools()（模型可见）并能被 executeTool 路由到。 */
    @Test
    fun list_folders_isExposedThroughToolRegistry() = runTest {
        stub()
        val registry = createTestToolRegistry(repo)

        val names = registry.getAllTools().map { it.name }
        assertTrue("ToolRegistry 未注册 list_folders：$names", names.contains("list_folders"))

        val schemaNames = registry.toOpenAITools().map {
            it.asJsonObject.getAsJsonObject("function").get("name").asString
        }
        assertTrue("发给模型的 schema 里缺 list_folders：$schemaNames", schemaNames.contains("list_folders"))

        val out = registry.executeTool("list_folders", JsonObject())
        assertTrue(out, out.contains("\"name\":\"学校\""))
    }

    /** 单笔记作用域仍按白名单收敛，不应把文件夹工具塞进去。 */
    @Test
    fun singleNoteScope_doesNotLeakFolderTool() {
        val registry = createTestToolRegistry(repo)
        val scoped = ScopedToolRegistry(registry, "s1", setOf("get_subject"))
        val schemaNames = scoped.toOpenAITools().map {
            it.asJsonObject.getAsJsonObject("function").get("name").asString
        }
        assertTrue(schemaNames.toString(), !schemaNames.contains("list_folders"))
    }

    /** 提示词里也得有「文件夹」这层概念，否则模型不知道用户说的分组要去 list_folders 查。 */
    @Test
    fun globalPrompt_pointsAtFolderTool() {
        val prompt = SystemPromptBuilder.build(
            scope = SystemPromptBuilder.Scope.GLOBAL,
            memories = emptyList(),
            assistantEnabled = false,
            device = AndroidPhoneProfile(),
            now = 0L
        )
        assertTrue(prompt, prompt.contains("list_folders"))
    }

    /** 单笔记作用域没有 list_folders，提示词不能引导模型调用一个调不到的工具。 */
    @Test
    fun singleNotePrompt_doesNotAdvertiseFolderTool() {
        val prompt = SystemPromptBuilder.build(
            scope = SystemPromptBuilder.Scope.SINGLE_NOTE,
            memories = emptyList(),
            assistantEnabled = false,
            device = AndroidPhoneProfile(),
            now = 0L
        )
        assertTrue(prompt, !prompt.contains("list_folders"))
    }
}
