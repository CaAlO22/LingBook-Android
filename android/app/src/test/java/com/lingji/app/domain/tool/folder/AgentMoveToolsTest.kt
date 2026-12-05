package com.lingji.app.domain.tool.folder

import com.google.gson.JsonObject
import com.lingji.agent.tool.MoveSupport
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.model.Folder
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.tool.ScopedToolRegistry
import com.lingji.app.domain.tool.createTestToolRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「agent 挪不动笔记和文件夹」的复现与回归。
 *
 * 复现方式（修复前）：让 agent 执行「把《几何》放进数学文件夹」——
 * ToolRegistry 里根本没有移动类工具，模型只能回「我做不了这个」，
 * 而仓储层 SubjectRepository.moveSubjectToFolder 其实早就给界面用得好好的。
 *
 * 覆盖点：注册与参数（两端同名同参）、成功返回体（与桌面逐字节一致）、
 * 目标不存在 / 自环 / 成环三类非法移动必须在写库之前被拦下。
 */
class AgentMoveToolsTest {

    private val repo = mockk<SubjectRepository>()

    private val school = Folder(id = "f-school", name = "学校", parentId = null, orderIndex = 1)
    private val math = Folder(id = "f-math", name = "数学", parentId = "f-school", orderIndex = 0)
    private val desk = Folder(id = "f-desk", name = "书桌", parentId = null, orderIndex = 2)

    private val geometry = Subject(id = "s1", title = "几何", type = SubjectType.NOTEBOOK, folderId = null)

    private fun stubFolders(vararg folders: Folder) {
        coEvery { repo.getAllFolders() } returns flowOf(folders.toList())
    }

    private fun params(vararg pairs: Pair<String, String>): JsonObject =
        JsonObject().apply { pairs.forEach { (k, v) -> addProperty(k, v) } }

    private fun tool(name: String) = FolderTools.create(repo).first { it.name == name }

    @Test
    fun moveTools_areRegisteredWithSameParametersAsDesktop() {
        val names = FolderTools.create(repo).map { it.name }
        assertTrue("缺少移动工具：$names", names.containsAll(listOf("move_subject_to_folder", "move_folder_to_folder")))

        // 与 WindowsToolSchemaTest 同一份期望：参数名、required 两端一致
        assertEquals(listOf("subject_id", "target_folder_id"), props("move_subject_to_folder"))
        assertEquals(listOf("subject_id"), required("move_subject_to_folder"))
        assertEquals(listOf("folder_id", "target_folder_id"), props("move_folder_to_folder"))
        assertEquals(listOf("folder_id"), required("move_folder_to_folder"))

        // 参数表就是共享层那一份，两端不可能写歪
        assertEquals(MoveSupport.subjectParameters().toString(), tool("move_subject_to_folder").parameters.toString())
        assertEquals(MoveSupport.folderParameters().toString(), tool("move_folder_to_folder").parameters.toString())
    }

    private fun props(name: String): List<String> =
        tool(name).parameters.getAsJsonObject("properties").keySet().sorted()

    private fun required(name: String): List<String> =
        tool(name).parameters.getAsJsonArray("required")?.map { it.asString } ?: emptyList()

    @Test
    fun moveSubjectToFolder_returnsSameBodyAsDesktop() = runTest {
        stubFolders(school, math, desk)
        coEvery { repo.getSubjectByIdOnce("s1") } returns geometry andThen geometry.copy(folderId = "f-math")
        val captured = slot<String>()
        coEvery { repo.moveSubjectToFolder(any(), capture(captured)) } returns Unit

        val out = tool("move_subject_to_folder")
            .execute(params("subject_id" to "s1", "target_folder_id" to "f-math"))

        assertEquals("f-math", captured.captured)
        // 金标准串同时写进桌面端 DesktopMoveAndImageTest，两端必须逐字节相等
        assertEquals(
            """{"success":true,"subject_id":"s1","location":"学校 / 数学","folder_id":"f-math"}""",
            out
        )
    }

