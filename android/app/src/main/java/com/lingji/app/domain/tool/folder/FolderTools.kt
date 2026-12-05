package com.lingji.app.domain.tool.folder

import com.google.gson.JsonObject
import com.lingji.agent.tool.FolderTreeSupport
import com.lingji.agent.tool.FolderView
import com.lingji.agent.tool.MoveSupport
import com.lingji.agent.tool.MoveTargetIssue
import com.lingji.app.domain.model.TempTodo
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.missingParameter
import com.lingji.app.domain.tool.paramString
import com.lingji.app.domain.tool.subjectNotFound
import com.lingji.app.domain.tool.toolError
import kotlinx.coroutines.flow.first

/**
 * 文件夹工具：把首页的「文件夹」结构暴露给 agent，并允许调整位置。
 *
 * 文件夹是一等业务实体（folders 表，parentId 支持嵌套）。此前工具层只有 list_folders，
 * 用户说「把这篇笔记放进 X 文件夹」「把 X 文件夹挪到 Y 下面」时，agent 看得到层级却动不了——
 * 仓储层的 moveSubjectToFolder / removeSubjectFromFolder / moveFolderToFolder 只有界面在用。
 * 这里补上两个移动工具（校验与返回体渲染都在共享层 MoveSupport，桌面端走同一段代码）；
 * 文件夹的新建、重命名、删除仍然只由界面完成，避免 agent 误删用户整理好的结构。
 */
object FolderTools {

    fun create(repo: SubjectRepository): List<Tool> = listOf(
        ListFolders(repo),
        MoveSubjectToFolder(repo),
        MoveFolderToFolder(repo)
    )

    /** 与桌面端 DesktopNoteTools 的 list_folders 同名同参，返回体由共享层 FolderTreeSupport 统一渲染。 */
    private class ListFolders(private val repo: SubjectRepository) : Tool {
        override val name = "list_folders"
        override val description = "列出用户的所有文件夹（笔记分组），按层级深度优先顺序返回：" +
            "id、name、path（如「学校 / 数学」）、parent_id（顶层文件夹不带该字段）、" +
            "note_count（直接放在里面的笔记数）、subfolder_count（直接子文件夹数）、depth（0 起算的层级）。" +
            "配合 list_subjects 返回的 folder_id / folder_name 即可回答「某个文件夹里有哪些笔记」；" +
            "folder_id 指向已删除文件夹的笔记算作无归属（与首页回落一致）。"
        override val parameters = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {}
        }

        override suspend fun execute(params: JsonObject): String {
            val folders = FolderTree.view(repo.getAllFolders().first())
            val notes = FolderTree.notes(repo.getAllSubjects().first())
            return FolderTreeSupport.render(folders, notes).toString()
        }
    }

    /** 与桌面端同名同参同返回：描述与参数表都取自共享层 [MoveSupport]。 */
    private class MoveSubjectToFolder(private val repo: SubjectRepository) : Tool {
        override val name = "move_subject_to_folder"
        override val description = MoveSupport.MOVE_SUBJECT_DESCRIPTION
        override val parameters = MoveSupport.subjectParameters()

        override suspend fun execute(params: JsonObject): String {
            val subjectId = params.paramString("subject_id") ?: return missingParameter("subject_id")
            val targetId = params.paramString("target_folder_id")
            if (subjectId == TempTodo.SUBJECT_ID) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "「${TempTodo.TITLE}」是聚合页的系统载体笔记，不参与文件夹归属",
                    "subject_id" to subjectId,
                    "suggestion" to "临时代办只在聚合页内增删改；要整理其他笔记，先 list_subjects 确认 id"
                )
            }
            val subject = repo.getSubjectByIdOnce(subjectId) ?: return subjectNotFound(subjectId)
            val folders = FolderTree.view(repo.getAllFolders().first())
            if (targetId != null && folders.none { it.id == targetId }) {
                return MoveSupport.folderMissingError(targetId)
            }
            if (targetId != null) {
                repo.moveSubjectToFolder(subjectId, targetId)
            } else {
                repo.removeSubjectFromFolder(subjectId)
            }
            // 移动之后再读一次归属，返回体里的 location 才是用户能看到的真实位置
            val moved = repo.getSubjectByIdOnce(subjectId) ?: subject
            return MoveSupport.subjectMoved(subjectId, containerOf(moved.folderId, folders), folders).toString()
        }
    }

    /** 与桌面端同名同参同返回；成环与自环在调用仓储前显式报错（仓储层原本只是静默 return）。 */
    private class MoveFolderToFolder(private val repo: SubjectRepository) : Tool {
        override val name = "move_folder_to_folder"
        override val description = MoveSupport.MOVE_FOLDER_DESCRIPTION
        override val parameters = MoveSupport.folderParameters()

        override suspend fun execute(params: JsonObject): String {
            val folderId = params.paramString("folder_id") ?: return missingParameter("folder_id")
            val targetId = params.paramString("target_folder_id")
            val folders = FolderTree.view(repo.getAllFolders().first())
            val moving = folders.firstOrNull { it.id == folderId }
                ?: return MoveSupport.notFound("folder", folderId)
            when (MoveSupport.checkFolderMove(folderId, targetId, folders)) {
                MoveTargetIssue.Missing -> return MoveSupport.folderMissingError(targetId!!)
                MoveTargetIssue.Self -> return MoveSupport.selfMoveError()
                MoveTargetIssue.Descendant -> return MoveSupport.descendantError()
                MoveTargetIssue.None -> Unit
            }
            repo.moveFolderToFolder(folderId, targetId)
            val updated = FolderTree.view(repo.getAllFolders().first())
            val moved = updated.firstOrNull { it.id == folderId } ?: moving
            return MoveSupport.folderMoved(moved, containerOf(moved.parentId, updated), updated).toString()
        }
    }

    /** folderId 悬空（指向已删除文件夹）时视为根目录，与首页回落口径一致。 */
    private fun containerOf(folderId: String?, folders: List<FolderView>): FolderView? =
        FolderTreeSupport.attachTo(folderId, MoveSupport.byId(folders))
}
