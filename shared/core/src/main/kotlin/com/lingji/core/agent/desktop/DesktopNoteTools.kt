package com.lingji.core.agent.desktop

import com.google.gson.JsonObject
import com.lingji.agent.tool.Tool
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.buildJsonArray
import com.lingji.agent.tool.buildJsonObject
import com.lingji.agent.tool.missingParameter
import com.lingji.agent.tool.paramString
import com.lingji.agent.tool.toolError

/** 桌面本地库适配：给 agent 的笔记读写能力，由 desktopApp 用 LibraryRepository 实现。 */
data class NoteSubject(val id: String, val title: String, val type: String)
data class NotePage(val id: String, val title: String)

interface DesktopNoteStore {
    suspend fun listSubjects(): List<NoteSubject>
    suspend fun createSubject(title: String, type: String): NoteSubject
    suspend fun createPage(subjectId: String, title: String, content: String): NotePage?
}

/**
 * 笔记工具：与手机端同名同参同返回，实现换成桌面 SQLite。
 * M-C 先提供闭环所需的三个（list_subjects / create_subject / create_page），其余后续补齐。
 */
object DesktopNoteTools {

    fun create(store: DesktopNoteStore): List<Tool> = listOf(
        ListSubjects(store),
        CreateSubject(store),
        CreatePage(store)
    )

    private class ListSubjects(private val store: DesktopNoteStore) : Tool {
        override val name = "list_subjects"
        override val description = "列出所有笔记的 id、标题和类型（NOTEBOOK / FRAGMENT / TODO）。" +
            "拿到标题后，其它工具可直接用 subject_title 按标题定位；桌面端 M-C 先支持 NOTEBOOK 的页面管理。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {}
        }

        override suspend fun execute(params: JsonObject): String {
            val subjects = store.listSubjects()
            return buildJsonArray {
                for (s in subjects) {
                    +buildJsonObject {
                        "id" to s.id
                        "title" to s.title
                        "type" to s.type
                    }
                }
            }.toString()
        }
    }

    private class CreateSubject(private val store: DesktopNoteStore) : Tool {
        override val name = "create_subject"
        override val description = "创建一个新笔记。type 可选 NOTEBOOK（笔记本）、FRAGMENT（碎片）、TODO（待办列表），默认 NOTEBOOK。" +
            "桌面端 M-C 支持 NOTEBOOK / FRAGMENT。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "title" to buildJsonObject { "type" to "string"; "description" to "笔记标题" }
                "type" to buildJsonObject {
                    "type" to "string"
                    "description" to "笔记类型：NOTEBOOK / FRAGMENT / TODO"
                    "enum" to buildJsonArray { +"NOTEBOOK"; +"FRAGMENT"; +"TODO" }
                }
                "repeat_type" to buildJsonObject {
                    "type" to "string"
                    "description" to "TODO 的重复规则：ONCE / DAILY / WEEKDAYS / WEEKENDS / INTERVAL / CUSTOM，默认 ONCE"
                    "enum" to buildJsonArray { +"ONCE"; +"DAILY"; +"WEEKDAYS"; +"WEEKENDS"; +"INTERVAL"; +"CUSTOM" }
                }
                "repeat_days" to buildJsonObject { "type" to "string"; "description" to "CUSTOM 时生效：周几，1=周一…7=周日，逗号分隔" }
                "repeat_interval_days" to buildJsonObject { "type" to "integer"; "description" to "INTERVAL 时生效：每隔多少天刷新一次" }
            }
            "required" to buildJsonArray { +"title" }
        }

        override suspend fun execute(params: JsonObject): String {
            val title = params.paramString("title") ?: return missingParameter("title")
            val typeStr = (params.paramString("type") ?: "NOTEBOOK").uppercase()
            if (typeStr == "TODO") {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "桌面端 M-C 暂不支持创建 TODO 笔记",
                    "parameter" to "type",
                    "suggestion" to "改用 NOTEBOOK 或 FRAGMENT"
                )
            }
            if (typeStr != "NOTEBOOK" && typeStr != "FRAGMENT") {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "未知的笔记类型：$typeStr",
                    "parameter" to "type",
                    "suggestion" to "type 只能是 NOTEBOOK / FRAGMENT"
                )
            }
            val subject = store.createSubject(title, typeStr)
            return buildJsonObject {
                "id" to subject.id
                "title" to subject.title
                "type" to subject.type
            }.toString()
        }
    }

    private class CreatePage(private val store: DesktopNoteStore) : Tool {
        override val name = "create_page"
        override val description = "在指定笔记本笔记末尾新增一个页面。仅 NOTEBOOK 类型笔记可用。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "subject_id" to buildJsonObject { "type" to "string"; "description" to "笔记 ID（必须为 NOTEBOOK 类型）" }
                "title" to buildJsonObject { "type" to "string"; "description" to "页面标题" }
                "content" to buildJsonObject { "type" to "string"; "description" to "页面内容（Markdown）" }
            }
            "required" to buildJsonArray { +"subject_id" }
        }

        override suspend fun execute(params: JsonObject): String {
            val subjectId = params.paramString("subject_id") ?: return missingParameter("subject_id")
            val title = params.paramString("title") ?: ""
            val content = params.get("content")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val page = store.createPage(subjectId, title, content)
                ?: return toolError(
                    ToolErrorCode.SUBJECT_NOT_FOUND,
                    "笔记不存在或不是笔记本类型：$subjectId",
                    "subject_id" to subjectId,
                    "suggestion" to "先调用 list_subjects 确认 id 与类型"
                )
            return buildJsonObject {
                "id" to page.id
                "title" to page.title
            }.toString()
        }
    }
}
