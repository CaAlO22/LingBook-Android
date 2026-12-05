package com.lingji.agent.tool

import com.google.gson.JsonArray

/**
 * 文件夹（笔记分组）的跨端共用解析与渲染。
 *
 * 手机端 rooms 里的 folders 表与桌面 SQLite 的 folders 表结构一致（id / name / parentId / orderIndex），
 * 平台侧只负责把各自的实体转成 [FolderView] 与 [NoteView]，层级、路径、计数一律在这里算，
 * 这样 list_folders 在两端的返回体可以逐字段对齐（仓库约定：同名同参同返回）。
 */
data class FolderView(val id: String, val name: String, val parentId: String?, val orderIndex: Int = 0)

/** 笔记的归属信息：只需要 id 与 folderId，避免把整篇正文带进工具层。 */
data class NoteView(val id: String, val folderId: String?)

object FolderTreeSupport {

    /** id 索引，只保留真实存在的节点。 */
    fun index(folders: List<FolderView>): Map<String, FolderView> = folders.associateBy { it.id }

    /**
     * 解析父级：parentId 指向已不存在的文件夹时返回 null（视为顶层）。
     * 与首页展示层一致——这类内容界面上回落到顶层，agent 也不能报出一个用户点不到的层级。
     */
    fun attachTo(parentId: String?, byId: Map<String, FolderView>): FolderView? = parentId?.let { byId[it] }

    /** 笔记所属的文件夹；folderId 悬空时返回 null（无归属）。 */
    fun ownerOf(note: NoteView, byId: Map<String, FolderView>): FolderView? = attachTo(note.folderId, byId)

    /** 从根到自身的名字路径，如「学校 / 数学」。悬空父级自动截断，不会拼出幽灵层级。 */
    fun path(folder: FolderView, byId: Map<String, FolderView>): String {
        val names = ArrayDeque<String>()
        val seen = HashSet<String>()
        var cursor: FolderView? = folder
        // 库里若混进环形 parentId，也不能把工具调用挂死
        while (cursor != null && seen.add(cursor.id)) {
            names.addFirst(cursor.name)
            cursor = attachTo(cursor.parentId, byId)
        }
        return names.joinToString(" / ")
    }

    /**
     * `list_folders` 的返回体：按层级深度优先，同层沿用用户的 orderIndex 降序（与首页排序一致）。
     * 每项含 id / name / path / parent_id（顶层不带）/ note_count / subfolder_count / depth。
     */
    fun render(folders: List<FolderView>, notes: List<NoteView>): JsonArray {
        val byId = index(folders)
        val roots = folders
            .filter { attachTo(it.parentId, byId) == null }
            .sortedByDescending { it.orderIndex }
        val visited = HashSet<String>()
        return buildJsonArray {
            roots.forEach { appendNode(it, folders, notes, byId, 0, visited) }
        }
    }

    private fun JsonArrayBuilder.appendNode(
        folder: FolderView,
        all: List<FolderView>,
        notes: List<NoteView>,
        byId: Map<String, FolderView>,
        depth: Int,
        visited: MutableSet<String>
    ) {
        // 环与重复挂载都只输出一次，保证树形不会被展开成无限递归
        if (!visited.add(folder.id)) return
        +buildJsonObject {
            "id" to folder.id
            "name" to folder.name
            "path" to path(folder, byId)
            val parentId = folder.parentId?.takeIf { byId.containsKey(it) }
            if (parentId != null) "parent_id" to parentId
            "note_count" to notes.count { it.folderId == folder.id }
            "subfolder_count" to all.count { it.parentId == folder.id }
            "depth" to depth
        }
        all.filter { it.parentId == folder.id }
            .sortedByDescending { it.orderIndex }
            .forEach { appendNode(it, all, notes, byId, depth + 1, visited) }
    }
}
