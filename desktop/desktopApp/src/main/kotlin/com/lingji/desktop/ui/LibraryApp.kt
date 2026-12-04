package com.lingji.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.collectAsState
import com.lingji.core.model.Subject
import com.lingji.core.model.SubjectType
import com.lingji.core.model.TodoItem
import com.lingji.desktop.markdown.MarkdownView
import com.lingji.desktop.ui.glass.GlassInputCapsule
import com.lingji.desktop.ui.glass.GlassQuality
import com.lingji.desktop.ui.glass.modifier
import com.lingji.desktop.ui.glass.rememberGlassBackdrop
import java.awt.Window
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

/**
 * M2 应用骨架：首页列表 ↔ 笔记编辑器 / 待办列表。
 * 所有输入统一走 [NativeImeTextField]（M1 组件），预览走 MarkdownView（A 路线 + WebView 兜底）。
 */
@Composable
fun LibraryApp(
    store: LibraryStore,
    ai: AiController,
    sync: SyncController,
    lingent: LingentController,
    workflows: WorkflowController,
    extras: com.lingji.desktop.data.agent.DesktopAgentExtras,
    ownerWindow: Window,
    automationUiDir: File?,
    automationCheckDir: File?,
    automationAiDir: File?,
    automationAiCheckDir: File?,
    automationSyncDir: File?,
    automationSyncCheckDir: File?,
    automationGlassDir: File?,
    automationGlassCheckDir: File?,
    automationApiKeyEnvDir: File? = null,
    automationApiKeyEnvPhase: Int = 1,
    automationMimoVerifyDir: File? = null,
    automationMimoCheckDir: File? = null,
    automationLingentDir: File? = null,
    automationLingentCheck: Boolean = false,
    automationWorkflowDir: File? = null,
    automationWorkflowCheck: Boolean = false,
    automationSettingsDir: File? = null,
    automationSettingsCheck: Boolean = false,
    onExit: () -> Unit,
) {
    val state by store.state.collectAsState()
    val aiState by ai.state.collectAsState()
    val syncState by sync.state.collectAsState()
    val lingentState by lingent.state.collectAsState()
    val workflowState by workflows.state.collectAsState()
    val scope = rememberCoroutineScope()
    var extrasTab by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        when {
            automationSettingsDir != null -> {
                try { runSettingsVerification(ai, sync, ownerWindow, automationSettingsDir, automationSettingsCheck) }
                finally { onExit() }
            }
            automationWorkflowDir != null -> {
                try {
                    runWorkflowVerification(workflows, ai, ownerWindow, automationWorkflowDir, automationWorkflowCheck)
                } finally { onExit() }
            }
            automationLingentDir != null -> {
                try {
                    runLingentVerification(lingent, ai, ownerWindow, automationLingentDir, automationLingentCheck)
                } finally { onExit() }
            }

            automationUiDir != null -> {
                runM2UiAutomation(store, ownerWindow, automationUiDir)
                onExit()
            }

            automationCheckDir != null -> {
                runM2Check(store, ownerWindow, automationCheckDir)
                onExit()
            }

            automationAiDir != null -> {
                runM3AiAutomation(store, ai, ownerWindow, automationAiDir)
                onExit()
            }

            automationAiCheckDir != null -> {
                runM3AiCheck(store, ai, ownerWindow, automationAiCheckDir)
                onExit()
            }

            automationSyncDir != null -> {
                runM4SyncAutomation(store, sync, ownerWindow, automationSyncDir)
                onExit()
            }

            automationSyncCheckDir != null -> {
                runM4SyncCheck(store, sync, ownerWindow, automationSyncCheckDir)
                onExit()
            }

            automationGlassDir != null -> {
                runM5GlassAutomation(store, ownerWindow, automationGlassDir)
                onExit()
            }

            automationGlassCheckDir != null -> {
                runM5GlassCheck(store, ownerWindow, automationGlassCheckDir)
                onExit()
            }

            automationApiKeyEnvDir != null -> {
                runApiKeyEnvAutomation(store, ai, ownerWindow, automationApiKeyEnvDir, automationApiKeyEnvPhase)
                onExit()
            }

            automationMimoVerifyDir != null -> {
                runMimoVerify(ai, ownerWindow, automationMimoVerifyDir)
                onExit()
            }

            automationMimoCheckDir != null -> {
                runMimoCheck(ai, ownerWindow, automationMimoCheckDir)
                onExit()
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Paper)) {
        val editor = state.editor
        when {
            syncState.open -> SyncScreen(sync, syncState, ownerWindow) { sync.closeSettings() }
            extrasTab != null -> AgentExtrasScreen(extras, ownerWindow, extrasTab!!) { extrasTab = null }
            aiState.settingsOpen -> SettingsScreen(ai, aiState, syncState, ownerWindow,
                onSync = sync::openSettings, onMemory = { extrasTab = "memory" },
                onMcp = { extrasTab = "mcp" }, onClose = ai::closeSettings)
            lingentState.open -> LingentScreen(lingent, ownerWindow,
                onMemory = { extrasTab = "memory" }, onMcp = { extrasTab = "mcp" },
                onSettings = ai::openSettings, onBack = { lingent.close(); scope.launch { store.reload() } })
            workflowState.open -> WorkflowScreen(workflows, ownerWindow, onBack = workflows::close, onSettings = ai::openSettings)
            editor == null -> LibraryScreen(store, ai, sync, state, ownerWindow, lingent::open, workflows::open)
            else -> EditorScreen(store, ai, aiState, state, editor, ownerWindow)
        }
        lingentState.permission?.let { permission ->
            AlertDialog(onDismissRequest = { lingent.approve(false) }, title = { Text("Lingent 请求工具授权") },
                text = { Column {
                    Text("${permission.name}\n${permission.arguments}")
                    Spacer(Modifier.height(12.dp))
                    Text("屏幕内容和工具结果可能发送给当前模型；请确认没有隐私信息，且理解本次操作的影响。")
                } },
                confirmButton = { TextButton(onClick = { lingent.approve(true) }) { Text("允许这一次") } },
                dismissButton = { TextButton(onClick = { lingent.approve(false) }) { Text("拒绝") } })
        }
        state.toast?.let { message ->
            Box(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 104.dp)
                    .clip(RoundedCornerShape(10.dp)).background(Ink)
                    .clickable { store.dismissToast() }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            ) {
                Text(message, color = Color.White, fontSize = 12.5.sp)
            }
        }
    }
}