    @Test
    fun moveSubjectToRoot_hasNoFolderIdField() = runTest {
        stubFolders(school, math, desk)
        coEvery { repo.getSubjectByIdOnce("s1") } returns geometry.copy(folderId = "f-math") andThen geometry
        coEvery { repo.removeSubjectFromFolder("s1") } returns Unit

        // 空串等价于不传：模型经常这么写，不能因此报错或移进某个文件夹
        val out = tool("move_subject_to_folder").execute(
            params("subject_id" to "s1", "target_folder_id" to "")
        )

        coVerify { repo.removeSubjectFromFolder("s1") }
        assertEquals("""{"success":true,"subject_id":"s1","location":"根目录"}""", out)
    }

    @Test
    fun moveSubject_missingTarget_errorsBeforeWriting() = runTest {
        stubFolders(school, math)
        coEvery { repo.getSubjectByIdOnce("s1") } returns geometry

        val out = tool("move_subject_to_folder")
            .execute(params("subject_id" to "s1", "target_folder_id" to "f-ghost"))

        assertTrue(out, out.contains("\"code\":\"OBJECT_NOT_FOUND\""))
        assertTrue(out, out.contains("f-ghost"))
        coVerify(exactly = 0) { repo.moveSubjectToFolder(any(), any()) }
        coVerify(exactly = 0) { repo.removeSubjectFromFolder(any()) }
    }

    @Test
    fun moveSubject_unknownSubject_errors() = runTest {
        stubFolders(school)
        coEvery { repo.getSubjectByIdOnce("nope") } returns null

        val out = tool("move_subject_to_folder").execute(params("subject_id" to "nope"))

        assertTrue(out, out.contains("\"code\":\"SUBJECT_NOT_FOUND\""))
        coVerify(exactly = 0) { repo.moveSubjectToFolder(any(), any()) }
    }

    @Test
    fun moveSubject_missingParameter_errors() = runTest {
        val out = tool("move_subject_to_folder").execute(JsonObject())
        assertTrue(out, out.contains("\"code\":\"MISSING_PARAMETER\""))
    }

    /** 聚合页临时代办的载体笔记用固定 id，一旦归到文件夹，聚合页就再也找不到它。 */
    @Test
    fun moveSubject_rejectsTempTodoCarrier() = runTest {
        stubFolders(school)
        val out = tool("move_subject_to_folder")
            .execute(params("subject_id" to "temp-todos", "target_folder_id" to "f-school"))
        assertTrue(out, out.contains("\"code\":\"INVALID_PARAMETER\""))
        coVerify(exactly = 0) { repo.moveSubjectToFolder(any(), any()) }
    }

    @Test
    fun moveFolderToFolder_returnsNewPath() = runTest {
        // 移动前数学在「学校」下，移动后落到「书桌」里
        stubFolders(school, math, desk)
        stubFolders(school, math.copy(parentId = "f-desk"), desk)
        coEvery { repo.moveFolderToFolder("f-math", "f-desk") } returns Unit

        val out = tool("move_folder_to_folder")
            .execute(params("folder_id" to "f-math", "target_folder_id" to "f-desk"))

        assertEquals(
            """{"success":true,"folder_id":"f-math","path":"书桌 / 数学","location":"书桌","parent_id":"f-desk"}""",
            out
        )
    }

    @Test
    fun moveFolderToTopLevel_returnsOwnNameAsPath() = runTest {
        stubFolders(school, math)
        coEvery { repo.getAllFolders() } returnsMany listOf(flowOf(listOf(school, math)), flowOf(listOf(school, math.copy(parentId = null))))
        coEvery { repo.moveFolderToFolder("f-math", null) } returns Unit

        val out = tool("move_folder_to_folder").execute(params("folder_id" to "f-math"))

        assertEquals("""{"success":true,"folder_id":"f-math","path":"数学","location":"顶层"}""", out)
    }

