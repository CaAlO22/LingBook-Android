package com.lingji.app.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import com.lingji.app.R
import com.lingji.app.domain.model.HorizontalSwipeAction
import com.lingji.app.domain.model.NotebookPage
import com.lingji.app.domain.model.PageIndexEntry
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.fullNoteContent
import com.lingji.app.ui.components.ChatMode
import com.lingji.app.ui.components.ChatScope
import com.lingji.app.ui.components.ClipboardTooLargeDialog
import com.lingji.app.ui.components.DeleteConfirmDialog
import com.lingji.app.ui.components.FloatingInputContainer
import com.lingji.app.ui.components.IndexSearchPanel
import com.lingji.app.ui.components.ImageViewerHost
import com.lingji.app.ui.components.rememberImageViewerState
import com.lingji.app.ui.components.LingjiDialog
import com.lingji.app.ui.components.LingjiDialogConfirmButton
import com.lingji.app.ui.components.LingjiDialogDismissButton
import com.lingji.app.ui.components.ModeChip
import com.lingji.app.ui.components.NotebookPageEditor
import com.lingji.app.ui.components.PageChatBar
import com.lingji.app.ui.components.rememberNotebookPageEditorHostState
import com.lingji.app.ui.components.PageImagePicker
import com.lingji.app.util.ImageDataUri
import com.lingji.app.ui.components.PageIndexEditorDialog
import com.lingji.app.ui.components.TimeDisplay
import com.lingji.app.ui.components.rememberImagePickerState
import com.lingji.app.ui.screens.notebook.EmptyPagesState
import com.lingji.app.ui.screens.notebook.ExportPdfRangeDialog
import com.lingji.app.ui.screens.notebook.JumpPageDialog
import com.lingji.app.ui.screens.notebook.MovePageDialog
import com.lingji.app.ui.screens.notebook.NotebookEditorArea
import com.lingji.app.ui.screens.notebook.NotebookPageToolbar
import com.lingji.app.ui.screens.notebook.NotebookSubjectTopBar
import com.lingji.app.ui.theme.NotoSerifCJKsc
import com.lingji.app.ui.viewmodel.SubjectViewModel
import com.lingji.app.util.MarkdownPdfExporter
import androidx.compose.runtime.DisposableEffect
import com.lingji.app.ui.components.PageContentAutosave
import com.lingji.app.util.InlineContentBudget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 信息岛：页面正文的上限直接取聊天侧同一套单行字节预算（base64 是 ASCII，字符数即字节数）。
 * 原先这里是 120 万字符，比 SQLite CursorWindow 的安全线还高一截，写入端拦不住、读取端必崩。
 */
private const val MAX_NOTEBOOK_PAGE_CONTENT_CHARS = InlineContentBudget.SAFE_ROW_BYTES

/**
 * 信息岛：把防抖窗口内还没落库的那次编辑并回笔记对象，供导出/复制使用。
 * 数据库写完到详情流重新发射之间，liveSubject 仍是旧正文，直接导出会丢最后一段输入。
 */
