package com.lingji.agent.tool

import com.google.gson.JsonObject

/**
 * 「移动」类工具的共用校验与返回渲染（跨端单一真源）。
 *
 * 移动的仓储原语两端早就有（安卓 `SubjectRepository.moveSubjectToFolder /
 * moveFolderToFolder`，桌面 `LibraryRepository`），缺的是工具层的参数校验与统一返回。
 * 这里把规则收敛成一份：目标不存在、移入自身、移入自己的子孙（成环）都在调用仓储前
 * 显式报错；成功后两端返回体逐字节一致（仓库约定「同名同参同返回」）。
 */
enum class MoveTargetIssue { None, Missing, Self, Descendant }

object MoveSupport {

    /**
     * 两端共用的工具文案与参数 schema：仓库约定「同名同参同返回」，
     * 描述与 properties 也从这里出，接入新端时不可能写歪。
     * 安卓 ToolRegistry 暴露 schema 时会自动为 subject_id 追加 subject_title 别名并放宽 required。
     */
    const val MOVE_SUBJECT_DESCRIPTION =
        "把一篇笔记移动到指定文件夹，或移回根目录（首页）。subject_id 必填，取 list_subjects 的 id。" +
            "target_folder_id 选填：要移入的目标文件夹 id（取 list_folders 的 id）；留空或不传即移回根目录。" +
            "目标文件夹不存在时返回错误，不会把笔记悄悄移丢；" +
            "移动只改归属与排序，正文内容与云同步不受影响。"

    const val MOVE_FOLDER_DESCRIPTION =
        "调整文件夹层级：把一个文件夹移动到另一个文件夹下面，或移回顶层。folder_id 必填，取 list_folders 的 id。" +
            "target_folder_id 选填：新的上级文件夹 id；留空或不传即移到顶层。" +
            "里面的笔记与子文件夹跟着一起走，不需要逐个移动。" +
            "不能移动到自身或自己的子孙里（否则层级成环），目标不存在时返回错误。"

    /** `move_subject_to_folder` 的参数表（两端同一份对象结构）。 */
    fun subjectParameters(): JsonObject = buildJsonObject {
        "type" to "object"
        "properties" to buildJsonObject {
            "subject_id" to buildJsonObject {
                "type" to "string"
                "description" to "要移动的笔记 id（list_subjects 的 id）"
            }
            "target_folder_id" to buildJsonObject {
                "type" to "string"
                "description" to "目标文件夹 id（list_folders 的 id）；留空表示移回根目录（首页）"
            }
        }
        "required" to buildJsonArray { +"subject_id" }
    }

    /** `move_folder_to_folder` 的参数表（两端同一份对象结构）。 */
    fun folderParameters(): JsonObject = buildJsonObject {
        "type" to "object"
        "properties" to buildJsonObject {
            "folder_id" to buildJsonObject {
                "type" to "string"
                "description" to "要移动的文件夹 id（list_folders 的 id）"
            }
            "target_folder_id" to buildJsonObject {
                "type" to "string"
                "description" to "新的上级文件夹 id（list_folders 的 id）；留空表示移到顶层"
            }
        }
        "required" to buildJsonArray { +"folder_id" }
    }

    /** 笔记/文件夹本身不存在（移动类工具共用；object_type 区分 subject / folder）。 */
    fun notFound(objectType: String, id: String): String = toolError(
        ToolErrorCode.OBJECT_NOT_FOUND,
        "$objectType 不存在：$id",
        "object_type" to objectType,
        "object_id" to id,
        "suggestion" to "先调用对应的 list_* 工具重新获取 id"
    )

    /** 仓储层拒绝（并发删除、成环兜底）：明确失败，不能回报成功。 */
    fun rejected(objectType: String, id: String): String = toolError(
        ToolErrorCode.EXECUTION_FAILED,
        "移动失败：$objectType $id 的目标已不可用（可能刚被删除）",
        "object_type" to objectType,
        "object_id" to id,
        "suggestion" to "重新 list 一次确认现状，再决定目标"
    )

    fun byId(folders: List<FolderView>): Map<String, FolderView> = folders.associateBy { it.id }

    /**
     * 校验把 [movingId] 移到 [targetId] 下（targetId 为 null 表示回到顶层/根目录）。
     * 沿目标的祖先链上溯找自己，而不是只看直接子级；seen 兜底库里已有的环，避免死循环。
     */
    fun checkFolderMove(movingId: String, targetId: String?, folders: List<FolderView>): MoveTargetIssue {
        if (targetId == null) return MoveTargetIssue.None
        if (movingId == targetId) return MoveTargetIssue.Self
        val index = byId(folders)
        if (!index.containsKey(targetId)) return MoveTargetIssue.Missing
        var cursor: String? = targetId
        val seen = mutableSetOf<String>()
        while (cursor != null && seen.add(cursor)) {
            if (cursor == movingId) return MoveTargetIssue.Descendant
            cursor = index[cursor]?.parentId?.takeIf { index.containsKey(it) }
        }
        return MoveTargetIssue.None
    }

    /** 笔记要移进的文件夹不存在：明确报错，绝不能悄悄把笔记移丢。 */
    fun folderMissingError(targetId: String): String = toolError(
        ToolErrorCode.OBJECT_NOT_FOUND,
        "文件夹不存在：$targetId",
        "folder_id" to targetId,
        "suggestion" to "先用 list_folders 查看现有文件夹的 id；想移回首页/根目录，请不要传 target_folder_id"
    )

    fun selfMoveError(): String = toolError(
        ToolErrorCode.INVALID_PARAMETER,
        "不能把文件夹移动到它自己里面",
        "suggestion" to "换一个目标文件夹，或不传 target_folder_id 移回顶层"
    )

    fun descendantError(): String = toolError(
        ToolErrorCode.INVALID_PARAMETER,
        "不能把文件夹移动到它自己的子文件夹下，否则层级会成环",
        "suggestion" to "只能移动到不在该文件夹子树内的文件夹；用 list_folders 对照两者的 path 再选目标"
    )

    /** move_subject_to_folder 成功返回体；container 为 null 表示移回根目录。 */
    fun subjectMoved(subjectId: String, container: FolderView?, folders: List<FolderView>): JsonObject =
        buildJsonObject {
            "success" to true
            "subject_id" to subjectId
            // location 用可读路径，agent 复述结果时不必再抄一次 uuid
            "location" to (container?.let { FolderTreeSupport.path(it, byId(folders)) } ?: "根目录")
            if (container != null) "folder_id" to container.id
        }

    /** move_folder_to_folder 成功返回体；folder 是移动的文件夹本身，parent 是新容器（null=顶层）。 */
    fun folderMoved(folder: FolderView, parent: FolderView?, folders: List<FolderView>): JsonObject {
        val index = byId(folders)
        return buildJsonObject {
            "success" to true
            "folder_id" to folder.id
            // 移动后的新 path：新容器路径 + 自己的名字；顶层就是自己的名字
            "path" to (parent?.let { FolderTreeSupport.path(it, index) + " / " + folder.name } ?: folder.name)
            "location" to (parent?.let { FolderTreeSupport.path(it, index) } ?: "顶层")
            if (parent != null) "parent_id" to parent.id
        }
    }
}