    @Test
    fun moveFolder_intoSelfOrDescendant_isRejectedWithoutWriting() = runTest {
        stubFolders(school, math)

        val self = tool("move_folder_to_folder").execute(params("folder_id" to "f-school", "target_folder_id" to "f-school"))
        val loop = tool("move_folder_to_folder").execute(params("folder_id" to "f-school", "target_folder_id" to "f-math"))
        val missing = tool("move_folder_to_folder").execute(params("folder_id" to "f-school", "target_folder_id" to "f-ghost"))
        val absent = tool("move_folder_to_folder").execute(params("folder_id" to "f-ghost"))

        assertTrue(self, self.contains("它自己里面"))
        assertTrue(loop, loop.contains("成环"))
        assertTrue(missing, missing.contains("\"code\":\"OBJECT_NOT_FOUND\""))
        assertTrue(absent, absent.contains("f-ghost"))
        coVerify(exactly = 0) { repo.moveFolderToFolder(any(), any()) }
    }

    /** 仓储层的静默 return 不能变成「工具回报成功」：MoveSupport 先拦，界面行为不受影响。 */
    @Test
    fun moveFolder_repoStillGuardsIndependently() {
        val views = listOf(
            com.lingji.agent.tool.FolderView("a", "A", null),
            com.lingji.agent.tool.FolderView("b", "B", "a"),
            com.lingji.agent.tool.FolderView("c", "C", "b")
        )
        assertEquals(com.lingji.agent.tool.MoveTargetIssue.None, MoveSupport.checkFolderMove("a", null, views))
        assertEquals(com.lingji.agent.tool.MoveTargetIssue.Self, MoveSupport.checkFolderMove("a", "a", views))
        assertEquals(com.lingji.agent.tool.MoveTargetIssue.Descendant, MoveSupport.checkFolderMove("a", "c", views))
        assertEquals(com.lingji.agent.tool.MoveTargetIssue.Missing, MoveSupport.checkFolderMove("a", "zz", views))
        // 合法：把子节点挂到别的根下
        assertEquals(com.lingji.agent.tool.MoveTargetIssue.None, MoveSupport.checkFolderMove("c", null, views))
    }

    /** 库里已有的脏环（parentId 互相指）不能把工具挂死。 */
    @Test
    fun checkFolderMove_survivesCorruptedCycle() {
        val views = listOf(
            com.lingji.agent.tool.FolderView("x", "X", "y"),
            com.lingji.agent.tool.FolderView("y", "Y", "x")
        )
        assertEquals(com.lingji.agent.tool.MoveTargetIssue.None, MoveSupport.checkFolderMove("z", "x", views))
    }

    @Test
    fun moveTools_areExposedThroughToolRegistry() = runTest {
        stubFolders(school, math)
        coEvery { repo.getAllSubjects() } returns flowOf(listOf(geometry))
        val registry = createTestToolRegistry(repo)
        val names = registry.getAllTools().map { it.name }
        assertTrue("ToolRegistry 未注册移动工具：$names", names.contains("move_subject_to_folder"))
        assertTrue("ToolRegistry 未注册移动工具：$names", names.contains("move_folder_to_folder"))

        val schemaNames = registry.toOpenAITools().map {
            it.asJsonObject.getAsJsonObject("function").get("name").asString
        }
        assertTrue(schemaNames.toString(), schemaNames.containsAll(listOf("move_subject_to_folder", "move_folder_to_folder")))

        // subject_id 类工具自动获得 subject_title 别名，模型不必抄 36 位 uuid
        val moveSchema = registry.toOpenAITools().first {
            it.asJsonObject.getAsJsonObject("function").get("name").asString == "move_subject_to_folder"
        }.asJsonObject.getAsJsonObject("function").getAsJsonObject("parameters").getAsJsonObject("properties")
        assertTrue(moveSchema.keySet().toString(), moveSchema.has("subject_title"))
    }

    /** 单笔记作用域不该出现移动类工具：那属于全局整理，且作用域外没有 folder 上下文。 */
    @Test
    fun moveTools_areNotInSingleNoteScope() {
        assertTrue(!ScopedToolRegistry.SINGLE_NOTE_TOOLS.contains("move_subject_to_folder"))
        assertTrue(!ScopedToolRegistry.SINGLE_NOTE_TOOLS.contains("move_folder_to_folder"))
        assertTrue(!ScopedToolRegistry.SINGLE_NOTE_TOOLS.contains("move_page"))
    }
}
