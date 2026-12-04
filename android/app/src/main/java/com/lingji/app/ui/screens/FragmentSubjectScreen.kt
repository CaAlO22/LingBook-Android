package com.lingji.app.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Toc
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import com.lingji.app.ui.components.DropdownMenu
import com.lingji.app.ui.components.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.lingji.app.R
import com.lingji.app.domain.model.Fragment
import com.lingji.app.domain.model.Subject
import com.lingji.app.ui.components.ChatMode
import com.lingji.app.ui.components.ChatScope
import com.lingji.app.ui.components.ClipboardTooLargeDialog
import com.lingji.app.ui.components.DeleteConfirmDialog
import com.lingji.app.ui.components.FloatingInputContainer
import com.lingji.app.ui.components.FragmentList
import com.lingji.app.ui.components.GlassOutlinedTextField
import com.lingji.app.ui.components.InputCapsule
import com.lingji.app.ui.components.LingjiDialog
import com.lingji.app.ui.components.LingjiDialogConfirmButton
import com.lingji.app.ui.components.LingjiDialogDismissButton
import com.lingji.app.ui.components.MarkdownView
import com.lingji.app.ui.components.ModeChip
import com.lingji.app.ui.components.NoteEditor
import com.lingji.app.ui.components.NoteEditorHostState
import com.lingji.app.ui.components.PageChatBar
import com.lingji.app.ui.components.TimeDisplay
import com.lingji.app.ui.components.rememberNoteEditorHostState
import com.lingji.app.ui.theme.NotoSerifCJKsc
import com.lingji.app.ui.viewmodel.SubjectViewModel
import com.lingji.app.util.MarkdownPdfExporter
import com.lingji.app.util.copyPlainText
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun FragmentSubjectScreen(
    viewModel: SubjectViewModel,
    subject: Subject,
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    // 从全局状态实时派生学科数据，确保新增碎片/重构笔记后立即刷新页面，
    // 而不是停留在导航时捕获的旧快照。
    val liveSubject = remember(uiState.subjects, subject.id) {
        uiState.subjects.find { it.id == subject.id } ?: subject
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            try {
                viewModel.exportSubject(liveSubject, uri)
                Toast.makeText(
                    context,
                    context.getString(R.string.export_success),
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(
                    context,
                    context.getString(R.string.export_failed),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    val pagerState = rememberPagerState(pageCount = { 3 })
    var showMenu by remember { mutableStateOf(false) }
    var editingFragment by remember { mutableStateOf<Fragment?>(null) }
    var deadline by remember { mutableStateOf("") }
    var noteChatAnswer by remember { mutableStateOf("") }
    var isNoteChatLoading by remember { mutableStateOf(false) }
    // AI 输入栏自己是否持有焦点。焦点在笔记正文里时，悬浮栏不跟随键盘上浮，
    // 免得抬起来盖住正在编辑的文字。
    var chatBarFocused by remember { mutableStateOf(false) }
    val noteChatHistory = uiState.noteChatHistories[liveSubject.id] ?: emptyList()
    var refineHint by remember { mutableStateOf("") }
    var showRefineDialog by remember { mutableStateOf(false) }
    var planDialogDeadline by remember { mutableStateOf("") }
    var showPlanDialog by remember { mutableStateOf(false) }
    var pendingDeleteFragment by remember { mutableStateOf<Fragment?>(null) }
    var showClearChatConfirm by remember { mutableStateOf(false) }
    var showClipboardTooLargeDialog by remember { mutableStateOf(false) }
    var noteText by remember(liveSubject.aggregatedNote) { mutableStateOf(liveSubject.aggregatedNote) }

    // ── 调试：光标Y与悬浮栏高度 ──
    var debugCursorY by remember { mutableStateOf(0f) }
    var debugBarTopY by remember { mutableStateOf(0f) }
    var debugBarHeight by remember { mutableStateOf(0f) }
    var debugVpTop by remember { mutableStateOf(0f) }
    var debugScrollInfo by remember { mutableStateOf("") }
    var debugTrigger by remember { mutableStateOf("—") }
    var debugDir by remember { mutableStateOf("—") }
    var debugAmount by remember { mutableStateOf("—") }

    val noteEditorHostState = rememberNoteEditorHostState()
    val density = LocalDensity.current

    // 跟踪 viewportTop
    LaunchedEffect(noteEditorHostState.scrollViewportTop) {
        debugVpTop = noteEditorHostState.scrollViewportTop
    }

    // ── 光标跟随：确保光标始终在可视区域内 ──
    LaunchedEffect(debugCursorY, debugBarTopY, debugBarHeight, debugVpTop, noteEditorHostState.isScrollInProgress) {
        val margin = with(density) { 4.dp.toPx() }
        val vpTop = debugVpTop
        val barTop = debugBarTopY
        val cursorY = debugCursorY
        if (barTop <= 0f || vpTop <= 0f || cursorY <= 0f) return@LaunchedEffect

        // 滚动动画进行中时跳过修正，避免基于中间帧的坐标触发多余滚动。
        // 动画结束后 isScrollInProgress 变化会重新触发此 effect 进行修正。
        if (noteEditorHostState.isScrollInProgress) return@LaunchedEffect

        // 光标进入对话框遮挡区域（barTop 以下）即上滚，而非等到超出屏幕底部才触发
        if (cursorY > barTop - 60f + margin) {
            val delta = cursorY - barTop + 60f + margin
            debugTrigger = "cursorBelowBar"
            debugDir = "↓上滚(${delta.toInt()}px)"
            debugAmount = ""
            noteEditorHostState.scrollBy(delta)
        } else if (cursorY < vpTop - margin) {
            val delta = cursorY - vpTop + margin
            debugTrigger = "cursorAboveVp"
            debugDir = "↑下滚(${delta.toInt()}px)"
            debugAmount = ""
            noteEditorHostState.scrollBy(delta)
        }
    }

    LaunchedEffect(uiState.aiErrorMessage) {
        uiState.aiErrorMessage?.let { message ->
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            viewModel.clearAiError()
        }
    }

    Scaffold(
        // 信息岛：内容全屏绘制到系统导航栏之下，导航栏不再占据独立底栏。
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            // 信息岛（紧凑正文布局）：原来「返回+标题+更多」的 64dp TopAppBar 与
            // 「重构/时间/保存」的 48dp 页面操作行合并成一行，高度收到 44dp。
            // 时钟这类次要信息弱化成标题右侧小字，页面主操作变成一枚紧凑芯片。
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding(),
                color = MaterialTheme.colorScheme.background
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Text(
                        text = liveSubject.title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = NotoSerifCJKsc,
                            letterSpacing = (-0.01).sp
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 2.dp)
                    )
                    // 常驻时钟：不再独占一行，弱化成标题旁的小字；点击仍可切换 24h/12h。
                    TimeDisplay(
                        style = MaterialTheme.typography.bodySmall.copy(
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                        )
                    )
                    when (pagerState.currentPage) {
                        0 -> HeaderChip(
                            label = stringResource(R.string.organize),
                            icon = Icons.Default.AutoFixHigh,
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            onClick = { viewModel.organize(liveSubject) }
                        )
                        1 -> HeaderChip(
                            label = stringResource(R.string.refine),
                            icon = Icons.Default.Brush,
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            onClick = { showRefineDialog = true }
                        )
                        else -> HeaderChip(
                            label = stringResource(R.string.plan),
                            icon = Icons.Default.CalendarToday,
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            borderColor = MaterialTheme.colorScheme.outline,
                            onClick = {
                                planDialogDeadline = deadline
                                showPlanDialog = true
                            }
                        )
                    }
                    // 保存只在笔记页出现，与原来的页面操作行一致。
                    if (pagerState.currentPage == 1) {
                        HeaderChip(
                            label = stringResource(R.string.save),
                            icon = Icons.Default.Save,
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            onClick = {
                                viewModel.updateAggregatedNote(noteText)
                                Toast.makeText(context, R.string.note_saved, Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                    IconButton(onClick = { showMenu = true }, modifier = Modifier.size(36.dp)) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = stringResource(R.string.cd_more),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        // 笔记页的工具：目录与全文搜索从编辑器工具栏收进溢出菜单，入口不丢。
                        if (pagerState.currentPage == 1) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.note_toc)) },
                                onClick = {
                                    showMenu = false
                                    noteEditorHostState.requestToc()
                                },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.Toc, contentDescription = null) }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.note_search)) },
                                onClick = {
                                    showMenu = false
                                    noteEditorHostState.requestSearch()
                                },
                                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.undo_edit)) },
                            onClick = {
                                viewModel.undoLastEdit { undone ->
                                    val msg = if (undone) R.string.undone else R.string.nothing_to_undo
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                                showMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.export)) },
                            onClick = {
                                showMenu = false
                                exportLauncher.launch(viewModel.buildExportFileName(liveSubject.title))
                            },
                            leadingIcon = { Icon(Icons.Default.FileDownload, contentDescription = null) }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.export_pdf)) },
                            onClick = {
                                showMenu = false
                                val note = liveSubject.aggregatedNote
                                if (note.isBlank()) {
                                    Toast.makeText(context, R.string.export_pdf_note_empty, Toast.LENGTH_SHORT).show()
                                } else {
                                    MarkdownPdfExporter.exportToPdf(
                                        context = context,
                                        title = liveSubject.title,
                                        markdown = note,
                                        forcePrintWhite = true,
                                        onError = {
                                            Toast.makeText(context, R.string.export_pdf_failed, Toast.LENGTH_SHORT).show()
                                        }
                                    )
                                }
                            },
                            leadingIcon = { Icon(Icons.Default.PictureAsPdf, contentDescription = null) }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.copy_to_clipboard)) },
                            onClick = {
                                scope.launch {
                                    try {
                                        val encoded = viewModel.exportSubjectToText(liveSubject)
                                        if (encoded.length > CLIPBOARD_SIZE_LIMIT) {
                                            showClipboardTooLargeDialog = true
                                        } else {
                                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText(liveSubject.title, encoded))
                                            Toast.makeText(context, context.getString(R.string.copy_success), Toast.LENGTH_SHORT).show()
                                        }
                                    } catch (e: Exception) {
                                        e.printStackTrace()
                                        Toast.makeText(context, context.getString(R.string.copy_failed), Toast.LENGTH_SHORT).show()
                                    }
                                }
                                showMenu = false
                            }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // 信息岛（紧凑正文布局）：分段标签与笔记工具栏合并为一行 40dp。
            // 编辑器不再自带工具栏，撤销/重做与编辑|预览通过 NoteEditorHostState 在这一行里渲染，
            // 目录与搜索进标题行的溢出菜单；三页切换、重构、保存、AI 询问入口全部保留。
            FragmentTabRow(
                selectedIndex = pagerState.currentPage,
                onSelect = { scope.launch { pagerState.animateScrollToPage(it) } },
                hostState = noteEditorHostState
            )
            Box(modifier = Modifier.weight(1f)) {
                FloatingInputContainer(
                    horizontalMargin = 24.dp,
                    // 信息岛（紧凑正文布局）：悬浮条压住正文的部分要靠内容底部留白让开，
                    // 底距从 16dp 收到 8dp，配合更细的单行输入条，被遮高度由约 100dp 降到约 60dp。
                    bottomOffset = 8.dp,
                    // 第 2 页（index 1）是「笔记 + AI 对话」：只有 AI 输入框自己拿着焦点才跟随键盘上浮，
                    // 焦点在笔记正文里时留在底部让出屏幕高度。其它页（碎片输入胶囊、学习计划）
                    // 的悬浮栏本身就是要输入的东西，保持跟随键盘的原有行为。
                    followIme = pagerState.currentPage != 1 || chatBarFocused,
                    floatingBar = {
                        // 输入胶囊悬浮在内容之上，透明背景仅输入框可见，
                        // 从而呈现沉浸式悬浮观感而非整版底栏。
                        Column(modifier = Modifier.fillMaxWidth()) {
                            if (pagerState.currentPage == 0) {
                                InputCapsule(
                                    hint = stringResource(R.string.hint_enter_fragment),
                                    onSend = { viewModel.addFragment(it) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else if (pagerState.currentPage == 1) {
                                PageChatBar(
                                    targetTitle = liveSubject.title,
                                    // 用编辑器里的当前文本，而不是仅「已保存」的笔记：
                                    // 否则刚写还没保存的内容会被判定为空，ASK 模式无法提问。
                                    targetContent = noteText,
                                    noteTitle = liveSubject.title,
                                    // 信息岛：聊天栏只需可用性标记，真正的整本内容由 ViewModel 在发送时拼接。
                                    noteContentAvailable = noteText.isNotBlank(),
                                    initialScope = ChatScope.NOTE,
                                    // 信息岛（紧凑正文布局）：单行形态，模式/范围芯片与输入框同一行，
                                    // 悬浮条由约 84dp 压到约 52dp，被它遮住的正文随之减少。
                                    compact = true,
                                    conversationHistory = noteChatHistory,
                                    currentAnswer = noteChatAnswer,
                                    isLoading = isNoteChatLoading,
                                    onSend = { question, mode, _ ->
                                        if (mode == ChatMode.AGENT) {
                                            noteChatAnswer = ""
                                            isNoteChatLoading = true
                                            viewModel.chatWithAgent(
                                                subjectId = liveSubject.id,
                                                question = question,
                                                conversationHistory = noteChatHistory,
                                                onToken = { token -> noteChatAnswer += token },
                                                onComplete = { answer ->
                                                    viewModel.updateNoteChatHistory(liveSubject.id, noteChatHistory + Pair(question, answer))
                                                    noteChatAnswer = ""
                                                    isNoteChatLoading = false
                                                },
                                                onError = { error ->
                                                    noteChatAnswer = "请求失败: $error"
                                                    isNoteChatLoading = false
                                                }
                                            )
                                            return@PageChatBar
                                        }
                                        noteChatAnswer = ""
                                        isNoteChatLoading = true
                                        viewModel.chatWithNote(
                                            subject = liveSubject,
                                            question = question,
                                            conversationHistory = noteChatHistory,
                                            onToken = { token ->
                                                noteChatAnswer += token
                                            },
                                            onComplete = { answer ->
                                                viewModel.updateNoteChatHistory(liveSubject.id, noteChatHistory + Pair(question, answer))
                                                noteChatAnswer = ""
                                                isNoteChatLoading = false
                                            },
                                            onError = { error ->
                                                noteChatAnswer = "请求失败: $error"
                                                isNoteChatLoading = false
                                            }
                                        )
                                    },
                                    onClearHistory = {
                                        showClearChatConfirm = true
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    onCollapsedTopYChange = { debugBarTopY = it },
                                    onInputFocusChange = { chatBarFocused = it },
                                    onBarLayoutChange = { top, height ->
                                        debugBarTopY = top
                                        debugBarHeight = height
                                    }
                                )
                            }
                        }
                    },
                    content = {
                        Column(modifier = Modifier.fillMaxSize()) {
                            // 信息岛（紧凑正文布局）：分段标签上移到页面工具行，编辑器也不再自带工具栏，
                            // 这里只剩正文本身，于是正文占满悬浮栏后方的整块高度。
                        HorizontalPager(
                            state = pagerState,
                            modifier = Modifier.weight(1f)
                        ) { page ->
                            when (page) {
                                0 -> FragmentList(
                                    fragments = (liveSubject.fragments + liveSubject.unmergedFragments).sortedBy { it.timestamp },
                                    onEdit = { editingFragment = it },
                                    onDelete = { pendingDeleteFragment = it },
                                    // 长按碎片气泡即可复制正文
                                    onCopy = { context.copyPlainText(it.content) },
                                    modifier = Modifier.fillMaxSize(),
                                    // 预留底部悬浮输入胶囊的高度，使最后一条碎片可滚动到其上方。
                                    bottomContentPadding = fragmentBarReserve
                                )
                                1 -> {
                                    NoteEditor(
                                        value = noteText,
                                        onValueChange = { noteText = it },
                                        modifier = Modifier.fillMaxSize(),
                                        // 信息岛（紧凑正文布局）：这里原来是写死的 160dp 滚动留白，
                                        // 正文最后一屏因此常年是一片空白。现在只按悬浮条实际压住的高度留白。
                                        bottomContentPadding = fragmentBarReserve,
                                        onCursorYChange = { debugCursorY = it },
                                        onDebugInfo = { debugScrollInfo = it },
                                        showNavigationTools = true,
                                        hostState = noteEditorHostState
                                    )
                                }
                                2 -> PlanPage(
                                    plan = liveSubject.studyPlan,
                                    deadline = deadline,
                                    onDeadlineChange = { deadline = it },
                                    onGenerate = {
                                        planDialogDeadline = deadline
                                        showPlanDialog = true
                                    }
                                )
                            }
                        }
                    }
                }
            )
                // ── 调试悬浮窗 ──
                /*
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 4.dp)
                        .zIndex(999f)
                ) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.7f),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                            Text(
                                text = "cY=${debugCursorY.toInt()} barT=${debugBarTopY.toInt()} barH=${debugBarHeight.toInt()} vp=${debugVpTop.toInt()}",
                                color = Color.White,
                                fontSize = 11.sp
                            )
                            Text(
                                text = debugScrollInfo,
                                color = Color.Yellow,
                                fontSize = 10.sp
                            )
                            Text(
                                text = "触发:${debugTrigger}  方向:${debugDir}  量:${debugAmount}",
                                color = Color(0xFFFF6B6B),
                                fontSize = 10.sp
                            )
                        }
                    }
                }
                */
            }
        }
    }

    if (showRefineDialog) {
        LingjiDialog(
            onDismissRequest = { showRefineDialog = false },
            title = { Text(stringResource(R.string.refine_hint_title)) },
            text = {
                GlassOutlinedTextField(
                    value = refineHint,
                    onValueChange = { refineHint = it },
                    placeholder = { Text(stringResource(R.string.refine_hint_placeholder)) },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.confirm),
                    onClick = {
                        viewModel.refine(liveSubject, refineHint.takeIf { it.isNotBlank() })
                        showRefineDialog = false
                        refineHint = ""
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = { showRefineDialog = false }
                )
            }
        )
    }

    if (showPlanDialog) {
        LingjiDialog(
            onDismissRequest = { showPlanDialog = false },
            title = { Text(stringResource(R.string.plan_dialog_title)) },
            text = {
                GlassOutlinedTextField(
                    value = planDialogDeadline,
                    onValueChange = { planDialogDeadline = it },
                    placeholder = { Text(stringResource(R.string.plan_deadline_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.confirm),
                    onClick = {
                        deadline = planDialogDeadline
                        viewModel.generatePlan(liveSubject, planDialogDeadline.takeIf { it.isNotBlank() })
                        showPlanDialog = false
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = { showPlanDialog = false }
                )
            }
        )
    }

    pendingDeleteFragment?.let { fragment ->
        DeleteConfirmDialog(
            title = stringResource(R.string.delete),
            text = stringResource(R.string.delete_fragment_confirm),
            onConfirm = {
                viewModel.deleteFragment(liveSubject.id, fragment.id)
                pendingDeleteFragment = null
            },
            onDismiss = { pendingDeleteFragment = null }
        )
    }

    if (showClearChatConfirm) {
        DeleteConfirmDialog(
            title = stringResource(R.string.cd_clear_history),
            text = stringResource(R.string.clear_chat_history_confirm),
            confirmText = stringResource(R.string.clear),
            onConfirm = {
                viewModel.clearNoteChatHistory(liveSubject.id)
                noteChatAnswer = ""
                showClearChatConfirm = false
            },
            onDismiss = { showClearChatConfirm = false }
        )
    }

    editingFragment?.let { fragment ->
        var content by remember(fragment.id) { mutableStateOf(fragment.content) }
        LingjiDialog(
            onDismissRequest = { editingFragment = null },
            title = { Text(stringResource(R.string.edit_fragment)) },
            text = {
                GlassOutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.save),
                    onClick = {
                        viewModel.updateFragment(liveSubject.id, fragment.id, content)
                        editingFragment = null
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = { editingFragment = null }
                )
            }
        )
    }

    uiState.aiWarningMessage?.let { warning ->
        LingjiDialog(
            onDismissRequest = { viewModel.clearAiWarning() },
            title = { Text(stringResource(R.string.vision_warning_title)) },
            text = { Text(warning) },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.i_know),
                    onClick = { viewModel.clearAiWarning() }
                )
            }
        )
    }

    if (showClipboardTooLargeDialog) {
        ClipboardTooLargeDialog(onDismiss = { showClipboardTooLargeDialog = false })
    }
}

