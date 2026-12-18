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
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import com.lingji.core.model.Folder
import com.lingji.core.model.Subject
import com.lingji.desktop.data.io.LibraryIo
import com.lingji.desktop.ui.glass.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Window
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

private val kinds = listOf(SubjectType.NOTEBOOK, SubjectType.FRAGMENT, SubjectType.TODO)

@Composable
internal fun LibraryScreen(store: LibraryStore, view: LibraryView, state: LibraryStore.UiState, window: Window,
                           settings: () -> Unit, sync: () -> Unit, lingent: () -> Unit, workflows: () -> Unit) {
    val folders = state.snapshot.folders
    val folder = folders.find { it.id == state.folderId }
    val subjects = state.snapshot.subjects
    var prompt by remember { mutableStateOf<Pair<String, (String) -> Unit>?>(null) }
    var confirm by remember { mutableStateOf<Triple<String, String, () -> Unit>?>(null) }
    var target by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var pdfSource by remember { mutableStateOf<File?>(null) }
    var pdfExport by remember { mutableStateOf<Subject?>(null) }
    val search = remember { FocusRequester() }
    val root = remember { FocusRequester() }
    LaunchedEffect(Unit) { root.requestFocus() }
    val query = view.query
    val type = view.filter
    val ordering = view.ordering
    val hits by produceState(emptyList<NoteHit>(), subjects, state.folderId, type, query, ordering) {
        value = withContext(Dispatchers.Default) { findNotes(subjects, state.folderId, type, query, ordering) }
    }
    fun open(hit: NoteHit) { if (!state.busy) store.openNote(hit.subject.id, hit.pageId) }
    fun select(t: SubjectType? = null, id: String? = null) {
        view.reset(t)
        store.selectFolder(id)
    }
    fun create(kind: SubjectType) {
        view.reset(if (type == kind) kind else null)
        store.createNote(kind)
    }
    fun newFolder() {
        prompt = "" to { name ->
            view.folded -= state.folderId.orEmpty()
            store.createFolder(name)
        }
    }
    fun import() {
        val chooser = JFileChooser().apply { fileFilter = FileNameExtensionFilter("PDF、灵记、Markdown 或 JSON", "pdf", "ling", "md", "json") }
        if (chooser.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) {
            view.reset()
            if (chooser.selectedFile.extension.equals("pdf", true)) pdfSource = chooser.selectedFile
            else store.importFile(chooser.selectedFile)
        }
    }
    fun save(name: String, ext: String, action: (File) -> Unit) {
        val chooser = JFileChooser().apply { selectedFile = File(LibraryIo.safeFileName(name) + "." + ext) }
        if (chooser.showSaveDialog(window) != JFileChooser.APPROVE_OPTION) return
        val file = chooser.selectedFile.let { if (it.extension.equals(ext, true)) it else File(it.path + "." + ext) }
        if (file.exists()) confirm = Triple("覆盖文件？", file.name) { action(file) } else action(file)
    }
    fun folderOptions(f: Folder) = listOf<Pair<String, () -> Unit>>(
        "重命名" to { prompt = f.name to { store.renameFolder(f, it) } },
        "移动到…" to { target = f.id to true },
        "解散文件夹" to { confirm = Triple("解散「${f.name}」？", "笔记和子文件夹都会保留，并移到上一级。") { store.dissolveFolder(f) } }
    )
    fun options(s: Subject) = listOf<Pair<String, () -> Unit>>(
        "移动到…" to { target = s.id to false },
        "导出 PDF…" to { pdfExport = s },
        "导出 .ling" to { save(s.title, "ling") { store.exportNote(it, s, true) } },
        "导出 Markdown" to { save(s.title, "md") { store.exportNote(it, s, false) } },
        "删除笔记" to { confirm = Triple("删除「${s.title.ifBlank { "未命名" }}」？",
            "笔记及其全部内容将被删除，开启同步后删除也会同步至其他设备。") { store.deleteNote(s.id) } }
    )
    val collapsed = view.collapsed
    Row(Modifier.fillMaxSize().onPreviewKeyEvent {
        if (it.type != KeyEventType.KeyDown) false
        else when {
            it.isCtrlPressed && it.key in listOf(Key.F, Key.P) -> { search.requestFocus(); true }
            it.isCtrlPressed && it.key == Key.N -> { create(SubjectType.NOTEBOOK); true }
            it.key == Key.Escape -> { view.query = ""; root.requestFocus(); true }
            else -> false
        }
    }.focusRequester(root).focusable()) {
        if (!collapsed) {
            Column(Modifier.width(218.dp).fillMaxHeight().background(PaperDeep).padding(horizontal = 14.dp)) {
                Row(Modifier.fillMaxWidth().height(80.dp).padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Brand()
                    Spacer(Modifier.width(11.dp))
                    Text("灵记", color = Ink, fontWeight = FontWeight.Bold, fontSize = 22.sp)
                    Spacer(Modifier.weight(1f))
                    DeskButton("", Mark.Panel, title = "收起侧栏") { view.collapsed = true }
                }
                val counts = remember(subjects) { subjects.groupingBy { it.type }.eachCount() }
                NavRow("全部笔记", Mark.Library, folder == null && type == null, subjects.size) { select() }
                for (kind in kinds) NavRow(kind.label, kind.mark, folder == null && kind == type, counts[kind] ?: 0) { select(kind) }
                HorizontalDivider(Modifier.padding(vertical = 13.dp, horizontal = 10.dp), color = Outline)
                NavRow("Lingent 助手", Mark.Spark, onClick = lingent)
                NavRow("工作流", Mark.Flow, onClick = workflows)
                Spacer(Modifier.height(18.dp))
                Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("文件夹", color = InkSoft, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.weight(1f))
                    DeskButton("", Mark.Plus, title = if (folder == null) "创建文件夹" else "创建子文件夹", onClick = ::newFolder)
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    if (folders.isEmpty()) Text("新建文件夹", Modifier.action(::newFolder).padding(12.dp), color = InkSoft, fontSize = 13.sp)
                    for ((f, depth, children) in remember(folders, view.folded) { folderRows(folders, view.folded) }) {
                        val selected = folder == f
                        val color = if (selected) Accent else InkSoft
                        Row(Modifier.fillMaxWidth().height(38.dp).clip(RoundedCornerShape(9.dp))
                            .background(if (selected) AccentSoft else Color.Transparent).action { select(id = f.id) }
                            .padding(start = (depth.coerceAtMost(4) * 13 + 5).dp), verticalAlignment = Alignment.CenterVertically) {
                            if (children) Box(Modifier.action {
                                view.folded = if (f.id in view.folded) view.folded - f.id else view.folded + f.id
                            }.padding(vertical = 8.dp)) { Glyph(if (f.id in view.folded) Mark.Next else Mark.Down, color, 14) }
                            else Spacer(Modifier.width(7.dp))
                            Glyph(Mark.Folder, color, 17)
                            Text(f.name, Modifier.weight(1f).padding(start = 8.dp), color = if (selected) Accent else Ink,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                            Options(items = folderOptions(f))
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 10.dp, horizontal = 10.dp), color = Outline)
                NavRow("云同步", Mark.Sync, onClick = sync)
                NavRow("设置", Mark.Settings, onClick = settings)
                Spacer(Modifier.height(14.dp))
            }
            VerticalDivider(color = Outline)
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
            val glass = rememberGlassBackdrop(GlassQuality.MEDIUM.captureEvery)
            val compact = maxWidth < 760.dp
            Column(Modifier.fillMaxSize().then(glass.modifier).background(Paper).padding(horizontal = if (compact) 20.dp else 34.dp)) {
                Row(Modifier.fillMaxWidth().height(80.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (collapsed) DeskButton("", Mark.Panel, title = "展开侧栏") { view.collapsed = false }
                    Row(Modifier.width(if (compact) 260.dp else 365.dp).height(40.dp)
                        .background(CardWhite, RoundedCornerShape(11.dp)).border(1.dp, Outline, RoundedCornerShape(11.dp)).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        Glyph(Mark.Search)
                        BasicTextField(query, { view.query = it }, Modifier.weight(1f).focusRequester(search).onPreviewKeyEvent {
                            if (it.type == KeyEventType.KeyDown && it.key == Key.Enter) { hits.firstOrNull()?.let(::open); true } else false
                        }, singleLine = true, textStyle = TextStyle(color = Ink, fontSize = 14.sp), cursorBrush = SolidColor(Accent),
                            decorationBox = { inner ->
                                Box { if (query.isEmpty()) Text("搜索标题和内容", fontSize = 13.sp, color = InkSoft, maxLines = 1); inner() }
                            })
                        if (query.isNotEmpty()) DeskButton("", Mark.Close, title = "清除搜索") { view.query = "" }
                        else Text("Ctrl F", Modifier.background(PaperDeep, RoundedCornerShape(5.dp)).padding(horizontal = 6.dp, vertical = 2.dp), color = InkSoft, fontSize = 11.sp)
                    }
                    Spacer(Modifier.weight(.2f))
                    Options(Mark.Files, "导入导出", "导入导出", items = listOf(
                        "导入 PDF 或笔记…" to ::import,
                        "导出笔记库 JSON…" to { save("灵记笔记库", "json", store::exportJson) },
                        "批量导出 Markdown…" to {
                            val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
                            if (chooser.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) store.exportMarkdown(chooser.selectedFile)
                        }))
                    Options(Mark.Plus, "新建", "新建", true, kinds.map { "新建" + it.label to { create(it) } } +
                        ((if (folder == null) "新建文件夹" else "新建子文件夹") to ::newFolder))
                }
                Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(folder?.name ?: type?.label ?: "全部笔记", Modifier.widthIn(max = if (compact) 200.dp else 420.dp), fontSize = 26.sp, color = Ink,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(hits.size.toString(), Modifier.padding(start = 10.dp).background(PaperDeep, RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp), color = InkSoft, fontSize = 13.sp)
                    Spacer(Modifier.weight(.1f))
                    Options(Mark.Sort, "排序", ordering.label, items = Ordering.entries.map { it.label to { view.ordering = it } })
                    VerticalDivider(Modifier.height(18.dp).padding(horizontal = 8.dp), color = Outline)
                    DeskButton("", Mark.Grid, selected = !view.list, title = "网格视图") { view.list = false }
                    DeskButton("", Mark.List, selected = view.list, title = "列表视图") { view.list = true }
                }
                when {
                    state.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    hits.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth().padding(bottom = 92.dp), Alignment.Center) {
                        if (query.isNotBlank()) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Glyph(Mark.Search, InkSoft, 32)
                            Text("当前范围内没有匹配的笔记", Modifier.padding(15.dp), color = InkSoft)
                            DeskButton("清除搜索", selected = true) { view.query = "" }
                        } else Welcome(type, folder, ::create, ::import)
                    }
                    else -> key(folder?.id, type, query, ordering, view.list) {
                        val grid = rememberLazyGridState()
                        val names = remember(folders) { folders.associate { it.id to it.name } }
                        Box(Modifier.weight(1f)) {
                            LazyVerticalGrid(if (view.list) GridCells.Fixed(1) else GridCells.Adaptive(265.dp), state = grid,
                                contentPadding = PaddingValues(bottom = 108.dp),
                                horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(if (view.list) 7.dp else 16.dp)) {
                                items(hits, key = { it.subject.id }) { hit ->
                                    NoteCard(hit, view.list, names[hit.subject.folderId], options(hit.subject)) { open(hit) }
                                }
                            }
                            VerticalScrollbar(rememberScrollbarAdapter(grid), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                        }
                    }
                }
            }
            val scene = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
            val bar = with(LocalDensity.current) {
                val width = minOf(620.dp, maxWidth - 58.dp).toPx()
                val left = (scene.width - width) / 2
                Rect(left, scene.height - 84.dp.toPx(), left + width, scene.height - 22.dp.toPx())
            }
            GlassInputCapsule(view.quick, { view.quick = it }, { text ->
                store.quickCapture(text) { view.quick = ""; view.reset() }
            }, window, glass.image.value, scene, bar, placeholder = "记下此刻的想法，按 Enter 保存为笔记", openSignal = state.quickCaptureSignal)
        }
    }
    pdfSource?.let { file ->
        AlertDialog(onDismissRequest = { pdfSource = null }, containerColor = CardWhite, title = { Text("导入 PDF") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(file.name, color = Ink, fontWeight = FontWeight.Medium)
                Text("每页生成一个笔记页面。保留原貌适合图表、公式和扫描件。提取文字后可以直接编辑和搜索，未提取出文字的页会保存为图片。", color = InkSoft)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DeskButton("保留原貌", Mark.Photo, primary = true) { pdfSource = null; store.importPdf(file, false) }
                    DeskButton("提取文字", Mark.Edit, selected = true) { pdfSource = null; store.importPdf(file, true) }
                }
            } }, confirmButton = { TextButton({ pdfSource = null }) { Text("取消") } })
    }
    pdfExport?.let { note ->
        val total = if (note.type == SubjectType.NOTEBOOK) note.pages.orEmpty().size else 1
        var start by remember { mutableStateOf("1") }
        var end by remember { mutableStateOf(total.toString()) }
        val first = start.toIntOrNull() ?: 0
        val last = end.toIntOrNull() ?: 0
        val valid = first in 1..total && last in first..total
        AlertDialog(onDismissRequest = { pdfExport = null }, title = { Text("导出 PDF") }, containerColor = CardWhite,
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(note.title.ifBlank { "未命名" }, color = Ink, fontWeight = FontWeight.Medium)
                if (total > 1) {
                    Text("选择笔记页范围，共 $total 页", color = InkSoft)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(start, { start = it.filter(Char::isDigit) }, Modifier.weight(1f), singleLine = true, label = { Text("起始页") })
                        OutlinedTextField(end, { end = it.filter(Char::isDigit) }, Modifier.weight(1f), singleLine = true, label = { Text("结束页") })
                    }
                }
                if (!valid) Text(if (total == 0) "笔记本中还没有页面" else "请检查页码范围", color = MaterialTheme.colorScheme.error)
            } }, dismissButton = { TextButton({ pdfExport = null }) { Text("取消") } },
            confirmButton = { Button(enabled = valid, onClick = {
                pdfExport = null
                save(note.title, "pdf") { store.exportPdf(it, note, first..last) }
            }) { Text("选择保存位置") } })
    }
    state.progress?.let { message ->
        AlertDialog(onDismissRequest = {}, containerColor = CardWhite, title = { Text(message) },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) }, confirmButton = {})
    }
    prompt?.let { (name, action) -> TextPrompt(if (name.isNotEmpty()) "重命名文件夹" else if (folder == null) "新建文件夹" else "新建子文件夹",
        name, { prompt = null }, save = action) }
    confirm?.let { (title, message, action) -> Confirm(title, message, "确定", { confirm = null }, action) }
    target?.let { (id, isFolder) ->
        fun move(to: String?) { store.move(id, isFolder, to); target = null }
        AlertDialog(onDismissRequest = { target = null }, title = { Text("移动到") }, containerColor = CardWhite,
            text = { Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                NavRow("根目录", Mark.Library) { move(null) }
                folderRows(folders, exclude = id.takeIf { isFolder }).forEach { row ->
                    Box(Modifier.padding(start = (row.depth.coerceAtMost(10) * 14).dp)) {
                        NavRow(row.folder.name, Mark.Folder) { move(row.folder.id) }
                    }
                }
            } }, confirmButton = { TextButton(onClick = { target = null }) { Text("取消") } })
    }
}

