package com.lingji.desktop.data.repository

import com.lingji.core.agent.desktop.DesktopNoteStore
import com.lingji.core.agent.desktop.NoteFolder
import com.lingji.core.agent.desktop.NotePage
import com.lingji.core.agent.desktop.NotePageContent
import com.lingji.core.agent.desktop.NoteDetail
import com.lingji.core.agent.desktop.NoteSubject
import com.lingji.core.model.SubjectType
import com.lingji.core.model.fullNoteContent

/** 把桌面本地库（SQLite + LibraryRepository）暴露给 agent 的笔记工具。 */
class LibraryNoteStore(private val repo: LibraryRepository) : DesktopNoteStore {

    override suspend fun listSubjects(): List<NoteSubject> =
        repo.load().subjects.map { NoteSubject(it.id, it.title, it.type.name, it.folderId) }

    /** 文件夹是桌面本地库的一等实体，之前只被界面读取，agent 侧完全看不到。 */
    override suspend fun listFolders(): List<NoteFolder> =
        repo.load().folders.map { NoteFolder(it.id, it.name, it.parentId, it.orderIndex) }

    override suspend fun createSubject(title: String, type: String): NoteSubject {
        val subjectType = runCatching { SubjectType.valueOf(type.uppercase()) }
            .getOrDefault(SubjectType.NOTEBOOK)
        val subject = repo.createNote(subjectType, null, title)
        return NoteSubject(subject.id, subject.title, subject.type.name)
    }

    override suspend fun createPage(subjectId: String, title: String, content: String): NotePage? {
        val subject = repo.load().subjects.firstOrNull { it.id == subjectId } ?: return null
        if (subject.type != SubjectType.NOTEBOOK) return null
        val page = repo.addPage(subjectId, title.ifBlank { "新页面" })
        repo.savePage(subjectId, page.copy(content = content))
        return NotePage(page.id, page.title)
    }

    /**
     * 读取正文：页面顺序即 notebook_pages.orderIndex（readSnapshot 已按序读出），
     * [NoteDetail.body] 用与手机端 `Subject.fullNoteContent()` 同一份共享层实现，
     * content 保持库内原样（内联 data URI 不裁剪），图片注入由工具层的 NoteImageSupport 负责。
     */
    override suspend fun getSubject(subjectId: String): NoteDetail? {
        val subject = repo.load().subjects.firstOrNull { it.id == subjectId } ?: return null
        return NoteDetail(
            id = subject.id,
            title = subject.title,
            type = subject.type.name,
            folderId = subject.folderId,
            pages = subject.pages.orEmpty().map { NotePageContent(it.id, it.title, it.content, it.updatedAt) },
            body = subject.fullNoteContent()
        )
    }

    /** 移动只更新归属列与排序，行不删不建，因此云同步按 updatedAt 上推、无需墓碑。 */
    override suspend fun moveSubject(subjectId: String, folderId: String?): Boolean =
        repo.moveSubjectToFolder(subjectId, folderId)

    override suspend fun moveFolder(folderId: String, parentId: String?): Boolean =
        repo.moveFolderToParent(folderId, parentId)
}