private const val CLIPBOARD_SIZE_LIMIT = 100_000

// 信息岛（紧凑正文布局）：悬浮条真正压住正文的高度 ≈
// 单行输入条 52 + 底距 8 + 系统导航栏 ≤24，取 84dp 作为内容底部留白。
// 原来正文用的是写死的 160dp，最后一屏全是空白。
private val fragmentBarReserve = 84.dp

/**
 * 分段标签与笔记工具合并后的一行（40dp）。
 *
 * 左侧是三个页面标签，右侧只在笔记页出现撤销/重做与编辑|预览。
 * 行高与左侧标签宽度都不随页面变化，横滑切页时正文边界不动，
 * 避免出现新的纵向布局跳变。
 */
@Composable
private fun FragmentTabRow(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    hostState: NoteEditorHostState,
    modifier: Modifier = Modifier
) {
    val tabs = listOf(
        stringResource(R.string.fragments) to 0,
        stringResource(R.string.note) to 1,
        stringResource(R.string.study_plan) to 2
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Surface(
            shape = RoundedCornerShape(percent = 50),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.padding(3.dp)
            ) {
                tabs.forEach { (label, index) ->
                    TabChip(
                        label = label,
                        selected = selectedIndex == index,
                        onClick = { onSelect(index) }
                    )
                }
            }
        }
        if (selectedIndex == 1) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ToolIconButton(
                    icon = Icons.AutoMirrored.Filled.Undo,
                    contentDescription = stringResource(R.string.cd_undo),
                    enabled = hostState.canUndo,
                    onClick = { hostState.undo() }
                )
                ToolIconButton(
                    icon = Icons.AutoMirrored.Filled.Redo,
                    contentDescription = stringResource(R.string.cd_redo),
                    enabled = hostState.canRedo,
                    onClick = { hostState.redo() }
                )
                Surface(
                    shape = RoundedCornerShape(percent = 50),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.padding(start = 2.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(2.dp)
                    ) {
                        ModeChip(
                            label = stringResource(R.string.mode_edit),
                            selected = !hostState.isPreview,
                            horizontalPadding = 8.dp,
                            onClick = { hostState.setPreview(false) }
                        )
                        ModeChip(
                            label = stringResource(R.string.mode_preview),
                            selected = hostState.isPreview,
                            horizontalPadding = 8.dp,
                            onClick = { hostState.setPreview(true) }
                        )
                    }
                }
            }
        }
    }
}

