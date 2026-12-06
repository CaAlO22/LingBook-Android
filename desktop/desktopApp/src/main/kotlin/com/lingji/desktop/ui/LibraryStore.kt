package com.lingji.desktop.ui

import com.lingji.core.model.NotebookPage
import com.lingji.core.model.Subject
import com.lingji.core.model.SubjectType
import com.lingji.core.model.TodoItem
import com.lingji.desktop.data.io.LibraryIo
import com.lingji.desktop.data.repository.DbStats
import com.lingji.desktop.data.repository.LibraryRepository
import com.lingji.desktop.data.repository.LibrarySnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * M2 本地库状态容器：列表 / 编辑器 / 待办的唯一状态源。
 * 写入走 [LibraryRepository]，编辑内容 450ms 防抖落库，切页/关闭时立即冲刷。
 */
class LibraryStore(
    val repo: LibraryRepository,
    private val scope: CoroutineScope,
    val dbPath: String,
) {

    data class EditorState(
        val subject: Subject,
        val pageId: String? = subject.pages?.firstOrNull()?.id,
        val preview: Boolean = false,
    )

    data class UiState(
        val loading: Boolean = true,
        val snapshot: LibrarySnapshot = LibrarySnapshot(),
        val stats: DbStats? = null,
        val folderId: String? = null,
        val editor: EditorState? = null,
        val toast: String? = null,
        val todoAddSignal: Int = 0,
        /** 玻璃胶囊输入框的唤起信号（自动化取证用，正常交互点击/聚焦即可打开）。 */
        val quickCaptureSignal: Int = 0,
        val savedAt: Long = 0,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var saveJob: Job? = null

    init {
        refresh()
    }

    suspend fun reload() {
        val snapshot = repo.load()
        val stats = repo.stats()
        _state.update { it.copy(loading = false, snapshot = snapshot, stats = stats) }
    }

    fun refresh() {
        scope.launch { reload() }
    }

    fun toast(message: String) = _state.update { it.copy(toast = message) }

    fun dismissToast() = _state.update { it.copy(toast = null) }

    fun selectFolder(id: String?) = _state.update { it.copy(folderId = id) }

    // ───────────────────────── 列表操作 ─────────────────────────

    fun createNote(type: SubjectType) {
        val title = when (type) {
            SubjectType.NOTEBOOK -> "未命名笔记"
            SubjectType.FRAGMENT -> "未命名碎片"
            SubjectType.TODO -> "未命名待办"
        }
        val folderId = _state.value.folderId
        scope.launch {
            runCatching {
                val subject = repo.createNote(type, folderId, title)
                reload()
                _state.update { it.copy(editor = EditorState(subject)) }
                toast("已创建：$title")
            }.onFailure { toast("创建失败：${it.message}") }
        }
    }

    /**
     * 玻璃输入胶囊的快速记录：把输入文本作为标题新建一条笔记，停留在列表页。
     * 冲突取舍：桌面端没有“碎片”聚合流程，统一落到笔记（NOTEBOOK），与 Android 数据模型兼容。
     */
    fun quickCapture(text: String) {
        val title = text.trim()
        if (title.isEmpty()) return
        val folderId = _state.value.folderId
        scope.launch {
            runCatching {
                repo.createNote(SubjectType.NOTEBOOK, folderId, title)
                reload()
                toast("已快速记录：$title")
            }.onFailure { toast("快速记录失败：${it.message}") }
        }
    }

    fun createFolder(name: String) {
        if (name.isBlank()) return
        scope.launch {
            runCatching {
                repo.createFolder(name.trim(), _state.value.folderId)
                reload()
                toast("已创建文件夹：${name.trim()}")
            }.onFailure { toast("创建文件夹失败：${it.message}") }
        }
    }

    fun deleteNote(id: String) {
        val title = _state.value.snapshot.subjects.firstOrNull { it.id == id }?.title.orEmpty()
        scope.launch {
            runCatching {
                repo.deleteNote(id)
                reload()
                toast("已删除：$title")
            }.onFailure { toast("删除失败：${it.message}") }
        }
    }

    fun openNote(id: String) {
        flushCurrentEditor()
        val subject = _state.value.snapshot.subjects.firstOrNull { it.id == id } ?: return
        _state.update { it.copy(editor = EditorState(subject)) }
    }

    fun closeEditor() {
        flushCurrentEditor()
        _state.update { it.copy(editor = null) }
    }

    fun togglePreview() = _state.update { st ->
        st.copy(editor = st.editor?.copy(preview = !st.editor.preview))
    }

    fun requestTodoInput() = _state.update { it.copy(todoAddSignal = it.todoAddSignal + 1) }

    fun requestQuickCaptureInput() =
        _state.update { it.copy(quickCaptureSignal = it.quickCaptureSignal + 1) }

    // ───────────────────────── 编辑 ─────────────────────────

    fun updateTitle(title: String) {
        val editor = _state.value.editor ?: return
        val subject = editor.subject.copy(title = title)
        putSubject(subject)
        scheduleSave { repo.updateSubject(subject) }
    }

    fun selectPage(pageId: String) {
        val editor = _state.value.editor ?: return
        _state.update { it.copy(editor = editor.copy(pageId = pageId)) }
    }

    fun updatePageTitle(title: String) {
        val editor = _state.value.editor ?: return
        val pageId = editor.pageId ?: return
        val page = editor.subject.pages.orEmpty().firstOrNull { it.id == pageId } ?: return
        val updated = page.copy(title = title, updatedAt = System.currentTimeMillis())
        val subject = editor.subject.copy(pages = editor.subject.pages.orEmpty().map {
            if (it.id == pageId) updated else it
        })
        putSubject(subject)
        scheduleSave { repo.savePage(subject.id, updated) }
    }

    fun updatePageContent(content: String) {
        val editor = _state.value.editor ?: return
        val pageId = editor.pageId ?: return
        val page = editor.subject.pages.orEmpty().firstOrNull { it.id == pageId } ?: return
        val updated = page.copy(content = content, updatedAt = System.currentTimeMillis())
        val subject = editor.subject.copy(pages = editor.subject.pages.orEmpty().map {
            if (it.id == pageId) updated else it
        })
        putSubject(subject)
        scheduleSave { repo.savePage(subject.id, updated) }
    }

    fun updateFragmentNote(content: String) {
        val editor = _state.value.editor ?: return
        val subject = editor.subject.copy(aggregatedNote = content)
        putSubject(subject)
        scheduleSave { repo.updateSubject(subject) }
    }

    fun addPage() {
        val editor = _state.value.editor ?: return
        if (editor.subject.type != SubjectType.NOTEBOOK) return
        scope.launch {
            runCatching {
                val page = repo.addPage(editor.subject.id)
                val subject = editor.subject.copy(pages = editor.subject.pages.orEmpty() + page)
                putSubject(subject)
                _state.update { it.copy(editor = it.editor?.copy(pageId = page.id)) }
            }.onFailure { toast("添加页面失败：${it.message}") }
        }
    }

    fun deletePage(pageId: String) {
        val editor = _state.value.editor ?: return
        val pages = editor.subject.pages.orEmpty()
        if (pages.size <= 1) {
            toast("至少保留一页")
            return
        }
        scope.launch {
            runCatching {
                repo.deletePage(editor.subject.id, pageId)
                val remaining = pages.filterNot { it.id == pageId }
                val subject = editor.subject.copy(pages = remaining)
                putSubject(subject)
                _state.update { st ->
                    st.copy(editor = st.editor?.copy(pageId = remaining.firstOrNull()?.id))
                }
            }.onFailure { toast("删除页面失败：${it.message}") }
        }
    }

    // ───────────────────────── 待办 ─────────────────────────

    fun addTodo(text: String) {
        val content = text.trim()
        if (content.isEmpty()) return
        val editor = _state.value.editor ?: return
        if (editor.subject.type != SubjectType.TODO) return
        val order = (editor.subject.todoItems.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val item = TodoItem(content = content, sortOrder = order)
        val subject = editor.subject.copy(todoItems = editor.subject.todoItems + item)
        putSubject(subject)
        scope.launch {
            runCatching { repo.upsertTodo(subject.id, item) }
                .onFailure { toast("保存待办失败：${it.message}") }
        }
    }

    fun toggleTodo(itemId: String) {
        val editor = _state.value.editor ?: return
        val item = editor.subject.todoItems.firstOrNull { it.id == itemId } ?: return
        // 勾上时落下完成时刻，取消时清回 0（与手机端 setTodoItemDone 同一口径）
        val done = !item.isDone
        val updated = item.copy(isDone = done, completedAt = if (done) System.currentTimeMillis() else 0L)
        val subject = editor.subject.copy(todoItems = editor.subject.todoItems.map {
            if (it.id == itemId) updated else it
        })
        putSubject(subject)
        scope.launch {
            runCatching { repo.upsertTodo(subject.id, updated) }
                .onFailure { toast("更新待办失败：${it.message}") }
        }
    }

    fun deleteTodo(itemId: String) {
        val editor = _state.value.editor ?: return
        val subject = editor.subject.copy(todoItems = editor.subject.todoItems.filterNot { it.id == itemId })
        putSubject(subject)
        scope.launch {
            runCatching { repo.deleteTodo(subject.id, itemId) }
                .onFailure { toast("删除待办失败：${it.message}") }
        }
    }

    // ───────────────────────── 导入导出 ─────────────────────────

    fun exportJson(file: File) {
        scope.launch {
            runCatching {
                val target = withJsonExtension(file)
                LibraryIo.writeJson(target, repo.load())
                toast("已导出 JSON：${target.name}")
            }.onFailure { toast("导出 JSON 失败：${it.message}") }
        }
    }

    fun exportMarkdown(dir: File) {
        scope.launch {
            runCatching {
                val count = LibraryIo.writeAllMarkdown(dir, repo.load())
                toast("已导出 $count 篇 Markdown 到 ${dir.name}/")
            }.onFailure { toast("导出 Markdown 失败：${it.message}") }
        }
    }

    fun importJson(file: File) {
        scope.launch {
            runCatching {
                val snapshot = LibraryIo.readJson(file)
                repo.importSnapshot(snapshot)
                reload()
                toast("已导入 ${snapshot.subjects.size} 篇笔记 / ${snapshot.folders.size} 个文件夹")
            }.onFailure { toast("导入 JSON 失败：${it.message}") }
        }
    }

    fun importMarkdown(file: File) {
        scope.launch {
            runCatching {
                val subject = LibraryIo.markdownAsSubject(file, _state.value.folderId)
                repo.importSnapshot(LibrarySnapshot(subjects = listOf(subject)))
                reload()
                toast("已导入 Markdown：$subject.title")
            }.onFailure { toast("导入 Markdown 失败：${it.message}") }
        }
    }

    // ───────────────────────── 内部 ─────────────────────────

    private fun putSubject(subject: Subject) {
        _state.update { st ->
            val subjects = st.snapshot.subjects.map { if (it.id == subject.id) subject else it }
            val normalized = if (subjects.none { it.id == subject.id }) subjects + subject else subjects
            st.copy(
                snapshot = st.snapshot.copy(subjects = normalized),
                editor = st.editor?.let { ed ->
                    if (ed.subject.id == subject.id) ed.copy(subject = subject) else ed
                },
            )
        }
    }

    private fun scheduleSave(block: suspend () -> Unit) {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(450)
            runCatching { block() }
                .onSuccess { _state.update { it.copy(savedAt = System.currentTimeMillis()) } }
                .onFailure { toast("自动保存失败：${it.message}") }
        }
    }

    private fun flushCurrentEditor() {
        saveJob?.cancel()
        val editor = _state.value.editor ?: return
        val subject = editor.subject
        scope.launch { persistEditor(subject) }
    }

    private suspend fun persistEditor(subject: Subject) {
        runCatching {
            if (subject.type == SubjectType.NOTEBOOK) {
                subject.pages.orEmpty().forEach { page -> repo.savePage(subject.id, page) }
            }
            repo.updateSubject(subject)
            _state.update { it.copy(savedAt = System.currentTimeMillis()) }
        }.onFailure { toast("保存失败：${it.message}") }
    }

    private fun withJsonExtension(file: File): File =
        if (file.name.endsWith(".json", ignoreCase = true)) file else File(file.parentFile, "${file.name}.json")

    companion object {
        fun pageContentOf(subject: Subject, pageId: String?): String = when (subject.type) {
            SubjectType.NOTEBOOK ->
                subject.pages.orEmpty().firstOrNull { it.id == pageId }?.content.orEmpty()

            else -> subject.aggregatedNote
        }

        fun editorMarkdown(editor: EditorState): String = when (editor.subject.type) {
            SubjectType.NOTEBOOK -> pageContentOf(editor.subject, editor.pageId)
            else -> editor.subject.aggregatedNote
        }
    }
}

/** 页面的简短预览文本。 */
fun NotebookPage.snippet(limit: Int = 120): String = content
    .replace(Regex("[#>*`|\\[\\]()_-]+"), " ")
    .replace(Regex("\\s+"), " ")
    .trim()
    .take(limit)
