package com.lingji.app.domain.tool.folder

import com.google.gson.JsonObject
import com.lingji.agent.tool.FolderTreeSupport
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.buildJsonObject
import kotlinx.coroutines.flow.first

/**
 * 文件夹工具：把首页的「文件夹」结构暴露给 agent。
 *
 * 文件夹是一等业务实体（folders 表，parentId 支持嵌套），但工具层此前没有注册任何相关工具，
 * 用户问「X 文件夹里有什么」时，模型既看不到文件夹，也不知道笔记的归属。
 * 这里只做读取；移动、新建、删除文件夹仍由界面完成，避免 agent 误动用户整理好的结构。
 */
object FolderTools {

    fun create(repo: SubjectRepository): List<Tool> = listOf(ListFolders(repo))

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
}