/** 纯文字分段标签：去掉图标与多余内边距，三个标签合计约 160dp，给右侧工具留出空间。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    CompositionLocalProvider(
        LocalMinimumInteractiveComponentSize provides Dp.Unspecified
    ) {
        Surface(
            shape = RoundedCornerShape(percent = 50),
            color = if (selected) {
                MaterialTheme.colorScheme.surface
            } else {
                Color.Transparent
            },
            tonalElevation = if (selected) 1.dp else 0.dp,
            shadowElevation = if (selected) 1.dp else 0.dp,
            onClick = onClick
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                ),
                color = if (selected) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
            )
        }
    }
}

/** 工具行里的紧凑图标按钮：30dp 见方，比默认 48dp 触摸靶省出整行高度。 */
@Composable
private fun ToolIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Box(
        modifier = modifier
            .size(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(18.dp),
            tint = if (enabled) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
            }
        )
    }
}

@Composable
private fun PlanPage(
    plan: String,
    deadline: String,
    onDeadlineChange: (String) -> Unit,
    onGenerate: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            shadowElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                GlassOutlinedTextField(
                    value = deadline,
                    onValueChange = onDeadlineChange,
                    placeholder = { Text(stringResource(R.string.plan_deadline_hint)) },
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                if (plan.isBlank()) {
                    TextButton(
                        onClick = onGenerate,
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                            .padding(horizontal = 4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.generate_plan),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    }
                }
            }
        }
        if (plan.isBlank()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.CalendarToday,
                        contentDescription = null,
                        modifier = Modifier.size(72.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.no_plan_title),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            MarkdownView(
                markdown = plan,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp)
            )
        }
    }
}

/**
 * 标题行里的紧凑操作芯片（约 30dp 高）。
 *
 * 取代原来独占一行的 40dp Button：整理/重构/计划与保存现在和标题同处一行，
 * 图标 14dp + labelSmall，功能不变但纵向省掉一整行。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HeaderChip(
    label: String,
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    borderColor: Color? = null,
    onClick: () -> Unit
) {
    CompositionLocalProvider(
        LocalMinimumInteractiveComponentSize provides Dp.Unspecified
    ) {
        Surface(
            shape = RoundedCornerShape(9.dp),
            color = containerColor,
            contentColor = contentColor,
            border = borderColor?.let { BorderStroke(1.dp, it) }
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(9.dp))
                    .clickable(onClick = onClick)
                    .padding(horizontal = 8.dp, vertical = 7.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }
        }
    }
}
