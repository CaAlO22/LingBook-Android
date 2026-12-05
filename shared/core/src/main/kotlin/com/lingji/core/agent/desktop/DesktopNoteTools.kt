package com.lingji.core.agent.desktop

import com.google.gson.JsonObject
import com.lingji.agent.image.ImageStore
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.tool.FolderTreeSupport
import com.lingji.agent.tool.FolderView
import com.lingji.agent.tool.MoveSupport
import com.lingji.agent.tool.MoveTargetIssue
import com.lingji.agent.tool.NoteImageSupport
import com.lingji.agent.tool.NoteView
import com.lingji.agent.tool.PageLocatorSupport
import com.lingji.agent.tool.PageLookupResult
import com.lingji.agent.tool.PageRef
import com.lingji.agent.tool.Tool
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.buildJsonArray
import com.lingji.agent.tool.buildJsonObject
import com.lingji.agent.tool.missingParameter
import com.lingji.agent.tool.paramString
import com.lingji.agent.tool.toolError

/** 桌面本地库适配：给 agent 的笔记读写能力，由 desktopApp 用 LibraryRepository 实现。 */
data class NoteSubject(val id: String, val title: String, val type: String, val folderId: String? = null)
data class NotePage(val id: String, val title: String)

/** 页面正文（读取类工具用）。content 保留原始 data URI，图片注入在工具层完成，仓储不参与。 */
data class NotePageContent(val id: String, val title: String, val content: String, val updatedAt: Long = 0L)

/**
 * 单篇笔记的读取视图：`get_page` / `get_aggregated_note` 需要的最小字段集。
 * [body] 是「整本」可读正文（与手机端 `Subject.fullNoteContent()` 同一口径），
 * [pages] 保留页面顺序，供 page_index 定位。
 */
data class NoteDetail(
    val id: String,
    val title: String,
    val type: String,
    val folderId: String? = null,
    val pages: List<NotePageContent> = emptyList(),
    val body: String = ""
)

/**
 * 文件夹（笔记分组）：桌面库里是独立一张表，支持 parentId 嵌套。
 * 计数与路径由工具层从「文件夹 + 笔记」两份原始列表算出来，和手机端 FolderTools 同一口径。
 */
data class NoteFolder(
    val id: String,
    val name: String,
    val parentId: String? = null,
    val orderIndex: Int = 0
)

interface DesktopNoteStore {
    suspend fun listSubjects(): List<NoteSubject>
    suspend fun createSubject(title: String, type: String): NoteSubject
    suspend fun createPage(subjectId: String, title: String, content: String): NotePage?
    /** 全部文件夹（含嵌套）；库里没有文件夹时返回空列表。 */
    suspend fun listFolders(): List<NoteFolder>
    /** 读取正文所需的笔记详情；笔记不存在返回 null。默认未实现，接入方按需覆盖。 */
    suspend fun getSubject(subjectId: String): NoteDetail? = null
    /**
     * 改笔记归属：[folderId] 为 null 表示移回根目录（首页）。
     * 返回 false 表示笔记或目标文件夹已不可用（并发删除），工具层会明确报错而不是回报成功。
     */
    suspend fun moveSubject(subjectId: String, folderId: String?): Boolean = false
    /** 改文件夹层级：[parentId] 为 null 表示移到顶层；成环或不存在时返回 false。 */
    suspend fun moveFolder(folderId: String, parentId: String?): Boolean = false
}

/** 把桌面库的文件夹转成共享层视图，层级与计数由 FolderTreeSupport 统一计算。 */
private fun List<NoteFolder>.toView(): List<FolderView> = map { FolderView(it.id, it.name, it.parentId, it.orderIndex) }

/**
 * 笔记工具：与手机端同名同参同返回，实现换成桌面 SQLite。
 * 读取类工具（list_pages / get_page / get_aggregated_note）会把正文里的图片交给 [ImageStore]，
 * 由 AgentLoop 作为多模态附图注入，两端共用 NoteImageSupport 的编号与限量口径。
 */
