package com.lingji.desktop.ui

import com.lingji.core.model.Fragment
import com.lingji.core.model.Folder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.lingji.core.model.NotebookPage
import com.lingji.core.model.PageIndexEntry
import com.lingji.core.model.Subject
import com.lingji.core.model.SubjectType
import com.lingji.core.model.TodoItem
import com.lingji.core.model.TodoRepeat
import com.lingji.desktop.data.io.LibraryIo
import com.lingji.desktop.data.io.NotebookPdf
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
        val pageId: String? = subject.lastOpenedPageId?.takeIf { id -> subject.pages.orEmpty().any { it.id == id } } ?: subject.pages?.firstOrNull()?.id,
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
        val dirty: Boolean = false,
        val busy: Boolean = false,
        val progress: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var saveJob: Job? = null
    private val saveMutex = Mutex()
    private var baseline: Subject? = null
    private var operation: Job? = null

    init {
        refresh()
    }

    suspend fun reload() {
        val snapshot = repo.load()
        val stats = repo.stats()
        _state.update { it.copy(loading = false, snapshot = snapshot, stats = stats,
            folderId = it.folderId?.takeIf { id -> snapshot.folders.any { folder -> folder.id == id } }) }
    }

    fun refresh() {
        runOperation("读取笔记库") { reload() }
    }

    fun toast(message: String) = _state.update { it.copy(toast = message) }

    fun dismissToast() = _state.update { it.copy(toast = null) }

    fun selectFolder(id: String?) = _state.update { it.copy(folderId = id) }

    // ───────────────────────── 列表操作 ─────────────────────────

    private fun runOperation(label: String, action: suspend () -> Unit) {
        if (_state.value.busy) return toast("上一个操作仍在进行，请稍后重试")
        _state.update { it.copy(busy = true) }
        operation = scope.launch {
            try { action() }
            catch (e: Exception) { toast("${label}失败：" + e.message) }
            finally { _state.update { it.copy(busy = false, loading = false, progress = null) } }
        }
    }

    fun createNote(type: SubjectType) = runOperation("新建") {
        val subject = repo.createNote(type, state.value.folderId, "")
        reload()
        openNote(subject.id)
    }

    fun quickCapture(text: String, onSaved: () -> Unit = {}) {
        val content = text.trim().ifEmpty { return }
        val folder = state.value.folderId
        runOperation("快速记录") {
            val note = Subject(title = content.lineSequence().first().take(48), type = SubjectType.NOTEBOOK,
                folderId = folder, pages = listOf(NotebookPage(title = "第一页", content = content)))
            repo.importSnapshot(LibrarySnapshot(subjects = listOf(note)))
            reload()
            onSaved()
            toast("已保存到笔记本")
        }
    }

    fun createFolder(name: String) = runOperation("创建文件夹") {
        require(name.isNotBlank())
        repo.createFolder(name.trim(), state.value.folderId)
        reload()
    }

    fun renameFolder(folder: Folder, name: String) = runOperation("重命名") {
        require(name.isNotBlank())
        repo.updateFolder(folder.copy(name = name.trim()))
        reload()
    }

    fun dissolveFolder(folder: Folder) = runOperation("解散文件夹") {
        repo.deleteFolder(folder.id)
        if (state.value.folderId == folder.id) selectFolder(folder.parentId)
        reload()
    }

    fun move(id: String, folder: Boolean, to: String?) = runOperation("移动") {
        check(if (folder) repo.moveFolderToParent(id, to) else repo.moveSubjectToFolder(id, to)) { "目标不可用" }
        reload()
        toast("已移动")
    }

    fun deleteNote(id: String) = runOperation("删除笔记") {
        repo.deleteNote(id)
        reload()
        toast("已删除笔记")
    }

    fun openNote(id: String, pageId: String? = null) {
        if (state.value.dirty) {
            scope.launch { if (flush()) openNote(id, pageId) }
            return
        }
        val subject = state.value.snapshot.subjects.firstOrNull { it.id == id } ?: return
        baseline = subject
        _state.update { it.copy(editor = EditorState(subject), savedAt = 0, todoAddSignal = 0) }
        if (pageId != null) selectPage(pageId)
        if (subject.type == SubjectType.TODO) edit(true) { resetPeriod(System.currentTimeMillis()) }
    }

    fun closeEditor() {
        scope.launch {
            if (flush()) {
                baseline = null
                _state.update { it.copy(editor = null) }
            }
        }
    }

    fun togglePreview() = _state.update { st ->
        st.copy(editor = st.editor?.copy(preview = !st.editor.preview))
    }

    fun requestTodoInput() = _state.update { it.copy(todoAddSignal = it.todoAddSignal + 1) }

    fun requestQuickCaptureInput() =
        _state.update { it.copy(quickCaptureSignal = it.quickCaptureSignal + 1) }

    // ───────────────────────── 编辑 ─────────────────────────

    private fun edit(immediate: Boolean = false, change: Subject.() -> Subject) {
        val editor = state.value.editor ?: return
        val subject = editor.subject.change()
        if (subject == editor.subject) return
        _state.update { it.copy(editor = editor.copy(subject = subject), dirty = true) }
        saveJob?.cancel()
        // 防抖仅取消等待中的计时器，不打断进行中的事务。
        saveJob = scope.launch {
            if (!immediate) delay(450)
            scope.launch { saveCurrent() }
        }
    }

    private suspend fun saveCurrent(): Boolean = saveMutex.withLock {
        val before = baseline ?: return true
        val subject = state.value.editor?.subject ?: return true
        if (!state.value.dirty) return true
        try {
            if (before != subject) repo.saveEdits(before, subject)
            baseline = subject
            _state.update { st ->
                st.copy(dirty = st.editor?.subject != subject, savedAt = System.currentTimeMillis(),
                    snapshot = st.snapshot.copy(subjects = listOf(subject) + st.snapshot.subjects.filterNot { it.id == subject.id }))
            }
            true
        } catch (e: Exception) {
            toast("保存失败，请重试：" + e.message)
            false
        }
    }

    suspend fun flush(): Boolean {
        saveJob?.cancel()
        do { if (!saveCurrent()) return false } while (state.value.dirty)
        return true
    }

    suspend fun finish(): Boolean {
        operation?.join()
        return flush()
    }

    fun save() { scope.launch { if (flush()) toast("已保存") } }

    fun updateTitle(title: String) = edit { copy(title = title) }

    fun selectPage(pageId: String) {
        val editor = state.value.editor ?: return
        if (editor.pageId == pageId || editor.subject.pages.orEmpty().none { it.id == pageId }) return
        _state.update { it.copy(editor = editor.copy(pageId = pageId)) }
        edit(true) { copy(lastOpenedPageId = pageId) }
    }

    private fun changePage(change: NotebookPage.() -> NotebookPage) = edit {
        copy(pageIndexEntries = pageIndexEntries?.filterNot { it.pageId == state.value.editor?.pageId }, pages = pages.orEmpty().map {
            if (it.id == state.value.editor?.pageId) it.change().copy(updatedAt = System.currentTimeMillis(), indexedAt = 0) else it
        })
    }

    fun updatePageTitle(title: String) = changePage { copy(title = title) }
    fun updatePageContent(content: String) = changePage { copy(content = content) }
    fun updatePlan(content: String) = edit(true) { copy(studyPlan = content) }
    fun updateFragmentNote(content: String) = edit { copy(aggregatedNote = content) }

    internal fun applyPageIndex(source: NotebookPage, entry: PageIndexEntry) {
        val note = state.value.editor?.subject ?: return
        require(entry.pageId == source.id)
        check(note.pages.orEmpty().any { it == source }) { "原页面已修改，请重新建立索引" }
        edit(true) {
            copy(pageIndexEntries = pageIndexEntries.orEmpty().filterNot { it.pageId == source.id } + entry,
                pages = pages.orEmpty().map { if (it == source) it.copy(indexedAt = maxOf(it.updatedAt, entry.generatedAt)) else it })
        }
    }

    fun addPage() {
        val page = NotebookPage()
        edit(true) { copy(pages = pages.orEmpty() + page, lastOpenedPageId = page.id) }
        _state.update { it.copy(editor = it.editor?.copy(pageId = page.id, preview = false)) }
    }

    fun movePage(delta: Int) = edit(true) {
        val list = pages.orEmpty().toMutableList()
        val index = list.indexOfFirst { it.id == state.value.editor?.pageId }
        if (index >= 0 && index + delta in list.indices) list.add(index + delta, list.removeAt(index))
        copy(pages = list)
    }

    fun deletePage(pageId: String) {
        val pages = state.value.editor?.subject?.pages.orEmpty()
        if (pages.size <= 1) return toast("至少保留一页")
        val remaining = pages.filterNot { it.id == pageId }
        val next = remaining[pages.indexOfFirst { it.id == pageId }.coerceIn(remaining.indices)].id
        edit(true) { copy(pages = remaining, lastOpenedPageId = next, pageIndexEntries = pageIndexEntries?.filterNot { it.pageId == pageId }) }
        _state.update { it.copy(editor = it.editor?.copy(pageId = next)) }
    }

    fun addFragment(text: String) = edit(true) {
        if (text.isBlank()) this else copy(unmergedFragments = unmergedFragments + Fragment(content = text.trim()))
    }

    fun editFragment(id: String, text: String) = edit(true) {
        copy(unmergedFragments = unmergedFragments.map { if (it.id == id) it.copy(content = text) else it })
    }

    fun deleteFragment(id: String) = edit(true) {
        copy(fragments = fragments.filterNot { it.id == id }, unmergedFragments = unmergedFragments.filterNot { it.id == id })
    }

    fun mergeFragments(markdown: String) = edit(true) {
        copy(aggregatedNote = markdown, prevAggregatedNote = aggregatedNote,
            fragments = fragments + unmergedFragments.map { it.copy(isMerged = true) }, unmergedFragments = emptyList())
    }

    internal fun setRepeat(rule: TodoRepeat) = edit(true) { withRepeat(rule, System.currentTimeMillis()) }
    internal fun setReminder(id: String?, time: ReminderTime) = edit(true) { withReminder(id, time) }

    /** 在 UI 协程里检查提醒。编辑中的清单必须基于实时内容，避免覆盖尚未落盘的改动。 */
    internal suspend fun checkTimers(since: Long, now: Long): List<TodoAlert> {
        val alerts = mutableListOf<TodoAlert>()
        val snapshot = state.value.snapshot
        for (saved in snapshot.subjects) {
            if (saved.type != SubjectType.TODO) continue
            saveMutex.withLock {
                val st = state.value
                val current = st.editor?.subject?.takeIf { it.id == saved.id }
                if (current == null && st.snapshot.subjects.none { it === saved }) return@withLock
                val before = current ?: saved
                val after = before.advanceReminders(since, now) { alerts.add(it) }
                if (after == before) return@withLock
                if (current != null) {
                    edit(true) { after }
                } else {
                    // 打开清单时使用最新状态。事务失败则回滚快照，保留用户刚开始的编辑。
                    fun replace(from: Subject, to: Subject) = _state.update { state ->
                        state.copy(snapshot = state.snapshot.copy(subjects = state.snapshot.subjects.map {
                            if (it === from) to else it
                        }))
                    }
                    replace(before, after)
                    try {
                        repo.saveEdits(before, after)
                    } catch (error: Exception) {
                        replace(after, before)
                        if (baseline === after) {
                            baseline = before
                            _state.update { it.copy(dirty = true) }
                        }
                        throw error
                    }
                }
            }
        }
        return alerts
    }

    fun addTodo(text: String) = edit(true) {
        val order = (todoItems.maxOfOrNull { it.sortOrder } ?: -1) + 1
        if (text.isBlank()) this else copy(todoItems = todoItems + TodoItem(content = text.trim(), sortOrder = order))
    }

    fun toggleTodo(itemId: String) = edit(true) {
        copy(todoItems = todoItems.map {
            if (it.id != itemId) it else it.copy(isDone = !it.isDone, completedAt = if (it.isDone) 0 else System.currentTimeMillis())
        })
    }

    fun editTodo(itemId: String, text: String) = edit(true) {
        copy(todoItems = todoItems.map { if (it.id == itemId) it.copy(content = text.trim()) else it })
    }

    internal fun moveTodo(id: String, target: String) = edit(true) {
        val items = orderedTasks().toMutableList()
        val from = items.indexOfFirst { it.id == id }
        val to = items.indexOfFirst { it.id == target }
        if (from < 0 || to < 0 || from == to) return@edit this
        if (todoAutoSortDone && items[from].isDone != items[to].isDone) return@edit this
        items.add(to, items.removeAt(from))
        copy(todoItems = items.mapIndexed { i, item -> item.copy(sortOrder = i) })
    }

    fun toggleTodoSort() = edit(true) { copy(todoAutoSortDone = !todoAutoSortDone) }
    fun deleteTodo(itemId: String) = edit(true) { copy(todoItems = todoItems.filterNot { it.id == itemId }) }

    fun exportJson(file: File) = runOperation("导出") {
        withContext(Dispatchers.IO) { LibraryIo.writeJson(withJsonExtension(file), repo.load()) }
        toast("已导出笔记库")
    }

    fun exportNote(file: File, subject: Subject, ling: Boolean) = runOperation("导出") {
        withContext(Dispatchers.IO) {
            if (ling) LibraryIo.writeLing(file, subject) else LibraryIo.writeNoteMarkdown(file, subject)
        }
        toast("已导出 " + file.name)
    }

    fun exportMarkdown(dir: File) = runOperation("导出") {
        val count = withContext(Dispatchers.IO) { LibraryIo.writeAllMarkdown(dir, repo.load()) }
        toast("已导出 $count 篇 Markdown")
    }

    private fun pdfProgress(current: Int, total: Int) {
        _state.update { it.copy(progress = "正在处理 PDF    $current / $total") }
    }

    fun importPdf(file: File, text: Boolean) = runOperation("导入 PDF") {
        val folder = state.value.folderId
        val note = withContext(Dispatchers.IO) { NotebookPdf.read(file, folder, text, ::pdfProgress) }
        repo.importSnapshot(LibrarySnapshot(subjects = listOf(note)))
        reload()
        openNote(note.id)
        if (!text || note.pages?.firstOrNull()?.content?.startsWith("![PDF ") == true) togglePreview()
        toast("已导入 ${note.pages.orEmpty().size} 页")
    }

    fun exportPdf(file: File, note: Subject, range: IntRange) = runOperation("导出 PDF") {
        withContext(Dispatchers.IO) { NotebookPdf.write(file, note, range, ::pdfProgress) }
        toast("已导出 " + file.name)
    }

    fun importFile(file: File) = runOperation("导入") {
        val folder = state.value.folderId
        val snapshot = withContext(Dispatchers.IO) { LibraryIo.readImport(file, folder) }
        repo.importSnapshot(snapshot)
        reload()
        toast("已导入 ${snapshot.subjects.size} 篇笔记")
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
