package com.lingji.core.agent.windows

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.tool.Tool
import com.lingji.core.agent.desktop.DesktopNoteStore
import com.lingji.core.agent.desktop.NoteFolder
import com.lingji.core.agent.desktop.DesktopNoteTools
import com.lingji.core.agent.desktop.NotePage
import com.lingji.core.agent.desktop.NoteSubject
import com.lingji.core.model.AISettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 桌面工具与手机端「同名同参」的回归测试：名称、properties 键、required 必须逐一相等。
 * 差异只允许出现在 description 与 execute 实现。
 */
class WindowsToolSchemaTest {

    private val tools: Map<String, Tool> by lazy {
        WindowsTools.create(WindowsExecutor(), InMemoryImageStore(), AISettings()).associateBy { it.name } +
            DesktopNoteTools.create(object : DesktopNoteStore {
                override suspend fun listSubjects(): List<NoteSubject> = emptyList()
                override suspend fun createSubject(title: String, type: String) = NoteSubject("id", title, type)
                override suspend fun createPage(subjectId: String, title: String, content: String): NotePage? = null
                override suspend fun listFolders(): List<NoteFolder> = emptyList()
            }).associateBy { it.name }
    }

    private fun params(tool: String): JsonObject = tools.getValue(tool).parameters

    private fun props(tool: String): List<String> =
        params(tool).getAsJsonObject("properties")?.keySet()?.sorted() ?: emptyList()

    private fun required(tool: String): List<String> =
        params(tool).getAsJsonArray("required")?.map { it.asString }?.sorted() ?: emptyList()

    private fun enumOf(tool: String, param: String): List<String> =
        params(tool).getAsJsonObject("properties").getAsJsonObject(param)
            .getAsJsonArray("enum").map { it.asString }

    @Test
    fun phoneTools_keepSameNamesAndParameters() {
        assertEquals(listOf("app"), props("open_app"))
        assertEquals(listOf("app"), required("open_app"))

        // dial 仅在系统存在 tel: 处理器时注册；参数仍是手机端的 {number}
        if (tools.containsKey("dial")) {
            assertEquals(listOf("number"), props("dial"))
            assertEquals(listOf("number"), required("dial"))
        }

        assertEquals(listOf("page"), props("open_settings"))
        assertEquals(listOf("page"), required("open_settings"))
        assertEquals(
            listOf("accessibility", "app_details", "battery", "bluetooth", "date", "developer", "display", "location", "notification", "sound", "storage", "wifi"),
            enumOf("open_settings", "page").sorted()
        )

        assertEquals(emptyList(), props("get_screen"))

        assertEquals(listOf("index", "x", "y"), props("click"))
        assertEquals(emptyList(), required("click"))

        assertEquals(listOf("x", "y"), props("pre_click"))
        assertEquals(emptyList(), required("pre_click"))

        assertEquals(listOf("text"), props("type_text"))
        assertEquals(listOf("text"), required("type_text"))

        assertEquals(listOf("direction", "duration_ms", "x1", "x2", "y1", "y2"), props("swipe"))
        assertEquals(emptyList(), required("swipe"))
        assertEquals(listOf("down", "left", "right", "up"), enumOf("swipe", "direction").sorted())

        assertEquals(listOf("action"), props("global_action"))
        assertEquals(listOf("action"), required("global_action"))
        assertEquals(listOf("back", "home", "notifications", "recents"), enumOf("global_action", "action").sorted())

        assertEquals(listOf("wait_ms"), props("screenshot"))
        assertEquals(emptyList(), required("screenshot"))
    }

    @Test
    fun noteTools_keepSameNamesAndParameters() {
        assertEquals(emptyList(), props("list_subjects"))
        // list_folders 与手机端同为零参数；返回体由共享层 FolderTreeSupport 渲染，两端逐字段一致
        assertEquals(emptyList(), props("list_folders"))
        assertEquals(emptyList(), required("list_folders"))

        assertEquals(
            listOf("repeat_days", "repeat_interval_days", "repeat_type", "title", "type"),
            props("create_subject")
        )
        assertEquals(listOf("title"), required("create_subject"))
        assertEquals(listOf("FRAGMENT", "NOTEBOOK", "TODO"), enumOf("create_subject", "type").sorted())

        assertEquals(listOf("content", "subject_id", "title"), props("create_page"))
        assertEquals(listOf("subject_id"), required("create_page"))

        // 移动类工具：与手机端 FolderTools 同名同参（返回体在 DesktopMoveAndImageTest 里逐字节比对）
        assertEquals(listOf("subject_id", "target_folder_id"), props("move_subject_to_folder"))
        assertEquals(listOf("subject_id"), required("move_subject_to_folder"))
        assertEquals(listOf("folder_id", "target_folder_id"), props("move_folder_to_folder"))
        assertEquals(listOf("folder_id"), required("move_folder_to_folder"))

        // 页面读取类工具：手机端早已注册，桌面补齐后参数必须一致
        assertEquals(listOf("subject_id"), props("list_pages"))
        assertEquals(listOf("subject_id"), required("list_pages"))
        assertEquals(listOf("page_id", "page_index", "page_title", "subject_id"), props("get_page"))
        assertEquals(listOf("subject_id"), required("get_page"))
        assertEquals(listOf("subject_id"), props("get_aggregated_note"))
        assertEquals(listOf("subject_id"), required("get_aggregated_note"))
    }

    @Test
    fun everyToolIsObjectSchemaWithName() {
        tools.values.forEach { tool ->
            assertTrue(tool.name.isNotBlank(), "tool name blank")
            assertEquals("object", tool.parameters.get("type").asString, "${tool.name} parameters type")
            assertTrue(tool.parameters.has("properties"), "${tool.name} missing properties")
            val required = tool.parameters.getAsJsonArray("required") ?: JsonArray()
            required.forEach { assertTrue(tool.parameters.getAsJsonObject("properties").has(it.asString), "${tool.name} required ${it.asString} missing") }
        }
    }

    @Test
    fun shareText_isNotRegisteredOnDesktop() {
        assertTrue(!tools.containsKey("share_text"), "Windows 无系统分享面板，share_text 不应注册")
    }
}