// ───────────────────────── 首页 ─────────────────────────

@Composable
private fun LibraryScreen(
    store: LibraryStore,
    ai: AiController,
    sync: SyncController,
    state: LibraryStore.UiState,
    ownerWindow: Window,
    onLingent: () -> Unit,
    onWorkflows: () -> Unit,
) {
    var showFolderDialog by remember { mutableStateOf(false) }
    var folderName by remember { mutableStateOf("") }
    var quickText by remember { mutableStateOf("") }

    val subjects = state.snapshot.subjects.filter { subject ->
        state.folderId == null || subject.folderId == state.folderId
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // 液态玻璃胶囊：场景先被 GraphicsLayer 捕获，再交给 SkSL 折射着色器采样。
        val glass = rememberGlassBackdrop(GlassQuality.MEDIUM.captureEvery)
        val density = LocalDensity.current
        val sceneSize = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())

        Box(Modifier.fillMaxSize().then(glass.modifier)) {
            // 注意：Paper 底色必须画在捕获层内部，否则 toImageBitmap() 得到的背景是透明的，
            // 玻璃采样会读到 (0,0,0,0) 而发黑（首轮实跑即此问题）。
            Column(Modifier.fillMaxSize().background(Paper).padding(horizontal = 28.dp, vertical = 24.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("灵记", fontSize = 30.sp, fontFamily = FontFamily.Serif,
                            fontWeight = FontWeight.SemiBold, color = Ink)
                        Text("Lingji Desktop · 本地优先知识库", fontSize = 12.sp, color = InkSoft)
                        val stats = state.stats
                        if (stats != null) {
                            Text(
                                "本地 SQLite · 文件夹 ${stats.folders} · 笔记 ${stats.subjects} · 页面 ${stats.pages} · 碎片 ${stats.fragments} · 待办 ${stats.todos}",
                                fontSize = 11.sp,
                                color = InkSoft,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        ToolButton("新建笔记", primary = true) { store.createNote(SubjectType.NOTEBOOK) }
                        ToolButton("新建待办") { store.createNote(SubjectType.TODO) }
                        ToolButton("新建文件夹") { folderName = ""; showFolderDialog = true }
                        ToolButton("导入 JSON") {
                            chooseOpenFile(ownerWindow, "json")?.let(store::importJson)
                        }
                        ToolButton("导入 MD") {
                            chooseOpenFile(ownerWindow, "md")?.let(store::importMarkdown)
                        }
                        ToolButton("导出 JSON") {
                            chooseSaveJson(ownerWindow)?.let(store::exportJson)
                        }
                        ToolButton("导出 MD") {
                            chooseDirectory(ownerWindow)?.let(store::exportMarkdown)
                        }
                        ToolButton("同步") { sync.openSettings() }
                        ToolButton("设置") { ai.openSettings() }
                    }
                }

                Spacer(Modifier.height(18.dp))

                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ToolButton("Lingent", primary = true, onClick = onLingent)
                    ToolButton("工作流", onClick = onWorkflows)
                    Chip("全部", selected = state.folderId == null) { store.selectFolder(null) }
                    state.snapshot.folders.forEach { folder ->
                        Chip(folder.name, selected = state.folderId == folder.id) { store.selectFolder(folder.id) }
                    }
                }

                Spacer(Modifier.height(16.dp))

                if (subjects.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("这里还没有笔记", fontSize = 17.sp, fontFamily = FontFamily.Serif, color = Ink)
                            Spacer(Modifier.height(6.dp))
                            Text("点击右上角「新建笔记」开始，或导入 Markdown / JSON", fontSize = 12.5.sp, color = InkSoft)
                        }
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(258.dp),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(bottom = 96.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        items(subjects, key = { it.id }) { subject ->
                            NoteCard(
                                subject = subject,
                                onOpen = { store.openNote(subject.id) },
                                onDelete = { store.deleteNote(subject.id) },
                            )
                        }
                    }
                }
            }
        }

        // 胶囊几何（dp → px），与捕获场景使用同一坐标系。
        val barHeight = 66.dp
        val bottomGap = 22.dp
        val barWidth = minOf(640.dp, maxWidth - 56.dp)
        val barRect = with(density) {
            val left = (sceneSize.width - barWidth.toPx()) / 2f
            val top = sceneSize.height - (bottomGap + barHeight).toPx()
            Rect(left, top, left + barWidth.toPx(), top + barHeight.toPx())
        }
        GlassInputCapsule(
            value = quickText,
            onValueChange = { quickText = it },
            onSubmit = { text ->
                store.quickCapture(text)
                quickText = ""
            },
            ownerWindow = ownerWindow,
            backdrop = glass.image.value,
            sceneSize = sceneSize,
            bar = barRect,
            openSignal = state.quickCaptureSignal,
        )
    }

    if (showFolderDialog) {
        AlertDialog(
            onDismissRequest = { showFolderDialog = false },
            title = { Text("新建文件夹", fontFamily = FontFamily.Serif) },
            text = {
                NativeImeTextField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    ownerWindow = ownerWindow,
                    singleLine = true,
                    placeholder = "文件夹名称",
                    height = 44.dp,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    store.createFolder(folderName)
                    showFolderDialog = false
                }) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showFolderDialog = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun NoteCard(subject: Subject, onOpen: () -> Unit, onDelete: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 154.dp)
            .clip(shape)
            .background(CardWhite)
            .border(1.dp, Outline, shape)
            .clickable { onOpen() }
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TypeBadge(subject.type)
            Spacer(Modifier.weight(1f))
            Text(
                "删除",
                fontSize = 11.5.sp,
                color = InkSoft,
                modifier = Modifier.clickable { onDelete() }.padding(2.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            subject.title.ifBlank { "未命名" },
            fontSize = 18.sp,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
            color = Ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            snippetOf(subject),
            fontSize = 12.5.sp,
            lineHeight = 19.sp,
            color = InkSoft,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.weight(1f))
        Spacer(Modifier.height(8.dp))
        Text(metaOf(subject), fontSize = 11.sp, color = InkSoft)
    }
}