object DesktopNoteTools {

    fun create(store: DesktopNoteStore, images: ImageStore = InMemoryImageStore()): List<Tool> = listOf(
        ListSubjects(store),
        ListFolders(store),
        CreateSubject(store),
        CreatePage(store),
        MoveSubjectToFolder(store),
        MoveFolderToFolder(store),
        ListPages(store),
        GetPage(store, images),
        GetAggregatedNote(store, images)
    )

    private class ListSubjects(private val store: DesktopNoteStore) : Tool {
        override val name = "list_subjects"
        override val description = "列出所有笔记的 id、标题和类型（NOTEBOOK / FRAGMENT / TODO），" +
            "笔记被放进文件夹时额外返回 folder_id / folder_name（悬空归属不带这两个字段，与界面回落一致），" +
            "要还原完整层级再用 list_folders。" +
            "拿到标题后，其它工具可直接用 subject_title 按标题定位；桌面端 M-C 先支持 NOTEBOOK 的页面管理。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {}
        }

        override suspend fun execute(params: JsonObject): String {
            val subjects = store.listSubjects()
            val byId = FolderTreeSupport.index(store.listFolders().toView())
            return buildJsonArray {
                for (s in subjects) {
                    +buildJsonObject {
                        "id" to s.id
                        "title" to s.title
                        "type" to s.type
                        val folder = FolderTreeSupport.attachTo(s.folderId, byId)
                        if (folder != null) {
                            "folder_id" to folder.id
                            "folder_name" to folder.name
                        }
                    }
                }
            }.toString()
        }
    }

    /** 与手机端 FolderTools.ListFolders 同名同参，返回体由共享层统一渲染。 */
    private class ListFolders(private val store: DesktopNoteStore) : Tool {
        override val name = "list_folders"
        override val description = "列出用户的所有文件夹（笔记分组），按层级深度优先顺序返回：" +
            "id、name、path（如「学校 / 数学」）、parent_id（顶层文件夹不带该字段）、" +
            "note_count（直接放在里面的笔记数）、subfolder_count（直接子文件夹数）、depth（0 起算的层级）。" +
            "配合 list_subjects 返回的 folder_id / folder_name 即可回答「某个文件夹里有哪些笔记」。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {}
        }

        override suspend fun execute(params: JsonObject): String =
            FolderTreeSupport.render(
                store.listFolders().toView(),
                store.listSubjects().map { NoteView(it.id, it.folderId) }
            ).toString()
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

    // ───────────────────────── 移动（与手机端 FolderTools 同名同参同返回） ─────────────────────────

    private class MoveSubjectToFolder(private val store: DesktopNoteStore) : Tool {
        override val name = "move_subject_to_folder"
        override val description = MoveSupport.MOVE_SUBJECT_DESCRIPTION
        override val parameters: JsonObject = MoveSupport.subjectParameters()

        override suspend fun execute(params: JsonObject): String {
            val subjectId = params.paramString("subject_id") ?: return missingParameter("subject_id")
            val targetId = params.paramString("target_folder_id")
            val subject = store.listSubjects().firstOrNull { it.id == subjectId }
                ?: return toolError(
                    ToolErrorCode.SUBJECT_NOT_FOUND,
                    "笔记不存在：$subjectId",
                    "subject_id" to subjectId,
                    "suggestion" to "调用 list_subjects 重新获取 id"
                )
            val folders = store.listFolders().toView()
            if (targetId != null && folders.none { it.id == targetId }) {
                return MoveSupport.folderMissingError(targetId)
            }
            if (!store.moveSubject(subjectId, targetId)) return MoveSupport.rejected("subject", subjectId)
            return MoveSupport.subjectMoved(subjectId, attachTo(targetId, folders), folders).toString()
        }
    }

    private class MoveFolderToFolder(private val store: DesktopNoteStore) : Tool {
        override val name = "move_folder_to_folder"
        override val description = MoveSupport.MOVE_FOLDER_DESCRIPTION
        override val parameters: JsonObject = MoveSupport.folderParameters()

        override suspend fun execute(params: JsonObject): String {
            val folderId = params.paramString("folder_id") ?: return missingParameter("folder_id")
            val targetId = params.paramString("target_folder_id")
            val folders = store.listFolders().toView()
            val moving = folders.firstOrNull { it.id == folderId }
                ?: return MoveSupport.notFound("folder", folderId)
            when (MoveSupport.checkFolderMove(folderId, targetId, folders)) {
                MoveTargetIssue.Missing -> return MoveSupport.folderMissingError(targetId!!)
                MoveTargetIssue.Self -> return MoveSupport.selfMoveError()
                MoveTargetIssue.Descendant -> return MoveSupport.descendantError()
                MoveTargetIssue.None -> Unit
            }
            if (!store.moveFolder(folderId, targetId)) return MoveSupport.rejected("folder", folderId)
            // 移动后重读一次，返回体里的 path 才是新层级（父级可能已被并发改动）
            val updated = store.listFolders().toView()
            val moved = updated.firstOrNull { it.id == folderId } ?: moving
            return MoveSupport.folderMoved(moved, attachTo(moved.parentId, updated), updated).toString()
        }
    }

    // ───────────────────────── 页面与正文读取（含图片注入） ─────────────────────────

    private class ListPages(private val store: DesktopNoteStore) : Tool {
        override val name = "list_pages"
        override val description = "列出指定笔记本笔记下的所有页面：id、标题、顺序。仅 NOTEBOOK 类型笔记可用；" +
            "返回的 order 可作为 page_index 直接用于其它页面工具。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "subject_id" to buildJsonObject { "type" to "string"; "description" to "笔记 ID" }
            }
            "required" to buildJsonArray { +"subject_id" }
        }

        override suspend fun execute(params: JsonObject): String {
            val detail = when (val located = lookupNotebook(store, params, "list_pages")) {
                is NotebookLookup.Fail -> return located.error
                is NotebookLookup.Ok -> located.detail
            }
            return PageLocatorSupport.renderPages(detail.toRefs())
        }
    }

    private class GetPage(private val store: DesktopNoteStore, private val images: ImageStore) : Tool {
        override val name = "get_page"
        override val description = "读取指定笔记本笔记中某页面的完整内容。仅 NOTEBOOK 类型笔记可用。" +
            "可用 page_id / page_index / page_title 三选一定位页面。" +
            "页面里的图片会作为真实图片一并发给你（正文以「[图片#编号]」占位，编号见 image_numbers）；" +
            "单次最多 ${NoteImageSupport.MAX_IMAGES_PER_RESULT} 张，超出的计入 image_omitted，图片数据不会被截断。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "subject_id" to buildJsonObject { "type" to "string"; "description" to "笔记 ID" }
                "page_id" to buildJsonObject { "type" to "string"; "description" to "页面 ID（三选一）" }
                "page_index" to buildJsonObject { "type" to "integer"; "description" to "页面序号，从 0 开始，取自 list_pages 的 order（三选一）" }
                "page_title" to buildJsonObject { "type" to "string"; "description" to "按页面标题定位（三选一），精确匹配优先" }
            }
            "required" to buildJsonArray { +"subject_id" }
        }

        override suspend fun execute(params: JsonObject): String {
            val detail = when (val located = lookupNotebook(store, params, "get_page")) {
                is NotebookLookup.Fail -> return located.error
                is NotebookLookup.Ok -> located.detail
            }
            val refs = detail.toRefs()
            val located = PageLocatorSupport.locate(refs, params, detail.id)
            if (located is PageLookupResult.Fail) return located.error
            val page = (located as PageLookupResult.Ok).page
            val payload = NoteImageSupport.extract(page.content, images)
            val result = buildJsonObject {
                "id" to page.id
                "title" to page.title
                "content" to payload.text
                "updated_at" to page.updatedAt
            }
            NoteImageSupport.renderInto(result, payload)
            return result.toString()
        }
    }

    private class GetAggregatedNote(
        private val store: DesktopNoteStore,
        private val images: ImageStore
    ) : Tool {
        override val name = "get_aggregated_note"
        override val description = "读取指定笔记的完整内容：NOTEBOOK 为各页拼接，FRAGMENT 为聚合笔记或碎片原文，" +
            "TODO 为待办项列表（- [ ] / - [x]）。需要了解笔记内容时按需调用本工具或 get_page 读取，不要凭空猜测。" +
            "正文里的图片会作为真实图片发给你（占位「[图片#编号]」，编号见 image_numbers），" +
            "单次最多 ${NoteImageSupport.MAX_IMAGES_PER_RESULT} 张，超出部分计入 image_omitted，图片数据不会被截断。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "subject_id" to buildJsonObject { "type" to "string"; "description" to "笔记 ID" }
            }
            "required" to buildJsonArray { +"subject_id" }
        }

        override suspend fun execute(params: JsonObject): String {
            val subjectId = params.paramString("subject_id") ?: return missingParameter("subject_id")
            val detail = store.getSubject(subjectId)
                ?: return toolError(
                    ToolErrorCode.SUBJECT_NOT_FOUND,
                    "笔记不存在：$subjectId",
                    "subject_id" to subjectId,
                    "suggestion" to "调用 list_subjects 重新获取 id"
                )
            val payload = NoteImageSupport.extract(detail.body, images)
            val result = buildJsonObject { "content" to payload.text }
            NoteImageSupport.renderInto(result, payload)
            return result.toString()
        }
    }

    /**
     * NOTEBOOK 类工具的统一入口校验：定位笔记 + 拦掉非笔记本类型。
     * 两端共用同一批错误码（MISSING_PARAMETER / SUBJECT_NOT_FOUND / UNSUPPORTED_FOR_SUBJECT_TYPE），
     * 建议文案按桌面实际可用的工具来写，不指向手机端独有的能力。
     */
    private sealed interface NotebookLookup {
        data class Ok(val detail: NoteDetail) : NotebookLookup
        data class Fail(val error: String) : NotebookLookup
    }

    private suspend fun lookupNotebook(store: DesktopNoteStore, params: JsonObject, operation: String): NotebookLookup {
        val subjectId = params.paramString("subject_id") ?: return NotebookLookup.Fail(missingParameter("subject_id"))
        val detail = store.getSubject(subjectId)
            ?: return NotebookLookup.Fail(
                toolError(
                    ToolErrorCode.SUBJECT_NOT_FOUND,
                    "笔记不存在：$subjectId",
                    "subject_id" to subjectId,
                    "suggestion" to "调用 list_subjects 重新获取 id"
                )
            )
        // 页面对 NOTEBOOK 以外的笔记不是正文：写进去读不到、读进去也没有
        if (detail.type != "NOTEBOOK") return NotebookLookup.Fail(
            toolError(
                ToolErrorCode.UNSUPPORTED_FOR_SUBJECT_TYPE,
                "页面操作仅支持 NOTEBOOK 类型。「${detail.title}」是 ${detail.type} 类型。",
                "operation" to operation,
                "subject_id" to detail.id,
                "subject_type" to detail.type,
                "supported_types" to buildJsonArray { +"NOTEBOOK" },
                "suggestion" to "桌面端目前用 create_page 管理笔记本页面；碎片与待办内容请在手机端管理"
            )
        )
        return NotebookLookup.Ok(detail)
    }

    private fun NoteDetail.toRefs(): List<PageRef> =
        pages.map { PageRef(it.id, it.title, it.content, it.updatedAt) }

    /** 从文件夹列表里取容器；parentId 悬空（指向已删除文件夹）时视为顶层/根目录。 */
    private fun attachTo(parentId: String?, folders: List<FolderView>): FolderView? =
        FolderTreeSupport.attachTo(parentId, MoveSupport.byId(folders))
}
