package com.lingji.desktop.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.core.model.SubjectType
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import com.lingji.core.model.Subject
import com.lingji.core.model.TodoItem
import com.lingji.desktop.markdown.MarkdownView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Window
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

internal fun Subject.withSources(): String = buildString {
    append(aggregatedNote.trimEnd())
    unmergedFragments.forEachIndexed { i, f ->
        if (isNotEmpty()) append("\n\n")
        append(f.content).append(" 【#").append(fragments.size + i + 1).append("】")
    }
}

@Composable
internal fun EditorScreen(store: LibraryStore, ai: AiController, aiState: AiController.UiState,
                          state: LibraryStore.UiState, editor: LibraryStore.EditorState, window: Window) {
    val note = editor.subject
    val notebook = note.type == SubjectType.NOTEBOOK
    val todo = note.type == SubjectType.TODO
    val page = note.pages.orEmpty().find { it.id == editor.pageId }
    val markdown = LibraryStore.editorMarkdown(editor)
    var plan by remember(note.id) { mutableStateOf(false) }
    if (plan) StudyPlanDialog(note, ai, store) { plan = false }
    var search by remember(note.id) { mutableStateOf(false) }
    if (search && notebook) IndexDialog(note, store, ai) { search = false }
    var split by remember(note.id) { mutableStateOf(false) }
    var focus by remember(note.id) { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    val panel = aiState.panel
    val showAi = panel != AiController.Panel.NONE && !todo
    var fragmentDraft by remember(note.id) { mutableStateOf("") }
    val title = remember(note.id) { FocusRequester() }
    val root = remember { FocusRequester() }
    LaunchedEffect(note.id) { if (note.title.isBlank()) title.requestFocus() else root.requestFocus() }
    fun back() {
        if (fragmentDraft.isNotBlank()) { store.addFragment(fragmentDraft); fragmentDraft = "" }
        ai.leavePage()
        store.closeEditor()
    }
    fun mode(preview: Boolean, dual: Boolean = false) {
        if (preview != editor.preview) store.togglePreview()
        split = dual
        ai.closePanel()
    }
    fun panel(which: AiController.Panel) {
        split = false
        if (which == panel) ai.closePanel() else ai.openPanel(which)
    }
    Column(Modifier.fillMaxSize().background(CardWhite).onPreviewKeyEvent {
        if (it.type != KeyEventType.KeyDown) false else when {
            it.isCtrlPressed && it.key == Key.L && !notebook && !todo -> { plan = true; true }
            it.isCtrlPressed && it.key == Key.F && notebook -> { search = true; true }
            it.isCtrlPressed && it.key == Key.S -> { store.save(); true }
            it.isCtrlPressed && it.key == Key.N && notebook -> { ai.leavePage(); store.addPage(); true }
            it.key == Key.F11 -> { focus = !focus; true }
            it.key == Key.Escape -> { if (showAi) ai.closePanel() else if (focus) focus = false else back(); true }
            else -> false
        }
    }.focusRequester(root).focusable()) {
        if (!focus) {
            Row(Modifier.fillMaxWidth().height(66.dp).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                DeskButton("笔记库", Mark.Back, onClick = ::back)
                VerticalDivider(Modifier.height(18.dp).padding(horizontal = 10.dp), color = Outline)
                Glyph(note.type.mark, note.type.tint)
                Text(note.type.label, Modifier.padding(start = 7.dp), fontSize = 13.sp, color = note.type.tint)
                Spacer(Modifier.weight(1f))
                if (!todo) {
                    if (notebook) DeskButton("搜索本书", Mark.Search) { search = true }
                    else DeskButton("学习计划", Mark.Todo) { plan = true }
                    DeskButton("编辑", selected = !editor.preview && !split) { mode(false) }
                    DeskButton("双栏", selected = split) { mode(false, true) }
                    DeskButton("预览", selected = editor.preview) { mode(true) }
                    VerticalDivider(Modifier.height(18.dp).padding(horizontal = 12.dp), color = Outline)
                    DeskButton("问答", Mark.Spark, selected = panel == AiController.Panel.CHAT) { panel(AiController.Panel.CHAT) }
                    DeskButton("AI 整理", selected = panel == AiController.Panel.ORGANIZE) { panel(AiController.Panel.ORGANIZE) }
                }
                DeskButton("专注", Mark.Panel) { focus = true }
            }
            HorizontalDivider(color = Outline)
        }
        Row(Modifier.weight(1f)) {
            if (!focus && !todo && !showAi && !split) {
                Column(Modifier.width(if (notebook) 222.dp else 298.dp).fillMaxHeight().background(Paper).padding(14.dp)) {
                    if (notebook) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("页面  " + note.pages.orEmpty().size, Modifier.weight(1f).padding(start = 9.dp),
                                color = InkSoft, fontSize = 13.sp)
                            DeskButton("新页", Mark.Plus) { ai.leavePage(); store.addPage() }
                        }
                        Spacer(Modifier.height(9.dp))
                        val pageList = rememberLazyListState()
                        LaunchedEffect(page?.id) {
                            val index = note.pages.orEmpty().indexOfFirst { it.id == page?.id }
                            if (index >= 0 && pageList.layoutInfo.visibleItemsInfo.none { it.index == index })
                                pageList.scrollToItem(index)
                        }
                        LazyColumn(state = pageList, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            items(note.pages.orEmpty(), key = { it.id }) { item ->
                                val selected = page?.id == item.id
                                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp))
                                    .background(if (selected) AccentSoft else Color.Transparent).action {
                                        if (!selected) { ai.leavePage(); store.selectPage(item.id) }
                                    }.padding(13.dp)) {
                                    Text(item.title.ifBlank { "未命名页" }, color = if (selected) Accent else Ink, fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(remember(item.content) { item.content.take(100).substringBefore("data:image/").replace("\n", " ").ifBlank { "空白页面" } },
                                        Modifier.padding(top = 4.dp), color = InkSoft, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    } else FragmentList(note, store, fragmentDraft, { fragmentDraft = it }) { confirm = it }
                }
                VerticalDivider(color = Outline)
            }
            Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = if (focus) 60.dp else 30.dp).padding(top = 24.dp)) {
                InlineTitle(note.title, store::updateTitle, "未命名" + note.type.label, Modifier.fillMaxWidth().focusRequester(title), 27)
                Spacer(Modifier.height(14.dp))
                when {
                    todo -> Todos(note, store, state.todoAddSignal, window)
                    notebook && page == null -> DeskButton("添加第一页", Mark.Plus, primary = true) { store.addPage() }
                    else -> key(note.id, page?.id) {
                        if (page != null) Row(verticalAlignment = Alignment.CenterVertically) {
                            InlineTitle(page.title, store::updatePageTitle, "页面标题", Modifier.weight(1f), 17)
                            val pages = note.pages.orEmpty()
                            val index = pages.indexOf(page)
                            Options(title = "页面操作", items = buildList {
                                add("新建页面" to { ai.leavePage(); store.addPage() })
                                if (index > 0) add("上移一页" to { store.movePage(-1) })
                                if (index < pages.lastIndex) add("下移一页" to { store.movePage(1) })
                                if (pages.size > 1) add("删除本页" to {
                                    confirm = "删除当前页及全部正文？" to { ai.leavePage(); store.deletePage(page.id) }
                                })
                            })
                        }
                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider(color = Outline)
                        Row(Modifier.weight(1f).fillMaxWidth()) {
                            if (!editor.preview) Box(Modifier.weight(1f).fillMaxHeight()) {
                                MarkdownSource(markdown, if (notebook) store::updatePageContent else store::updateFragmentNote,
                                    window, store::toast)
                            }
                            if (split) VerticalDivider(Modifier.padding(horizontal = 18.dp), color = Outline)
                            if (editor.preview || split) Box(Modifier.weight(1f).fillMaxHeight().padding(top = 17.dp)) {
                                if (markdown.isBlank()) Text("还没有正文", color = InkSoft, fontSize = 14.sp)
                                else SelectionContainer { MarkdownView(markdown, Modifier.fillMaxSize()) }
                            }
                        }
                    }
                }
            }
            if (showAi) {
                val input = if (notebook) markdown else note.withSources()
                var original by remember(note.id, page?.id) { mutableStateOf<String?>(null) }
                VerticalDivider(color = Outline)
                Box(Modifier.fillMaxWidth(.40f).fillMaxHeight().background(Paper).padding(17.dp)) {
                    if (panel == AiController.Panel.CHAT)
                        AiChatPanel(ai, aiState, window, input, note.title, Modifier.fillMaxSize(), ai::closePanel)
                    else AiOrganizePanel(ai, aiState, note.title, Modifier.fillMaxSize(), onStart = {
                        if (input.isBlank()) store.toast("请先写下内容或添加碎片")
                        else if (!aiState.running) { original = input; ai.organize(input, note.title, !notebook) }
                    }, onApply = {
                        if (original != input) store.toast("原文已有修改，请重新整理")
                        else confirm = "用整理结果替换正文？" to {
                            val result = restorePictures(input, aiState.streamOutput)
                            if (notebook) store.updatePageContent(result) else store.mergeFragments(result)
                            mode(true)
                        }
                    }, onClose = ai::closePanel)
                }
            }
        }
        HorizontalDivider(color = Outline)
        Row(Modifier.fillMaxWidth().height(42.dp).background(Paper).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            if (focus) DeskButton("退出专注  F11", Mark.Back) { focus = false }
            else Text(if (todo) "${note.todoItems.size} 项任务" else "Markdown    ·    ${markdown.length} 字符",
                color = InkSoft, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            DeskButton(if (state.dirty) "未保存  Ctrl S" else "已保存到本机", if (state.dirty) Mark.Save else Mark.Done, onClick = store::save)
        }
    }
    confirm?.let { (message, action) -> Confirm(message, "操作会同步到已连接的设备。", "确定", { confirm = null }, action) }
}