@Composable
internal fun Brand() {
    Box(Modifier.size(36.dp).background(Accent, RoundedCornerShape(11.dp)), Alignment.Center) {
        Glyph(Mark.Book, Color.White, 24)
    }
}

@Composable
private fun NavRow(name: String, icon: Mark, selected: Boolean = false, count: Int? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(41.dp).clip(RoundedCornerShape(10.dp))
        .background(if (selected) Color(0xFFD9EAE2) else Color.Transparent).action(onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, if (selected || icon == Mark.Spark) Accent else InkSoft, 19)
        Text(name, Modifier.weight(1f).padding(start = 12.dp), color = if (selected) Accent else Ink,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, fontSize = 14.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (count != null) Text("$count", fontSize = 12.sp, color = if (selected) Accent else InkSoft)
    }
}

@Composable
private fun Welcome(type: SubjectType?, folder: Folder?, create: (SubjectType) -> Unit, onImport: () -> Unit) {
    Column(Modifier.widthIn(max = 640.dp).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        Hills(Modifier.size(240.dp, 98.dp).clip(RoundedCornerShape(55.dp)))
        Text(when {
            folder != null -> "这个文件夹还没有笔记"
            type != null -> "创建第一个" + type.label
            else -> "从这里开始记录"
        }, Modifier.padding(top = 18.dp, bottom = 8.dp), fontSize = 23.sp, fontWeight = FontWeight.SemiBold, color = Ink)
        Text("内容保存在本机，随时可以开启云同步", fontSize = 13.sp, color = InkSoft)
        Row(Modifier.fillMaxWidth().padding(top = 26.dp, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(13.dp)) {
            for (kind in kinds) Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(CardWhite)
                .border(1.dp, Outline, RoundedCornerShape(16.dp)).action { create(kind) }.padding(17.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TileIcon(kind, 38)
                    Spacer(Modifier.weight(1f))
                    Glyph(Mark.Plus, InkSoft, 16)
                }
                Text("新建" + kind.label, Modifier.padding(top = 13.dp, bottom = 4.dp), color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(when (kind) {
                    SubjectType.NOTEBOOK -> "分页面写长笔记"
                    SubjectType.FRAGMENT -> "收集灵感，集中整理"
                    SubjectType.TODO -> "列出任务，跟进进度"
                }, color = InkSoft, fontSize = 12.sp)
            }
        }
        DeskButton("导入已有笔记", Mark.Files, onClick = onImport)
    }
}

@Composable
private fun NoteCard(hit: NoteHit, list: Boolean, folder: String?, options: List<Pair<String, () -> Unit>>, open: () -> Unit) {
    val note = hit.subject
    val shape = RoundedCornerShape(if (list) 11.dp else 16.dp)
    val date = remember(note.createdAt) { SimpleDateFormat("yyyy.MM.dd").format(Date(note.createdAt)) }
    val summary = remember(hit) { hit.excerpt ?: note.summary() }
    val meta = when (note.type) {
        SubjectType.NOTEBOOK -> "${note.pages.orEmpty().size} 页"
        SubjectType.FRAGMENT -> "${note.fragments.size + note.unmergedFragments.size} 条"
        SubjectType.TODO -> "${note.todoItems.count { it.isDone }}/${note.todoItems.size} 完成"
    }
    Column(Modifier.fillMaxWidth().height(if (list) 80.dp else 196.dp).clip(shape).background(CardWhite)
        .border(1.dp, Outline, shape).action(open).padding(horizontal = 18.dp, vertical = if (list) 10.dp else 16.dp)) {
        Row(Modifier.fillMaxWidth().then(if (list) Modifier.fillMaxHeight() else Modifier), verticalAlignment = Alignment.CenterVertically) {
            TileIcon(note.type)
            Spacer(Modifier.width(10.dp))
            if (list) {
                Column(Modifier.weight(1f).padding(end = 14.dp)) {
                    Text(note.title.ifBlank { "未命名" }, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(summary, color = InkSoft, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text("$meta    $date", color = InkSoft, fontSize = 12.sp)
            } else {
                Text(note.type.label, color = note.type.tint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.weight(1f))
            }
            Options(items = options)
        }
        if (!list) {
            Text(note.title.ifBlank { "未命名" }, Modifier.padding(top = 13.dp, bottom = 5.dp), fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, fontSize = 13.sp, lineHeight = 21.sp, color = InkSoft, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.weight(1f))
            if (note.type == SubjectType.TODO && note.todoItems.isNotEmpty()) {
                LinearProgressIndicator(progress = { note.todoItems.count { it.isDone }.toFloat() / note.todoItems.size },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 9.dp).height(3.dp), color = note.type.tint, trackColor = PaperDeep)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(meta, color = InkSoft, fontSize = 11.sp)
                if (folder != null) {
                    Spacer(Modifier.width(12.dp))
                    Glyph(Mark.Folder, InkSoft, 13)
                }
                Text(folder.orEmpty(), Modifier.weight(1f).padding(horizontal = 5.dp), color = InkSoft, fontSize = 11.sp,
                    overflow = TextOverflow.Ellipsis, maxLines = 1)
                Text(date, color = InkSoft, fontSize = 11.sp)
            }
        }
    }
}
