package com.lingji.desktop.ui

import androidx.compose.runtime.*
import com.lingji.core.model.Folder
import com.lingji.core.model.Subject
import com.lingji.core.model.SubjectType

internal enum class Ordering(val label: String) {
    RECENT("最近创建"), OLDEST("最早创建"), TITLE("标题顺序")
}

internal class LibraryView {
    var collapsed by mutableStateOf(false)
    var list by mutableStateOf(false)
    var filter by mutableStateOf<SubjectType?>(null)
    var ordering by mutableStateOf(Ordering.RECENT)
    var query by mutableStateOf("")
    var quick by mutableStateOf("")
    var folded by mutableStateOf(setOf<String>())
    fun reset(type: SubjectType? = null) {
        filter = type
        query = ""
    }
}

internal data class FolderRow(val folder: Folder, val depth: Int, val hasChildren: Boolean)

internal fun folderRows(folders: List<Folder>, folded: Set<String> = emptySet(), exclude: String? = null): List<FolderRow> {
    val byParent = folders.groupBy { it.parentId }
    val ids = folders.map { it.id }.toSet()
    val visited = mutableSetOf<String>()
    val result = mutableListOf<FolderRow>()
    fun visit(folder: Folder, depth: Int) {
        if (!visited.add(folder.id) || folder.id == exclude) return
        val children = byParent[folder.id].orEmpty()
        result += FolderRow(folder, depth, children.isNotEmpty())
        if (folder.id !in folded) children.forEach { visit(it, depth + 1) }
    }
    folders.filter { it.parentId !in ids }.forEach { visit(it, 0) }
    return result
}

internal data class NoteHit(val subject: Subject, val pageId: String? = null, val excerpt: String? = null)

internal fun findNotes(subjects: List<Subject>, folderId: String?, type: SubjectType?, query: String, order: Ordering): List<NoteHit> {
    val key = query.trim()
    val hits = subjects.mapNotNull { s ->
        if ((folderId != null && s.folderId != folderId) || (type != null && s.type != type)) return@mapNotNull null
        if (key.isEmpty() || s.title.contains(key, true)) return@mapNotNull NoteHit(s)
        fun match(text: String, page: String? = null): NoteHit? {
            val index = text.indexOf(key, ignoreCase = true)
            if (index < 0) return null
            return NoteHit(s, page, text.substring(maxOf(0, index - 32), minOf(text.length, index + 100)))
        }
        when (s.type) {
            SubjectType.NOTEBOOK -> s.pages.orEmpty().firstNotNullOfOrNull {
                match(it.title, it.id) ?: match(com.lingji.core.llm.LLMService.stripDataImages(it.content), it.id)
            } ?: s.usableIndexes().values.firstNotNullOfOrNull { entry ->
                match(entry.summary, entry.pageId) ?: match(entry.keywords.joinToString(" · "), entry.pageId)
            }
            SubjectType.TODO -> s.todoItems.firstNotNullOfOrNull { match(it.content) }
            SubjectType.FRAGMENT -> match(s.aggregatedNote) ?: match(s.studyPlan)
                ?: (s.unmergedFragments + s.fragments).firstNotNullOfOrNull { match(it.content) }
        }
    }
    return when (order) {
        Ordering.RECENT -> hits.sortedByDescending { it.subject.createdAt }
        Ordering.OLDEST -> hits.sortedBy { it.subject.createdAt }
        Ordering.TITLE -> {
            val collator = java.text.Collator.getInstance(java.util.Locale.CHINA)
            hits.sortedWith { a, b -> collator.compare(a.subject.title, b.subject.title) }
        }
    }
}

internal fun Subject.summary(): String {
    val raw = when (type) {
        SubjectType.NOTEBOOK -> pages.orEmpty().firstOrNull { it.content.isNotBlank() }?.content.orEmpty()
        SubjectType.FRAGMENT -> unmergedFragments.lastOrNull()?.content ?: aggregatedNote.ifBlank { fragments.lastOrNull()?.content.orEmpty() }
        SubjectType.TODO -> todoItems.sortedBy { it.isDone }.take(3).joinToString("  ·  ") { it.content }
    }
    return raw.take(240).substringBefore("data:image/").replace(Regex("[#>*`|\\[\\]()_]+"), "")
        .replace(Regex("\\s+"), " ").trim().ifBlank { if ("data:image/" in raw) "图片" else "暂无内容" }
}