private fun snippetOf(subject: Subject): String = when (subject.type) {
    SubjectType.NOTEBOOK -> subject.pages.orEmpty().firstOrNull()?.snippet() ?: "空白页面"
    SubjectType.FRAGMENT -> subject.aggregatedNote.ifBlank {
        subject.fragments.joinToString(" · ") { it.content }
    }.take(140)

    SubjectType.TODO -> subject.todoItems.joinToString(" · ") { it.content }.take(140)
}

private fun metaOf(subject: Subject): String = when (subject.type) {
    SubjectType.NOTEBOOK -> "笔记本 · ${subject.pages.orEmpty().size} 页"
    SubjectType.FRAGMENT -> if (subject.fragments.isEmpty() && subject.aggregatedNote.isNotBlank()) {
        "碎片 · 聚合笔记"
    } else {
        "碎片 · ${subject.fragments.size + subject.unmergedFragments.size} 条"
    }
    SubjectType.TODO -> {
        val total = subject.todoItems.size
        val done = subject.todoItems.count { it.isDone }
        "待办 · $done/$total 完成"
    }
}

@Composable
private fun TypeBadge(type: SubjectType) {
    val (label, color, bg) = when (type) {
        SubjectType.NOTEBOOK -> Triple("笔记本", Accent, AccentSoft)
        SubjectType.FRAGMENT -> Triple("碎片", Color(0xFF0F766E), Color(0xFFCCFBF1))
        SubjectType.TODO -> Triple("待办", Color(0xFFB45309), Color(0xFFFEF3C7))
    }
    Text(
        label,
        fontSize = 10.5.sp,
        color = color,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(bg)
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

// ───────────────────────── 编辑器 ─────────────────────────

@Composable
private fun EditorScreen(
    store: LibraryStore,
    ai: AiController,
    aiState: AiController.UiState,
    state: LibraryStore.UiState,
    editor: LibraryStore.EditorState,
    ownerWindow: Window,
) {
    val subject = editor.subject
    Column(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 22.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "← 返回",
                fontSize = 13.sp,
                color = InkSoft,
                modifier = Modifier.clickable { store.closeEditor() }.padding(4.dp),
            )
            Spacer(Modifier.width(14.dp))
            TypeBadge(subject.type)
            Spacer(Modifier.width(10.dp))
            if (state.savedAt > 0) {
                val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(state.savedAt))
                Text("已保存 $time", fontSize = 11.sp, color = InkSoft)
            }
            Spacer(Modifier.weight(1f))
            if (subject.type != SubjectType.TODO) {
                Chip("对话", selected = aiState.panel == AiController.Panel.CHAT) {
                    if (aiState.panel == AiController.Panel.CHAT) ai.closePanel()
                    else ai.openPanel(AiController.Panel.CHAT)
                }
                Spacer(Modifier.width(6.dp))
                Chip("整理", selected = aiState.panel == AiController.Panel.ORGANIZE) {
                    if (aiState.panel == AiController.Panel.ORGANIZE) ai.closePanel()
                    else ai.openPanel(AiController.Panel.ORGANIZE)
                }
                Spacer(Modifier.width(12.dp))
                Chip("编辑", selected = aiState.panel == AiController.Panel.NONE && !editor.preview) {
                    ai.closePanel()
                    if (editor.preview) store.togglePreview()
                }
                Spacer(Modifier.width(6.dp))
                Chip("预览", selected = aiState.panel == AiController.Panel.NONE && editor.preview) {
                    ai.closePanel()
                    if (!editor.preview) store.togglePreview()
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        NativeImeTextField(
            value = subject.title,
            onValueChange = store::updateTitle,
            ownerWindow = ownerWindow,
            singleLine = true,
            placeholder = "笔记标题",
            height = 52.dp,
        )

        if (subject.type == SubjectType.NOTEBOOK) {
            Spacer(Modifier.height(10.dp))
            PageTabs(store, editor)
        }

        Spacer(Modifier.height(10.dp))

        val markdown = LibraryStore.editorMarkdown(editor)
        when (subject.type) {
            SubjectType.TODO -> TodoBody(store, state, editor, ownerWindow, Modifier.weight(1f))
            else -> when (aiState.panel) {
                AiController.Panel.CHAT -> AiChatPanel(
                    ai = ai,
                    aiState = aiState,
                    ownerWindow = ownerWindow,
                    noteContent = markdown,
                    noteTitle = subject.title,
                    modifier = Modifier.weight(1f),
                    onClose = { ai.closePanel() },
                )

                AiController.Panel.ORGANIZE -> AiOrganizePanel(
                    ai = ai,
                    aiState = aiState,
                    noteTitle = subject.title,
                    modifier = Modifier.weight(1f),
                    onStart = { ai.organize(markdown, subject.title) },
                    onApply = {
                        val output = aiState.streamOutput
                        if (output.isNotBlank()) {
                            if (subject.type == SubjectType.NOTEBOOK) store.updatePageContent(output)
                            else store.updateFragmentNote(output)
                            if (!editor.preview) store.togglePreview()
                            ai.closePanel()
                            store.toast("已应用整理结果")
                        }
                    },
                    onClose = { ai.closePanel() },
                )

                AiController.Panel.NONE -> if (editor.preview) {
                    PreviewPane(store, editor, Modifier.weight(1f))
                } else {
                    SourcePane(store, editor, ownerWindow, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun PageTabs(store: LibraryStore, editor: LibraryStore.EditorState) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        editor.subject.pages.orEmpty().forEach { page ->
            Chip(
                page.title.ifBlank { "未命名页" },
                selected = page.id == editor.pageId,
            ) { store.selectPage(page.id) }
        }
        Chip("＋ 新页", selected = false) { store.addPage() }
    }
}

@Composable
private fun SourcePane(
    store: LibraryStore,
    editor: LibraryStore.EditorState,
    ownerWindow: Window,
    modifier: Modifier,
) {
    val subject = editor.subject
    val page = subject.pages.orEmpty().firstOrNull { it.id == editor.pageId }
    Column(modifier.fillMaxWidth()) {
        if (subject.type == SubjectType.NOTEBOOK && page != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                NativeImeTextField(
                    value = page.title,
                    onValueChange = store::updatePageTitle,
                    ownerWindow = ownerWindow,
                    singleLine = true,
                    placeholder = "页面标题",
                    height = 40.dp,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    "删除本页",
                    fontSize = 12.sp,
                    color = InkSoft,
                    modifier = Modifier.clickable { store.deletePage(page.id) }.padding(6.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
        }
        val content = if (subject.type == SubjectType.NOTEBOOK) page?.content.orEmpty() else subject.aggregatedNote
        NativeImeTextField(
            value = content,
            onValueChange = { text ->
                if (subject.type == SubjectType.NOTEBOOK) store.updatePageContent(text)
                else store.updateFragmentNote(text)
            },
            ownerWindow = ownerWindow,
            singleLine = false,
            placeholder = "Markdown 内容（点击打开原生输入窗口）",
            height = 430.dp,
            mirrorMaxLines = 14,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "点击输入区打开原生 Windows 输入窗口，Esc 提交并关闭；内容实时同步并自动保存。",
            fontSize = 11.sp,
            color = InkSoft,
        )
    }
}

@Composable
private fun PreviewPane(store: LibraryStore, editor: LibraryStore.EditorState, modifier: Modifier) {
    val markdown = LibraryStore.editorMarkdown(editor)
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(CardWhite)
            .border(1.dp, Outline, shape)
            .padding(horizontal = 18.dp, vertical = 10.dp),
    ) {
        if (markdown.isBlank()) {
            Text("本页暂无内容", fontSize = 13.sp, color = InkSoft)
        } else {
            MarkdownView(markdown, Modifier.fillMaxSize())
        }
    }
}

// ───────────────────────── 待办 ─────────────────────────

@Composable
private fun TodoBody(
    store: LibraryStore,
    state: LibraryStore.UiState,
    editor: LibraryStore.EditorState,
    ownerWindow: Window,
    modifier: Modifier,
) {
    var draft by remember(editor.subject.id) { mutableStateOf("") }
    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            NativeImeTextField(
                value = draft,
                onValueChange = { draft = it },
                ownerWindow = ownerWindow,
                singleLine = true,
                placeholder = "添加待办，Enter 提交",
                height = 44.dp,
                modifier = Modifier.weight(1f),
                openSignal = state.todoAddSignal,
                onSubmit = { text ->
                    store.addTodo(text)
                    draft = ""
                },
            )
            Spacer(Modifier.width(10.dp))
            ToolButton("添加", primary = true) {
                store.addTodo(draft)
                draft = ""
            }
        }
        Spacer(Modifier.height(12.dp))
        if (editor.subject.todoItems.isEmpty()) {
            Text("暂无待办，先添加一条。", fontSize = 12.5.sp, color = InkSoft)
        } else {
            LazyColumn(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                lazyItems(editor.subject.todoItems.sortedBy { it.sortOrder }, key = { it.id }) { item ->
                    TodoRow(
                        item = item,
                        onToggle = { store.toggleTodo(item.id) },
                        onDelete = { store.deleteTodo(item.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TodoRow(item: TodoItem, onToggle: () -> Unit, onDelete: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(CardWhite)
            .border(1.dp, Outline, shape).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = item.isDone, onCheckedChange = { onToggle() })
        Text(
            item.content,
            fontSize = 14.sp,
            color = if (item.isDone) InkSoft else Ink,
            textDecoration = if (item.isDone) TextDecoration.LineThrough else null,
            modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
        )
        Text(
            "删除",
            fontSize = 11.5.sp,
            color = InkSoft,
            modifier = Modifier.clickable { onDelete() }.padding(6.dp),
        )
    }
}

// ───────────────────────── 小组件 ─────────────────────────

@Composable
private fun ToolButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .clip(shape)
            .background(if (primary) Ink else CardWhite)
            .border(1.dp, if (primary) Ink else Outline, shape)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(text, fontSize = 12.sp, color = if (primary) Color.White else Ink)
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(9.dp)
    Box(
        Modifier
            .clip(shape)
            .background(if (selected) Ink else CardWhite)
            .border(1.dp, if (selected) Ink else Outline, shape)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(text, fontSize = 12.sp, color = if (selected) Color.White else Ink)
    }
}

private fun chooseOpenFile(window: Window, extension: String): File? {
    val chooser = JFileChooser().apply {
        fileSelectionMode = JFileChooser.FILES_ONLY
        fileFilter = FileNameExtensionFilter("${extension.uppercase()} 文件", extension)
    }
    return if (chooser.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}

private fun chooseSaveJson(window: Window): File? {
    val chooser = JFileChooser().apply {
        fileSelectionMode = JFileChooser.FILES_ONLY
        selectedFile = File("lingji-library.json")
    }
    return if (chooser.showSaveDialog(window) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}

private fun chooseDirectory(window: Window): File? {
    val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
    return if (chooser.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}