@Composable
private fun InlineTitle(value: String, change: (String) -> Unit, hint: String, modifier: Modifier, size: Int) {
    val style = TextStyle(color = Ink, fontWeight = FontWeight.SemiBold, fontSize = size.sp)
    BasicTextField(value, change, modifier, singleLine = true, textStyle = style, cursorBrush = SolidColor(Accent),
        decorationBox = { inner -> Box { if (value.isEmpty()) Text(hint, style = style, color = InkSoft); inner() } })
}

@Composable
private fun MarkdownSource(markdown: String, update: (String) -> Unit, window: Window, report: (String) -> Unit) {
    var field by remember { mutableStateOf(TextFieldValue(markdown)) }
    // 碎片追加和整理结果也会从输入框外部更新正文。
    LaunchedEffect(markdown) {
        if (field.text != markdown) field = TextFieldValue(markdown, TextRange(markdown.length))
    }
    val focus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    fun insert(left: String, right: String = "", hint: String = "") {
        val range = field.selection
        val selected = field.text.substring(range.min, range.max).ifEmpty { hint }
        val start = range.min + left.length
        val text = field.text.replaceRange(range.min, range.max, left + selected + right)
        field = TextFieldValue(text, TextRange(start, start + selected.length))
        update(text)
        focus.requestFocus()
    }
    fun addImage(read: () -> String) {
        scope.launch {
            try {
                val data = withContext(Dispatchers.IO) { read() }
                field = field.copy(selection = TextRange(field.selection.min))
                insert("\n\n![图片]($data)\n\n")
            } catch (e: Exception) { report(e.message ?: "图片读取失败") }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            DeskButton("H2") { insert("## ", hint = "标题") }
            DeskButton("加粗") { insert("**", "**", "粗体") }
            DeskButton("斜体") { insert("*", "*", "斜体") }
            DeskButton("引用") { insert("> ", hint = "引用") }
            DeskButton("列表", Mark.List) { insert("- ", hint = "列表项") }
            DeskButton("代码") { insert("`", "`", "代码") }
            DeskButton("图片", Mark.Photo) {
                val chooser = JFileChooser().apply { fileFilter = FileNameExtensionFilter("图片", "png", "jpg", "jpeg") }
                if (chooser.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) addImage { ChatImages.fromFile(chooser.selectedFile) }
            }
        }
        val scroll = rememberScrollState()
        Box(Modifier.fillMaxSize().padding(bottom = 12.dp)) {
            BasicTextField(field, {
                if (field.text != it.text) update(it.text)
                field = it
            }, Modifier.fillMaxSize().padding(end = 10.dp).verticalScroll(scroll).focusRequester(focus).onPreviewKeyEvent {
                if (it.type != KeyEventType.KeyDown || !it.isCtrlPressed) false else when {
                    it.key == Key.B -> { insert("**", "**", "粗体"); true }
                    it.key == Key.V && runCatching { Toolkit.getDefaultToolkit().systemClipboard.isDataFlavorAvailable(DataFlavor.imageFlavor) }.getOrDefault(false) -> {
                        addImage(ChatImages::fromClipboard); true
                    }
                    else -> false
                }
            }, visualTransformation = ImageSourceDisplay, textStyle = TextStyle(color = Ink, fontSize = 16.sp, lineHeight = 28.sp), cursorBrush = SolidColor(Accent),
                decorationBox = { inner ->
                    Box { if (field.text.isEmpty()) Text("开始书写，支持 Markdown…", color = InkSoft, fontSize = 15.sp); inner() }
                })
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
}

@Composable
private fun FragmentList(note: Subject, store: LibraryStore, draft: String, change: (String) -> Unit, confirm: (Pair<String, () -> Unit>) -> Unit) {
    fun add() { store.addFragment(draft); change("") }
    Text("碎片箱", Modifier.padding(6.dp), color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    OutlinedTextField(draft, change, Modifier.fillMaxWidth().onPreviewKeyEvent {
        if (it.key == Key.Enter && it.isCtrlPressed && it.type == KeyEventType.KeyDown) { add(); true } else false
    }, placeholder = { Text("记下一个想法…", fontSize = 14.sp) }, minLines = 2, maxLines = 5,
        shape = RoundedCornerShape(12.dp), textStyle = TextStyle(fontSize = 14.sp, color = Ink))
    Row(Modifier.fillMaxWidth().padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Ctrl + Enter", color = InkSoft, fontSize = 12.sp, modifier = Modifier.weight(1f))
        DeskButton("添加", Mark.Plus, primary = true, onClick = ::add)
    }
    if (note.unmergedFragments.isNotEmpty()) {
        DeskButton("追加到正文  ·  ${note.unmergedFragments.size} 条", Mark.Book, selected = true) {
            store.mergeFragments(note.withSources())
        }
    }
    Spacer(Modifier.height(8.dp))
    var editing by remember { mutableStateOf<com.lingji.core.model.Fragment?>(null) }
    editing?.let { item ->
        TextPrompt("编辑碎片", item.content, { editing = null }, multiline = true) { store.editFragment(item.id, it) }
    }
    val all = note.fragments + note.unmergedFragments
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(all.withIndex().toList().asReversed(), key = { it.value.id }) { (index, fragment) ->
            Column(Modifier.fillMaxWidth().background(CardWhite, RoundedCornerShape(12.dp))
                .border(1.dp, Outline, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("#${index + 1}    " + if (fragment.isMerged) "已整理" else "待整理",
                        color = if (fragment.isMerged) InkSoft else Accent, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    if (!fragment.isMerged) DeskButton("", Mark.Edit, title = "编辑碎片") { editing = fragment }
                    if (!fragment.isMerged) DeskButton("", Mark.Delete, title = "删除碎片") {
                        confirm("删除这条碎片？" to { store.deleteFragment(fragment.id) })
                    }
                }
                SelectionContainer { Text(fragment.content, color = Ink, fontSize = 14.sp, lineHeight = 22.sp) }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

@Composable
private fun Todos(note: Subject, store: LibraryStore, signal: Int, window: Window) {
    var draft by remember(note.id) { mutableStateOf("") }
    var editing by remember { mutableStateOf<TodoItem?>(null) }
    var deleting by remember { mutableStateOf<TodoItem?>(null) }
    val tasks = note.todoItems
    val done = tasks.count { it.isDone }
    fun add(text: String) { store.addTodo(text); draft = "" }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("已完成  $done / ${tasks.size}", color = InkSoft, fontSize = 13.sp, modifier = Modifier.weight(1f))
            ScheduleControls(note, store)
            DeskButton("已完成置底", Mark.Sort, selected = note.todoAutoSortDone, onClick = store::toggleTodoSort)
        }
        LinearProgressIndicator(progress = { done.toFloat() / tasks.size.coerceAtLeast(1) },
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp), trackColor = PaperDeep)
        Row(verticalAlignment = Alignment.CenterVertically) {
            NativeImeTextField(draft, { draft = it }, Modifier.weight(1f), window, placeholder = "添加待办，按 Enter 提交",
                openSignal = signal, onSubmit = ::add)
            Spacer(Modifier.width(10.dp))
            DeskButton("添加", Mark.Plus, primary = true) { add(draft) }
        }
        Spacer(Modifier.height(16.dp))
        key(note.id) { TodoRows(note, store, { editing = it }, { deleting = it }) }
    }
    editing?.let { item -> TextPrompt("编辑待办", item.content, { editing = null }) { store.editTodo(item.id, it) } }
    deleting?.let { item -> Confirm("删除待办？", item.content, "删除", { deleting = null }) { store.deleteTodo(item.id) } }
}