private fun Subject.withPendingPage(page: NotebookPage?): Subject {
    if (page == null) return this
    val current = pages ?: return this
    if (current.none { it.id == page.id }) return this
    return copy(pages = current.map { if (it.id == page.id) page else it })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotebookSubjectScreen(
    viewModel: SubjectViewModel,
    subject: Subject,
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val listedSubject = remember(uiState.subjects, subject.id) {
        uiState.subjects.find { it.id == subject.id } ?: subject
    }
    // 信息岛：首页列表为了省内存只带页面摘要（不含 Base64 正文），
    // 这里单独订阅当前笔记的完整数据，正文到齐前先用列表里的元数据占位。
    // 注意 Flow 必须 remember：watchSubject 每次调用都会新建 Flow，直接写进 collectAsState
    // 会让每次重组都重新订阅并重查全部页面，大 PDF 笔记会因此反复分配正文直至 OOM。
    val subjectFlow = remember(subject.id) { viewModel.watchSubject(subject.id) }
    val fullSubject by subjectFlow.collectAsState(initial = null)
    val liveSubject = fullSubject ?: listedSubject
    val pages = liveSubject.pages ?: emptyList()

    var currentPageId by rememberSaveable(subject.id) {
        val remembered = subject.lastOpenedPageId
        val initial = if (remembered != null && pages.any { it.id == remembered }) remembered else pages.lastOrNull()?.id
        mutableStateOf(initial)
    }
    val currentPageIndex by remember(currentPageId, pages) {
        derivedStateOf { pages.indexOfFirst { it.id == currentPageId } }
    }
    val currentPage by remember(currentPageIndex, pages) {
        derivedStateOf {
            if (pages.isEmpty()) null
            else pages.getOrNull(currentPageIndex.coerceIn(0, pages.lastIndex))
        }
    }

    // 页面列表变化时保持当前页有效
    LaunchedEffect(pages, currentPageId) {
        if (pages.isEmpty()) {
            currentPageId = null
            return@LaunchedEffect
        }
        // 仅在 currentPageId 为 null 时自动选择最后一页。
        // 不重置非 null 但暂未出现在列表中的 ID——这可能是刚创建、
        // 尚未通过 Flow 传播的新页面，重置会导致跳回第一页。
        if (currentPageId == null) {
            currentPageId = pages.lastOrNull()?.id
        }
    }

    // 检测当前页被删除（如 Agent 工具调用）并切换到相邻页。
    // 通过对比前后 pages 列表区分"被删除"和"尚未传播的新页面"。
    var prevPages by remember { mutableStateOf(pages) }
    LaunchedEffect(pages) {
        val cur = currentPageId
        if (cur != null && pages.isNotEmpty()) {
            val inCurrent = pages.any { it.id == cur }
            val inPrev = prevPages.any { it.id == cur }
            if (!inCurrent && inPrev) {
                // 当前页已被删除，切换到同位置的相邻页
                val prevIndex = prevPages.indexOfFirst { it.id == cur }
                currentPageId = pages.getOrNull(prevIndex)?.id
                    ?: pages.getOrNull((prevIndex - 1).coerceAtLeast(0))?.id
                    ?: pages.lastOrNull()?.id
            }
        }
        prevPages = pages
    }

    // 记忆上次打开的页面
    LaunchedEffect(currentPageId) {
        if (currentPageId != subject.lastOpenedPageId) {
            viewModel.saveLastOpenedPageId(liveSubject.id, currentPageId)
        }
    }

    var showSearch by remember { mutableStateOf(false) }
    var showImagePickerForPage by remember { mutableStateOf<NotebookPage?>(null) }
    var showJumpDialog by remember { mutableStateOf(false) }
    var showMoveDialog by remember { mutableStateOf(false) }
    var chatAnswer by remember { mutableStateOf("") }
    var isChatLoading by remember { mutableStateOf(false) }
    // AI 输入栏自己是否持有焦点。焦点落在笔记正文/标题（或其它输入框）里时，
    // 悬浮栏不跟随键盘上浮，免得抬起来盖住正在编辑的文字。
    var chatBarFocused by remember { mutableStateOf(false) }
    var chatHistory by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var deleteConfirmPage by remember { mutableStateOf<NotebookPage?>(null) }
    var showClearChatConfirm by remember { mutableStateOf(false) }
    var lastCreatedPageId by remember { mutableStateOf<String?>(null) }
    var showIndexEditorPage by remember { mutableStateOf<NotebookPage?>(null) }
    var showExportPdfDialog by remember { mutableStateOf(false) }
    var showClipboardTooLargeDialog by remember { mutableStateOf(false) }

    var debugCursorY by remember { mutableStateOf(0f) }
    var debugBarTopY by remember { mutableStateOf(0f) }
    var debugBarHeight by remember { mutableStateOf(0f) }
    var debugVpTop by remember { mutableStateOf(0f) }
    var debugVpBottom by remember { mutableStateOf(0f) }
    var debugScrollInfo by remember { mutableStateOf("") }
    // 持久化调试：上次滚动的触发条件、方向、量（保持到下次触发才更新）
    var debugTrigger by remember { mutableStateOf("—") }
    var debugDir by remember { mutableStateOf("—") }
    var debugAmount by remember { mutableStateOf("—") }

    var savedIsPreview by rememberSaveable(subject.id) { mutableStateOf(false) }
    val editorHostState = rememberNotebookPageEditorHostState(
        initialPreview = savedIsPreview,
        resetKey = subject.id
    )
    val imageViewerState = rememberImageViewerState()
    val imagePickerState = rememberImagePickerState()

    // 预览/编辑模式切换时清除陈旧的光标坐标，防止光标跟随逻辑基于旧坐标触发多余滚动。
    LaunchedEffect(editorHostState.isPreview) {
        savedIsPreview = editorHostState.isPreview
        debugCursorY = 0f
    }

    // 跟踪 viewportTop
    LaunchedEffect(editorHostState.scrollViewportTop) {
        debugVpTop = editorHostState.scrollViewportTop
    }

    // 跟踪编辑器可视区底部
    LaunchedEffect(editorHostState.scrollViewportBottom) {
        debugVpBottom = editorHostState.scrollViewportBottom
    }

    // ── 光标跟随：确保光标始终在可视区域内 ──
    val density = LocalDensity.current
    // 信息岛：可见区域几何（键盘弹升、悬浮栏重排）刚发生变化的瞬态帧不做修正，
    // 待其稳定后再统一修正一次，避免与键盘抬升动画逐帧互推。
    var viewportGeometryStable by remember { mutableStateOf(true) }
    LaunchedEffect(debugVpTop, debugVpBottom, debugBarTopY) {
        viewportGeometryStable = false
        delay(150)
        viewportGeometryStable = true
    }
    val minCursorBandPx = with(density) { 48.dp.toPx() }
    LaunchedEffect(
        debugCursorY,
        debugBarTopY,
        debugBarHeight,
        debugVpTop,
        debugVpBottom,
        viewportGeometryStable,
        editorHostState.isScrollInProgress
    ) {
        val margin = with(density) { 4.dp.toPx() }
        val vpTop = debugVpTop
        val barTop = debugBarTopY
        val cursorY = debugCursorY
        if (barTop <= 0f || vpTop <= 0f || cursorY <= 0f) return@LaunchedEffect

        // 滚动动画进行中时跳过修正，避免基于中间帧的坐标触发多余滚动。
        // 动画结束后 isScrollInProgress 变化会重新触发此 effect 进行修正。
        if (editorHostState.isScrollInProgress) return@LaunchedEffect
        if (!viewportGeometryStable) return@LaunchedEffect

        // 可见带 = 编辑器可视区顶部 ~ min(悬浮栏遮挡线, 可视区底部)。
        // 必须同时受可视区底部约束：设备过矮时键盘抬升后可视区极窄，
        // 若仍按悬浮栏位置强行修正，只会把光标在键盘与栏之间来回顶。
        val bandBottom = minOf(barTop - 60f, debugVpBottom)
        // 信息岛：可见高度不足以容纳一行光标时，任何修正都无法让光标稳定停留，
        // 直接放弃修正，避免"下滚撞输入法→反弹上滚"的强烈抖动。
        if (bandBottom - vpTop < minCursorBandPx) return@LaunchedEffect

        if (cursorY > bandBottom + margin) {
            // 光标进入不可见区域（悬浮栏/键盘遮挡）→ 上滚
            val delta = cursorY - bandBottom + margin
            debugTrigger = "cursorBelowBar"
            debugDir = "↓上滚(${delta.toInt()}px)"
            debugAmount = ""
            editorHostState.scrollBy(delta)
        } else if (cursorY < vpTop - margin) {
            // 光标在编辑区上方 → 下滚，落点留在可视区内侧，避免刚好卡回边界再次触发
            val delta = cursorY - vpTop - margin
            debugTrigger = "cursorAboveVp"
            debugDir = "↑下滚(${delta.toInt()}px)"
            debugAmount = ""
            editorHostState.scrollBy(delta)
        }
    }

    val indexEntries = remember(liveSubject.pageIndexEntries) {
        (liveSubject.pageIndexEntries ?: emptyList()).associateBy { it.pageId }
    }

    val dirtyCount = pages.count { it.indexedAt <= 0 || it.updatedAt > it.indexedAt }

    val context = LocalContext.current

    val scope = rememberCoroutineScope()

    // 信息岛：整页正文（可能内联图片 Base64）逐键落库等于反复复制整页、反复写一份修订快照，
    // 页面越大越卡。这里合并成“停手后落一次”：离开笔记时立即落库，导出前等它落完。
    // 作用域不跟随组合销毁——onDispose 里 flush() 之后还得让那次保存跑完。
    val autosaveScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    val pageAutosave = remember(autosaveScope) {
        PageContentAutosave(autosaveScope) { page ->
            viewModel.updatePage(liveSubject.id, page)
        }
    }
    DisposableEffect(pageAutosave) {
        onDispose { pageAutosave.flush() }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            // 信息岛：防抖窗口内最后一次编辑可能还没落库，先取出来合并进导出内容再等它写完
            val pendingPage = pageAutosave.pendingPage
            pageAutosave.flushAndAwait()
            try {
                viewModel.exportSubject(liveSubject.withPendingPage(pendingPage), uri)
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

    val triggerBuildIndex = {
        Toast.makeText(
            context,
            context.getString(R.string.building_index_toast),
            Toast.LENGTH_SHORT
        ).show()
        viewModel.buildPageIndexes(
            subject = liveSubject,
            onComplete = { _, indexedIds ->
                val message = if (indexedIds.isEmpty()) {
                    context.getString(R.string.no_index_needed_toast)
                } else {
                    context.getString(R.string.index_built_toast, indexedIds.size)
                }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            },
            onError = { error ->
                Toast.makeText(
                    context,
                    context.getString(R.string.index_build_failed_toast, error),
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
    }

    val triggerBuildDirectory = {
        Toast.makeText(
            context,
            context.getString(R.string.building_directory_toast),
            Toast.LENGTH_SHORT
        ).show()
        viewModel.buildDirectory(
            subject = liveSubject,
            onComplete = { directory ->
                Toast.makeText(context, context.getString(R.string.directory_built_toast), Toast.LENGTH_SHORT).show()
            },
            onError = { error ->
                Toast.makeText(
                    context,
                    context.getString(R.string.directory_build_failed_toast, error),
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
    }

    Scaffold(
        // 信息岛：内容全屏绘制到系统导航栏之下，导航栏不再占据独立底栏。
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            NotebookSubjectTopBar(
                title = liveSubject.title,
                isPreview = editorHostState.isPreview,
                isPagesEmpty = pages.isEmpty(),
                onBack = onBack,
                onTogglePreview = { editorHostState.setPreview(it) },
                onSearch = { showSearch = true },
                onBuildIndex = triggerBuildIndex,
                onBuildDirectory = triggerBuildDirectory,
                onExport = { exportLauncher.launch(viewModel.buildExportFileName(liveSubject.title)) },
                onExportPdf = { if (pages.isNotEmpty()) showExportPdfDialog = true },
                onCopyToClipboard = {
                    scope.launch {
                        val pendingPage = pageAutosave.pendingPage
                        pageAutosave.flushAndAwait()
                        try {
                            val encoded = viewModel.exportSubjectToText(liveSubject.withPendingPage(pendingPage))
                            if (encoded.length > CLIPBOARD_SIZE_LIMIT) {
                                showClipboardTooLargeDialog = true
                                return@launch
                            }
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText(liveSubject.title, encoded))
                            Toast.makeText(context, context.getString(R.string.copy_success), Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) {
                            e.printStackTrace()
                            Toast.makeText(context, context.getString(R.string.copy_failed), Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onUndoEdit = {
                    viewModel.undoLastEdit { undone ->
                        val msg = if (undone) R.string.undone else R.string.nothing_to_undo
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                },
                horizontalSwipeAction = uiState.settings.horizontalSwipeAction,
                onHorizontalSwipeActionChange = { action ->
                    viewModel.saveSettings(uiState.settings.copy(horizontalSwipeAction = action))
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            NotebookPageToolbar(
                currentPage = currentPage,
                currentPageIndex = currentPageIndex,
                pagesSize = pages.size,
                dirtyCount = dirtyCount,
                isProcessing = uiState.isProcessing,
                onSave = {
                    currentPage?.let { page ->
                        // 信息岛：手点保存要落防抖窗口内的最新编辑。直接写 currentPage 的话，
                        // 数据库里的旧正文会把刚输入还没落库的内容盖回去。
                        val pending = pageAutosave.pendingPage?.takeIf { it.id == page.id }
                        if (pending != null) pageAutosave.flush() else viewModel.updatePage(liveSubject.id, page)
                        Toast.makeText(context, R.string.page_saved, Toast.LENGTH_SHORT).show()
                    }
                },
                onBuildIndex = triggerBuildIndex,
                onJumpToPage = { showJumpDialog = true },
                onEditPagePosition = {
                    showMoveDialog = true
                },
                onPrevPage = {
                    val prev = pages.getOrNull(currentPageIndex - 1)
                    if (prev != null) currentPageId = prev.id
                },
                onNextPage = {
                    val next = pages.getOrNull(currentPageIndex + 1)
                    if (next != null) currentPageId = next.id
                },
                onAddPage = {
                    viewModel.addPage(liveSubject.id) { page ->
                        currentPageId = page.id
                        lastCreatedPageId = page.id
                        // 新建页面时回到编辑模式，便于立即输入
                        editorHostState.setPreview(false)
                    }
                },
                onUndo = editorHostState.onUndo,
                onRedo = editorHostState.onRedo,
                canUndo = editorHostState.canUndo,
                canRedo = editorHostState.canRedo,
                onAddImage = { currentPage?.let { showImagePickerForPage = it } },
                onEditIndex = { currentPage?.let { showIndexEditorPage = it } },
                onGenerateIndex = triggerBuildIndex,
                onDelete = { currentPage?.let { deleteConfirmPage = it } }
            )
            Box(modifier = Modifier.weight(1f)) {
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
                FloatingInputContainer(
                    bottomOffset = 16.dp,
                    horizontalMargin = 24.dp,
                    // 只有 AI 输入框自己拿着焦点时才跟随键盘上浮；焦点在笔记里时留在底部，
                    // 让出屏幕高度给正在编辑的内容。
                    followIme = chatBarFocused,
                    floatingBar = {
                        PageChatBar(
                        targetTitle = currentPage?.title?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.unnamed_page),
                        targetContent = currentPage?.content ?: "",
                        noteTitle = liveSubject.title,
                        // 信息岛：聊天栏只需要「整本是否有内容」，不可在组合期拼接整本正文
                        // （PDF 笔记的页面正文是 Base64 图片，拼接可达数十 MB，直接 OOM）。
                        noteContentAvailable = liveSubject.pages.orEmpty().isNotEmpty() ||
                            liveSubject.aggregatedNote.isNotBlank() ||
                            liveSubject.fragments.isNotEmpty() ||
                            liveSubject.todoItems.isNotEmpty(),
                        enableScopeToggle = true,
                        conversationHistory = chatHistory,
                        currentAnswer = chatAnswer,
                        isLoading = isChatLoading,
                        onSend = { question, mode, scope ->
                            if (mode == ChatMode.AGENT) {
                                chatAnswer = ""
                                isChatLoading = true
                                viewModel.chatWithAgent(
                                    subjectId = liveSubject.id,
                                    question = question,
                                    conversationHistory = chatHistory,
                                    onToken = { token -> chatAnswer += token },
                                    onComplete = { answer ->
                                        chatHistory = chatHistory + Pair(question, answer)
                                        chatAnswer = ""
                                        isChatLoading = false
                                    },
                                    onError = { error ->
                                        chatAnswer = "请求失败: $error"
                                        isChatLoading = false
                                    }
                                )
                                return@PageChatBar
                            }
                            // ASK 模式：根据范围选择内容源
                            if (scope == ChatScope.NOTE) {
                                chatAnswer = ""
                                isChatLoading = true
                                viewModel.chatWithNote(
                                    subject = liveSubject,
                                    question = question,
                                    conversationHistory = chatHistory,
                                    onToken = { token -> chatAnswer += token },
                                    onComplete = { answer ->
                                        chatHistory = chatHistory + Pair(question, answer)
                                        chatAnswer = ""
                                        isChatLoading = false
                                    },
                                    onError = { error ->
                                        chatAnswer = "请求失败: $error"
                                        isChatLoading = false
                                    }
                                )
                            } else {
                                val page = currentPage ?: return@PageChatBar
                                chatAnswer = ""
                                isChatLoading = true
                                viewModel.chatWithPage(
                                    page = page,
                                    question = question,
                                    conversationHistory = chatHistory,
                                    onToken = { token -> chatAnswer += token },
                                    onComplete = { answer ->
                                        chatHistory = chatHistory + Pair(question, answer)
                                        chatAnswer = ""
                                        isChatLoading = false
                                    },
                                    onError = { error ->
                                        chatAnswer = "请求失败: $error"
                                        isChatLoading = false
                                    }
                                )
                            }
                        },
                        onClearHistory = {
                            showClearChatConfirm = true
                        },
                        onCollapsedTopYChange = { debugBarTopY = it },
                        onInputFocusChange = { chatBarFocused = it },
                        onBarLayoutChange = { top, height ->
                            debugBarTopY = top
                            debugBarHeight = height
                        }
                    )
                },
                content = {
                    if (pages.isEmpty()) {
                        EmptyPagesState()
                    } else {
                        val page = currentPage ?: return@FloatingInputContainer
                        NotebookEditorArea(
                            page = page,
                            pages = pages,
                            currentPageIndex = currentPageIndex,
                            swipeAction = uiState.settings.horizontalSwipeAction,
                            editorHostState = editorHostState,
                            lastCreatedPageId = lastCreatedPageId,
                            onUpdate = { updated ->
                                // 信息岛：详情流没给出真实正文前不落库。首页列表带进来的是页面摘要
                                // （content 恒为空），这时写回去等于把整页正文清空。
                                if (fullSubject != null) pageAutosave.submit(updated)
                            },
                            onPageChange = { pageId -> currentPageId = pageId },
                            onCursorYChange = { debugCursorY = it },
                            onDebugInfo = { debugScrollInfo = it },
                            onImageClick = { _, ordinal ->
                                currentPageId?.let { pageId ->
                                    imageViewerState.open(pageId, ordinal)
                                }
                            }
                        )
                    }
                }
            )
            }
        }
    }

    ImageViewerHost(state = imageViewerState, pages = pages)

    if (showSearch) {
        IndexSearchPanel(
            onSearch = { query ->
                viewModel.searchPages(query, liveSubject)
            },
            onSelectPage = { pageId ->
                currentPageId = pageId
            },
            onClose = { showSearch = false }
        )
    }

    if (showExportPdfDialog) {
        ExportPdfRangeDialog(
            pageCount = pages.size,
            currentPageNumber = (currentPageIndex + 1).coerceAtLeast(1),
            onDismiss = { showExportPdfDialog = false },
            onConfirm = { indices, forceWhite ->
                showExportPdfDialog = false
                val selected = indices.mapNotNull { pages.getOrNull(it) }
                if (selected.isEmpty()) {
                    Toast.makeText(context, R.string.export_pdf_range_invalid, Toast.LENGTH_SHORT).show()
                    return@ExportPdfRangeDialog
                }
                val docTitle = liveSubject.title.takeIf { it.isNotBlank() }
                    ?: selected.first().title
                val sections = selected.mapIndexed { idx, page ->
                    val title = page.title.takeIf { it.isNotBlank() }
                        ?: "Page ${idx + 1}"
                    MarkdownPdfExporter.Section(title = title, markdown = page.content)
                }
                MarkdownPdfExporter.exportSectionsToPdf(
                    context = context,
                    docTitle = docTitle,
                    sections = sections,
                    forcePrintWhite = forceWhite,
                    onError = {
                        Toast.makeText(
                            context,
                            R.string.export_pdf_failed,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            }
        )
    }

    if (showJumpDialog) {
        JumpPageDialog(
            pageCount = pages.size,
            onJump = { index -> currentPageId = pages[index].id },
            onDismiss = { showJumpDialog = false }
        )
    }

    if (showMoveDialog) {
        MovePageDialog(
            pageCount = pages.size,
            onMove = { index ->
                val page = currentPage
                if (page != null && index != currentPageIndex) {
                    viewModel.movePage(liveSubject.id, page.id, index)
                }
            },
            onDismiss = { showMoveDialog = false }
        )
    }

    showImagePickerForPage?.let { page ->
        val base = currentPage ?: page
        // 信息岛：以“最新编辑后的正文”为插入基线，否则防抖窗口内刚输入的内容会被这次写回盖掉
        val target = pageAutosave.pendingPage?.takeIf { it.id == base.id } ?: base
        // 信息岛：按页面剩余空间决定压缩目标，避免单张大图把整页顶到上限而插不进去
        val remainingChars = (MAX_NOTEBOOK_PAGE_CONTENT_CHARS - target.content.length - 64).coerceAtLeast(0)
        // base64 字符数约为压缩后字节数的 4/3；页面快满时哪怕压到很小也先尝试插入
        val maxImageBytes = (remainingChars * 3 / 4).coerceIn(24_000, ImageDataUri.DEFAULT_MAX_BYTES)
        PageImagePicker(
            state = imagePickerState,
            maxImageBytes = maxImageBytes,
            onImagePicked = { base64 ->
                if (fullSubject == null) {
                    // 信息岛：详情流未就绪时正文不可信（列表摘要的 content 恒为空），写回等于清空整页
                    Toast.makeText(
                        context,
                        context.getString(R.string.notebook_content_not_ready),
                        Toast.LENGTH_SHORT
                    ).show()
                    showImagePickerForPage = null
                    return@PageImagePicker
                }
                val cursor = editorHostState.cursorPosition.coerceIn(0, target.content.length)
                val before = target.content.take(cursor)
                val after = target.content.drop(cursor)
                val prefix = if (before.isEmpty() || before.endsWith("\n")) "" else "\n"
                val suffix = if (after.isEmpty() || after.startsWith("\n")) "" else "\n"
                val markdownImage = "$prefix![图片]($base64)$suffix"
                val updatedContent = before + markdownImage + after
                if (updatedContent.length > MAX_NOTEBOOK_PAGE_CONTENT_CHARS) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.page_content_too_large_for_image),
                        Toast.LENGTH_SHORT
                    ).show()
                    showImagePickerForPage = null
                    return@PageImagePicker
                }
                val updated = target.copy(
                    content = updatedContent,
                    updatedAt = System.currentTimeMillis()
                )
                viewModel.updatePage(liveSubject.id, updated)
                // 信息岛：target 已含防抖窗口内的编辑，清掉待写，否则旧正文稍后落库会把这张图冲掉
                pageAutosave.discardPending()
                showImagePickerForPage = null
            },
            onDismiss = { showImagePickerForPage = null }
        )
    }

    showIndexEditorPage?.let { page ->
        val entry = indexEntries[page.id]
            ?: PageIndexEntry(
                pageId = page.id,
                title = page.title,
                keywords = emptyList(),
                summary = ""
            )
        PageIndexEditorDialog(
            entry = entry,
            onDismiss = { showIndexEditorPage = null },
            onConfirm = { updated ->
                viewModel.updatePageIndexEntry(liveSubject.id, page.id, updated)
                showIndexEditorPage = null
            }
        )
    }

    deleteConfirmPage?.let { page ->
        DeleteConfirmDialog(
            title = stringResource(R.string.delete_page),
            text = stringResource(
                R.string.delete_page_confirm,
                page.title.ifBlank { stringResource(R.string.unnamed_page) }
            ),
            onConfirm = {
                val deletedIndex = pages.indexOfFirst { it.id == page.id }
                val nextPage = pages.getOrNull(deletedIndex + 1)
                    ?: pages.getOrNull(deletedIndex - 1)
                currentPageId = nextPage?.id
                viewModel.deletePage(liveSubject.id, page.id)
                deleteConfirmPage = null
            },
            onDismiss = { deleteConfirmPage = null }
        )
    }

    if (showClearChatConfirm) {
        DeleteConfirmDialog(
            title = stringResource(R.string.cd_clear_history),
            text = stringResource(R.string.clear_chat_history_confirm),
            confirmText = stringResource(R.string.clear),
            onConfirm = {
                chatHistory = emptyList()
                chatAnswer = ""
                showClearChatConfirm = false
            },
            onDismiss = { showClearChatConfirm = false }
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
