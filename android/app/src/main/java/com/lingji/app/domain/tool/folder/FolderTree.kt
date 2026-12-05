package com.lingji.app.domain.tool.folder

import com.lingji.agent.tool.FolderTreeSupport
import com.lingji.agent.tool.FolderView
import com.lingji.agent.tool.NoteView
import com.lingji.app.domain.model.Folder
import com.lingji.app.domain.model.Subject

/**
 * 文件夹归属解析：把 Room 里的 [Folder] 适配到共享层 [FolderTreeSupport]。
 *
 * 层级、路径、计数的算法在共享层，桌面端走同一段代码，两端 list_folders 的返回体才能一致。
 * 关键口径是「悬空引用回落」：`folderId` / `parentId` 指向的文件夹可能已经不存在
 * （跨设备导入的笔记、文件夹被异常删除），界面上这类内容回落到顶层展示，工具层必须同样回落，
 * 否则 agent 会报告一个用户在界面上点不到的文件夹。
 */
internal object FolderTree {

    fun view(folders: List<Folder>): List<FolderView> =
        folders.map { FolderView(it.id, it.name, it.parentId, it.orderIndex) }

    fun index(folders: List<Folder>): Map<String, FolderView> = FolderTreeSupport.index(view(folders))

    /** folderId 为 null 或指向不存在的文件夹时返回 null（表示无归属）。 */
    fun parentOf(folderId: String?, byId: Map<String, FolderView>): FolderView? =
        FolderTreeSupport.attachTo(folderId, byId)

    /** 笔记归属列表用的轻量视图。 */
    fun notes(subjects: List<Subject>): List<NoteView> = subjects.map { NoteView(it.id, it.folderId) }
}
