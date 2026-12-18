package com.lingji.app.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material3.Button
import com.lingji.app.ui.components.DropdownMenu
import com.lingji.app.ui.components.DropdownMenuItem
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.lingji.app.R
import com.lingji.app.data.file.SubjectImportResult
import com.lingji.app.data.reminder.TodoReminderLanding
import com.lingji.app.domain.model.Folder
import com.lingji.app.domain.model.HomeItem
import com.lingji.app.domain.model.HomePageMode
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.model.TodoRepeat
import com.lingji.app.domain.provider.ProviderRegistry
import com.lingji.app.ui.chat.HomeChatBar
import com.lingji.app.ui.chat.HomeChatSheet
import com.lingji.app.ui.chat.LingentPage
import com.lingji.app.ui.components.ClipboardTooLargeDialog
import com.lingji.app.ui.components.ChatMode
import com.lingji.app.ui.components.DeleteConfirmDialog
import com.lingji.app.ui.components.DragResult
import com.lingji.app.ui.components.DragState
import com.lingji.app.ui.components.applyDragResult
import com.lingji.app.ui.components.FolderCard
import com.lingji.app.ui.components.GlassOutlinedTextField
import com.lingji.app.ui.components.handleGridDragHitTest
import com.lingji.app.ui.components.LingjiDialog
import com.lingji.app.ui.components.LingjiDialogConfirmButton
import com.lingji.app.ui.components.LingjiDialogDismissButton
import com.lingji.app.ui.components.SubjectCard
import com.lingji.app.ui.components.SubjectCardMinHeight
import com.lingji.app.ui.components.mouseDragPageSwitch
import kotlinx.coroutines.launch
import com.lingji.app.ui.components.TimeDisplay
import com.lingji.app.ui.components.TodoRepeatDialog
import com.lingji.app.ui.components.arrowKeyFocusGuard
import com.lingji.app.ui.theme.NotoSerifCJKsc
import com.lingji.app.ui.viewmodel.ImpressionViewModel
import com.lingji.app.ui.viewmodel.SubjectViewModel
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.haze
import dev.chrisbanes.haze.hazeChild

private const val CLIPBOARD_SIZE_LIMIT = 100_000

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubjectGalleryScreen(
    viewModel: SubjectViewModel,
    onSubjectClick: (String) -> Unit,
    onFolderClick: (String) -> Unit = {},
    onOpenSettings: () -> Unit,
    openNoticeConversation: String? = null,
    onNoticeConversationConsumed: () -> Unit = {},
    /** 信息岛：点待办提醒通知进来——跳到聚合页并定位到对应分区/条目。 */
    openTodoReminder: TodoReminderLanding? = null,
    onTodoReminderConsumed: () -> Unit = {},
    impressionViewModel: ImpressionViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val impression by impressionViewModel.impression.collectAsState()
    LaunchedEffect(Unit) { impressionViewModel.load() }
    // 三页重构：Lingent(0) | 笔记列表(1) | 聚合(2)。pagerState 提升到顶层，
    // 通知直达 / 系统分享等场景需要从 ViewModel 事件触发跳页。
    val pagerState = rememberPagerState(
        initialPage = when (uiState.settings.homePageMode) {
            HomePageMode.LINGENT -> 0
            HomePageMode.AGGREGATION -> 2
            HomePageMode.CARD_LIST -> 1
        },
        pageCount = { 3 }
    )
    // 输入附件提升到 pager 之外，滑出 Lingent 页再回来不丢图。
    var lingentImages by remember { mutableStateOf<List<String>>(emptyList()) }
    // 信息岛：点助理通知直达 Lingent 页对应的主动会话
    LaunchedEffect(openNoticeConversation) {
        val conversationId = openNoticeConversation ?: return@LaunchedEffect
        viewModel.openNoticeConversationChat(conversationId)
        pagerState.scrollToPage(0)
        onNoticeConversationConsumed()
    }
    // 信息岛：点待办提醒通知落到聚合页（pager 第 2 页），分区内的滚动由聚合页完成。
    LaunchedEffect(openTodoReminder) {
        val landing = openTodoReminder ?: return@LaunchedEffect
        pagerState.scrollToPage(2)
        viewModel.requestAggregationFocus(landing.section, landing.itemId)
        onTodoReminderConsumed()
    }
    // ViewModel 请求跳转 Lingent 页（分享接力等）
    LaunchedEffect(uiState.lingentNavRequest) {
        if (uiState.lingentNavRequest > 0) {
            pagerState.animateScrollToPage(0)
            viewModel.consumeLingentNavRequest()
        }
    }
    // 碎片面板只属于笔记列表页；切到 Lingent/聚合时自动收起，避免遮挡跳转后的内容。
    LaunchedEffect(pagerState.currentPage, uiState.unreadProactiveCount) {
        if (pagerState.currentPage == 0) viewModel.markLingentVisible()
        if (pagerState.currentPage != 1 && uiState.homeChatExpanded) {
            viewModel.toggleHomeChat()
        }
    }
    var showAddDialog by remember { mutableStateOf(false) }
    // 信息岛：待创建的待办标题，确定重复规则后才真正写入
    var pendingTodoCreate by remember { mutableStateOf<String?>(null) }
    var renameSubjectId by remember { mutableStateOf<String?>(null) }
    var renameDefault by remember { mutableStateOf("") }
    var showImportDialog by remember { mutableStateOf(false) }
    var importDialogText by remember { mutableStateOf("") }
    var showImportMenu by remember { mutableStateOf(false) }
    var showClipboardTooLargeDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hazeState = remember { HazeState() }
    val dragState = remember { DragState() }
    var containerCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var showAddFolderDialog by remember { mutableStateOf(false) }
    var renameFolderId by remember { mutableStateOf<String?>(null) }
    var renameFolderDefault by remember { mutableStateOf("") }
    var deleteFolderId by remember { mutableStateOf<String?>(null) }
    var dissolveFolderId by remember { mutableStateOf<String?>(null) }
    val gridState = rememberLazyGridState()
    // 网格间距（像素），用于把插入标记画在两列 / 两行之间的间隙中央。
    val dragGapPx = with(LocalDensity.current) { 16.dp.toPx() }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            when (val result = viewModel.importSubject(uri)) {
                is SubjectImportResult.Success -> {
                    val message = if (result.pageCount > 0) {
                        context.getString(R.string.pdf_import_success, result.pageCount)
                    } else {
                        context.getString(R.string.import_success)
                    }
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
                is SubjectImportResult.Failure -> {
                    Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    var exportSubject by remember { mutableStateOf<Subject?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val subject = exportSubject ?: return@rememberLauncherForActivityResult
        exportSubject = null
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            try {
                viewModel.exportSubject(subject, uri)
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

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .haze(hazeState),
        // 信息岛：内容全屏绘制到系统导航栏之下，导航栏不再占据独立底栏。
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                // 信息岛：标题栏默认 64dp，40sp 标题用不到这么多，压到 48dp 让出正文空间
                modifier = Modifier
                    .statusBarsPadding()
                    .height(48.dp),
                title = {
                    Text(
                        text = stringResource(R.string.gallery_title),
                        style = MaterialTheme.typography.headlineLarge.copy(
                            fontFamily = NotoSerifCJKsc,
                            fontSize = 36.sp,
                            letterSpacing = (-0.03).sp
                        )
                    )
                },
                actions = {
                    TimeDisplay(
                        modifier = Modifier.padding(end = 8.dp),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Box {
                        TextButton(onClick = { showImportMenu = true }) {
                            Text(stringResource(R.string.import_label))
                        }
                        DropdownMenu(
                            expanded = showImportMenu,
                            onDismissRequest = { showImportMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.import_ling_file)) },
                                onClick = {
                                    showImportMenu = false
                                    importLauncher.launch(arrayOf("*/*"))
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.FileOpen,
                                        contentDescription = null
                                    )
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.import_pdf_file)) },
                                onClick = {
                                    showImportMenu = false
                                    importLauncher.launch(arrayOf("application/pdf"))
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.PictureAsPdf,
                                        contentDescription = null
                                    )
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.import_from_clipboard)) },
                                onClick = {
                                    showImportMenu = false
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                                    scope.launch {
                                        val ok = if (text.isNullOrBlank()) {
                                            false
                                        } else {
                                            viewModel.importSubject(text)
                                        }
                                        when {
                                            text.isNullOrBlank() -> {
                                                Toast.makeText(
                                                    context,
                                                    context.getString(R.string.clipboard_empty),
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                            ok -> {
                                                Toast.makeText(
                                                    context,
                                                    context.getString(R.string.import_success),
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                            else -> {
                                                importDialogText = text
                                                showImportDialog = true
                                            }
                                        }
                                    }
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.ContentPaste,
                                        contentDescription = null
                                    )
                                }
                            )
                        }
                    }
                    TextButton(onClick = onOpenSettings) {
                        Text(stringResource(R.string.settings_title))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .onGloballyPositioned { containerCoords = it }
        ) {
            // 设置里的默认落地页变化时跳转；手动左右滑动不回写设置。
            // 信息岛：只在设置值真正变化时跳转——pagerState 会随返回栈恢复当前页，
            // 若每次重组都按设置强制跳页，从笔记返回时会被拽回默认页（例如聚合页进笔记却回到卡片页）。
            var appliedHomePageMode by rememberSaveable {
                mutableStateOf(uiState.settings.homePageMode)
            }
            // 信息岛：本次进程内是否已经做过一次默认落地页纠正（第一次为冷启动恢复，不播动画）
            var hasAppliedHomePageMode by rememberSaveable { mutableStateOf(false) }
            LaunchedEffect(uiState.settings.homePageMode) {
                val mode = uiState.settings.homePageMode
                if (mode == appliedHomePageMode) return@LaunchedEffect
                appliedHomePageMode = mode
                val target = when (mode) {
                    HomePageMode.LINGENT -> 0
                    HomePageMode.AGGREGATION -> 2
                    HomePageMode.CARD_LIST -> 1
                }
                if (pagerState.currentPage == target && pagerState.currentPageOffsetFraction == 0f) {
                    return@LaunchedEffect
                }
                // 信息岛：冷启动时设置尚未读库完成，首帧先按默认值落到卡片页，
                // 随后这次「滑到聚合页」的动画一旦被打断（首帧布局、窗口切换等），
                // Pager 不会自动吸附，首页会永久停在两页之间（左边露出卡片页、右边聚合页被切掉）。
                // 因此启动阶段的这次纠正改用瞬时定位；只有设置里真正改动默认落地页时才播放动画。
                if (hasAppliedHomePageMode) {
                    pagerState.animateScrollToPage(target)
                } else {
                    pagerState.scrollToPage(target)
                }
                hasAppliedHomePageMode = true
            }
            // 信息岛：兜底自愈——程序化滚动或手势被意外中断时 Pager 会停在半页且不再吸附，
            // 空闲后若偏移量不为整页就吸附回最近的整页，避免首页长期卡在两页之间。
            LaunchedEffect(pagerState) {
                snapshotFlow { pagerState.isScrollInProgress }.collect { scrolling ->
                    if (!scrolling && pagerState.currentPageOffsetFraction != 0f) {
                        pagerState.scrollToPage(pagerState.currentPage)
                    }
                }
            }
            // 三页切换胶囊放在 pager 之上、单独占据一条头部区域：
            // 之前浮在内容上方会压住第一排笔记，现在让页面内容从胶囊下方开始排布。
            Column(modifier = Modifier.fillMaxSize()) {
                PageSwitcher(
                    labels = listOf(
                        stringResource(R.string.page_lingent),
                        stringResource(R.string.page_note_list),
                        stringResource(R.string.page_aggregation)
                    ),
                    selectedIndex = pagerState.currentPage,
                    unreadProactiveCount = uiState.unreadProactiveCount,
                    onSelect = { index -> scope.launch { pagerState.animateScrollToPage(index) } }
                )
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clipToBounds()
                        .mouseDragPageSwitch(pagerState, rememberCoroutineScope())
                ) { page ->
                    if (page == 0) {
                        LingentPage(
                            messages = uiState.homeMessages,
                            streamLine = uiState.homeStreamLine,
                            streamThinkingMillis = uiState.homeThinkingMillis,
                            isLoading = uiState.homeIsLoading,
                            conversations = uiState.homeConversations,
                            currentConversationId = uiState.homeCurrentConversationId,
                            errorMessage = uiState.aiErrorMessage,
                            supportsVision = ProviderRegistry.supportsVision(uiState.settings.provider, uiState.settings.modelName),
                            selectedImages = lingentImages,
                            onImagesChange = { lingentImages = it },
                            onSend = { text, images, onPersisted ->
                                viewModel.sendHomeMessage(text, images, onMessagePersisted = onPersisted)
                            },
                            onNewConversation = { viewModel.startNewConversation() },
                            onLoadConversation = { viewModel.loadConversation(it) },
                            onDeleteConversation = { viewModel.deleteConversation(it) },
                            onLoadConversations = { viewModel.loadHomeConversations() },
                            onExportConversation = { uri, onResult ->
                                viewModel.exportCurrentConversation(uri, onResult)
                            },
                            onEditMessage = { id, text -> viewModel.editUserMessage(id, text) },
                            onDeleteMessage = { viewModel.deleteMessageSubtree(it) },
                            onRetryMessage = { viewModel.retryAssistantMessage(it) },
                            onSwitchVersion = { id, delta -> viewModel.switchMessageVersion(id, delta) },
                            onMarkNotUrgent = { viewModel.markNotUrgent(it) },
                            impression = impression,
                            onDismissImpression = { impressionViewModel.dismiss() },
                            onCorrectImpression = { impressionViewModel.correct(it) }
                        )
                    } else if (page == 1) {
                        // 临时代办的载体笔记不进笔记列表，判断"首页有没有东西"时要排除它。
                        if (uiState.visibleSubjects.isEmpty() && uiState.folders.isEmpty()) {
                            EmptySubjectState(onCreate = { showAddDialog = true })
                        } else {
                            // 信息岛：网格与拖拽浮层必须放进同一个 Box，
                            // 否则 Pager 页面只放置首个根节点，浮层/插入标记不会显示。
                            Box(modifier = Modifier.fillMaxSize()) {
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(160.dp),
                                state = gridState,
                                // 底部预留悬浮对话胶囊的高度，使最后一排笔记可滚动到其上方。
                                contentPadding = PaddingValues(
                                    start = 16.dp,
                                    end = 16.dp,
                                    top = 16.dp,
                                    bottom = 100.dp
                                ),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                item(key = "__add__") {
                                    AddSubjectCard(
                                        onAdd = { title, type, _ ->
                                            // 信息岛：待办必须先在创建流程中确定重复规则，确定后才真正创建
                                            if (type == SubjectType.TODO) {
                                                pendingTodoCreate = title
                                            } else {
                                                viewModel.addSubject(title, type)
                                            }
                                        },
                                        onCreateFolder = { name -> viewModel.createFolder(name) }
                                    )
                                }
                                items(uiState.homeItems, key = { item ->
                                    when (item) {
                                        is HomeItem.FolderItem -> "folder_${item.folder.id}"
                                        is HomeItem.NoteItem -> "note_${item.subject.id}"
                                    }
                                }) { homeItem ->
                                    when (homeItem) {
                                        is HomeItem.FolderItem -> {
                                            val isDropTarget = dragState.dropTargetFolderId == homeItem.folder.id
                                            val isDragging = dragState.draggedItem is HomeItem.FolderItem &&
                                                (dragState.draggedItem as HomeItem.FolderItem).folder.id == homeItem.folder.id
                                            FolderCard(
                                                folder = homeItem.folder,
                                                noteCount = homeItem.noteCount,
                                                subfolderCount = homeItem.subfolderCount,
                                                onClick = { onFolderClick(homeItem.folder.id) },
                                                onLongClick = { },
                                                onRename = {
                                                    renameFolderId = homeItem.folder.id
                                                    renameFolderDefault = homeItem.folder.name
                                                },
                                                onDelete = { deleteFolderId = homeItem.folder.id },
                                                onDissolve = { dissolveFolderId = homeItem.folder.id },
                                                isDropTarget = isDropTarget,
                                                onDragStart = { offset, grab ->
                                                    dragState.startDrag(homeItem, offset, grab)
                                                },
                                                onDrag = { dragAmount ->
                                                    dragState.updateDrag(dragAmount)
                                                    val containerPos = containerCoords?.positionInRoot() ?: Offset.Zero
                                                    val globalPos = dragState.dragStartPos + dragState.dragOffset - containerPos
                                                    handleGridDragHitTest(
                                                        position = globalPos,
                                                        gridState = gridState,
                                                        itemCount = uiState.homeItems.size,
                                                        dragState = dragState,
                                                        canDropInto = { folderId ->
                                                            when (val dragged = dragState.draggedItem) {
                                                                is HomeItem.FolderItem -> uiState.canMoveFolderInto(
                                                                    dragged.folder.id,
                                                                    folderId
                                                                )
                                                                else -> true
                                                            }
                                                        },
                                                        gapPx = dragGapPx
                                                    )
                                                },
                                                onDragEnd = {
                                                    val draggedItem = dragState.draggedItem
                                                    val result = dragState.endDrag()
                                                    applyDragResult(
                                                        result = result,
                                                        draggedItem = draggedItem,
                                                        items = uiState.homeItems,
                                                        onMoveToFolder = { item, folderId ->
                                                            when (item) {
                                                                is HomeItem.NoteItem -> viewModel.moveSubjectToFolder(item.subject.id, folderId)
                                                                is HomeItem.FolderItem -> viewModel.moveFolderToFolder(item.folder.id, folderId)
                                                            }
                                                        },
                                                        onReorder = { viewModel.reorderHomeItems(it) }
                                                    )
                                                },
                                                onDragCancel = { dragState.cancelDrag() },
                                                isDragging = isDragging,
                                                isReorderTarget = dragState.reorderHoverId == homeItem.folder.id
                                            )
                                        }
                                        is HomeItem.NoteItem -> {
                                            val subject = homeItem.subject
                                            val isDragging = dragState.draggedItem is HomeItem.NoteItem &&
                                                (dragState.draggedItem as HomeItem.NoteItem).subject.id == subject.id
                                            SubjectCard(
                                                subject = subject,
                                                onClick = { onSubjectClick(subject.id) },
                                                onDelete = { viewModel.deleteSubject(subject.id) },
                                                onRename = {
                                                    renameSubjectId = subject.id
                                                    renameDefault = subject.title
                                                },
                                                onExport = {
                                                    exportSubject = subject
                                                    exportLauncher.launch(viewModel.buildExportFileName(subject.title))
                                                },
                                                onCopyExport = {
                                                    scope.launch {
                                                        try {
                                                            val encoded = viewModel.exportSubjectToText(subject)
                                                            if (encoded.length > CLIPBOARD_SIZE_LIMIT) {
                                                                showClipboardTooLargeDialog = true
                                                            } else {
                                                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(subject.title, encoded))
                                                                Toast.makeText(context, context.getString(R.string.copy_success), Toast.LENGTH_SHORT).show()
                                                            }
                                                        } catch (e: Exception) {
                                                            e.printStackTrace()
                                                            Toast.makeText(context, context.getString(R.string.copy_failed), Toast.LENGTH_SHORT).show()
                                                        }
                                                    }
                                                },
                                                onMoveToTop = { viewModel.moveSubjectToTop(subject.id) },
                                                onMoveUp = { viewModel.moveSubjectUp(subject.id) },
                                                onMoveDown = { viewModel.moveSubjectDown(subject.id) },
                                                canMoveUp = true,
                                                canMoveDown = true,
                                                onDragStart = { offset, grab ->
                                                    dragState.startDrag(homeItem, offset, grab)
                                                },
                                                onDrag = { dragAmount ->
                                                    dragState.updateDrag(dragAmount)
                                                    val containerPos = containerCoords?.positionInRoot() ?: Offset.Zero
                                                    val globalPos = dragState.dragStartPos + dragState.dragOffset - containerPos
                                                    handleGridDragHitTest(
                                                        position = globalPos,
                                                        gridState = gridState,
                                                        itemCount = uiState.homeItems.size,
                                                        dragState = dragState,
                                                        canDropInto = { folderId ->
                                                            when (val dragged = dragState.draggedItem) {
                                                                is HomeItem.FolderItem -> uiState.canMoveFolderInto(
                                                                    dragged.folder.id,
                                                                    folderId
                                                                )
                                                                else -> true
                                                            }
                                                        },
                                                        gapPx = dragGapPx
                                                    )
                                                },
                                                onDragEnd = {
                                                    val draggedItem = dragState.draggedItem
                                                    val result = dragState.endDrag()
                                                    applyDragResult(
                                                        result = result,
                                                        draggedItem = draggedItem,
                                                        items = uiState.homeItems,
                                                        onMoveToFolder = { item, folderId ->
                                                            when (item) {
                                                                is HomeItem.NoteItem -> viewModel.moveSubjectToFolder(item.subject.id, folderId)
                                                                is HomeItem.FolderItem -> viewModel.moveFolderToFolder(item.folder.id, folderId)
                                                            }
                                                        },
                                                        onReorder = { viewModel.reorderHomeItems(it) }
                                                    )
                                                },
                                                onDragCancel = { dragState.cancelDrag() },
                                                isDragging = isDragging,
                                                isReorderTarget = dragState.reorderHoverId == subject.id
                                            )
                                        }
                                    }
                                }
                            }
                            // Drag overlay — floating card following finger + capture touches
                            if (dragState.isDragging && dragState.draggedItem != null) {
                                val draggedTitle = when (val item = dragState.draggedItem) {
                                    is HomeItem.NoteItem -> item.subject.title
                                    is HomeItem.FolderItem -> item.folder.name
                                    null -> ""
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .pointerInput(Unit) {
                                            detectDragGesturesAfterLongPress(
                                                onDragStart = { },
                                                onDrag = { change, _ -> change.consume() },
                                                onDragEnd = { },
                                                onDragCancel = { }
                                            )
                                        }
                                ) {
                                    // 信息岛：插入位置标记——首尾位置同样有标记，横竖屏都可见
                                    dragState.insertionRect?.let { rect ->
                                        Box(
                                            modifier = Modifier
                                                .offset {
                                                    IntOffset(rect.left.toInt(), rect.top.toInt())
                                                }
                                                .size(
                                                    width = with(LocalDensity.current) { rect.width.toDp() },
                                                    height = with(LocalDensity.current) { rect.height.toDp() }
                                                )
                                                .clip(RoundedCornerShape(50))
                                                .background(MaterialTheme.colorScheme.primary)
                                        )
                                    }
                                    Card(
                                        modifier = Modifier
                                            .offset {
                                                val containerPos = containerCoords?.positionInRoot() ?: Offset.Zero
                                                val grab = dragState.dragGrabOffset
                                                IntOffset(
                                                    (dragState.dragStartPos.x + dragState.dragOffset.x - grab.x - containerPos.x).toInt(),
                                                    (dragState.dragStartPos.y + dragState.dragOffset.y - grab.y - containerPos.y).toInt()
                                                )
                                            }
                                            .width(160.dp),
                                        shape = RoundedCornerShape(16.dp),
                                        colors = CardDefaults.cardColors(
                                            // 必须使用不透明容器色：带 alpha 的卡片在提升阴影下会让文字区域
                                            // 透出一块直角白色矩形（文字底色无圆角），实色可完全避免该问题。
                                            containerColor = MaterialTheme.colorScheme.surface
                                        ),
                                        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
                                    ) {
                                        Column(modifier = Modifier.padding(16.dp)) {
                                            Text(
                                                text = draggedTitle,
                                                style = MaterialTheme.typography.titleMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                            }
                        }
                    } else {
                        HomeAggregationPage(
                            subjects = uiState.subjects,
                            fragments = uiState.homeFragments,
                            onTodoClick = onSubjectClick,
                            onTodoComplete = { subjectId, itemId ->
                                viewModel.completeTodoFromAggregation(subjectId, itemId)
                            },
                            onFragmentClick = {
                                // 碎片输入只保留在笔记列表页：跳页并展开碎片面板
                                scope.launch { pagerState.animateScrollToPage(1) }
                                if (!uiState.homeChatExpanded) {
                                    viewModel.toggleHomeChat()
                                }
                            },
                            // 临时代办：条目写进隐藏的待办笔记，增删改与提醒全部在页内完成
                            onTempTodoAdd = { content, enabled, minutes, at ->
                                viewModel.addTempTodo(content, enabled, minutes, at)
                            },
                            onTempTodoToggle = { itemId, done ->
                                viewModel.setTodoItemDone(itemId, done)
                            },
                            onTempTodoUpdate = { itemId, content, enabled, minutes, at ->
                                viewModel.updateTodoItem(itemId, content, enabled, minutes, at)
                            },
                            onTempTodoDelete = { itemId ->
                                viewModel.deleteTodoItem(itemId)
                            },
                            focusRequest = uiState.aggregationFocusRequest,
                            focusSection = uiState.aggregationFocusSection,
                            focusItemId = uiState.aggregationFocusItemId
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddSubjectDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { title, type ->
                showAddDialog = false
                if (type == SubjectType.TODO) {
                    pendingTodoCreate = title
                } else {
                    viewModel.addSubject(title, type)
                }
            },
            onCreateFolder = { name -> viewModel.createFolder(name) }
        )
    }

    // 信息岛：待办创建第二步——重复规则；取消则放弃创建
    pendingTodoCreate?.let { title ->
        TodoRepeatDialog(
            initial = TodoRepeat(),
            onDismiss = { pendingTodoCreate = null },
            onConfirm = { repeat ->
                viewModel.addSubject(title, SubjectType.TODO, todoRepeat = repeat)
                pendingTodoCreate = null
            }
        )
    }

    renameSubjectId?.let { id ->
        var title by remember(id) { mutableStateOf(renameDefault) }
        LingjiDialog(
            onDismissRequest = { renameSubjectId = null },
            title = { Text(stringResource(R.string.rename_subject)) },
            text = {
                GlassOutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.new_title)) },
                    singleLine = true
                )
            },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.save),
                    onClick = {
                        if (title.isNotBlank()) viewModel.renameSubject(id, title)
                        renameSubjectId = null
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = { renameSubjectId = null }
                )
            }
        )
    }

    renameFolderId?.let { id ->
        var name by remember(id) { mutableStateOf(renameFolderDefault) }
        LingjiDialog(
            onDismissRequest = { renameFolderId = null },
            title = { Text(stringResource(R.string.rename)) },
            text = {
                GlassOutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.new_title)) },
                    singleLine = true
                )
            },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.save),
                    onClick = {
                        if (name.isNotBlank()) viewModel.renameFolder(id, name)
                        renameFolderId = null
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = { renameFolderId = null }
                )
            }
        )
    }

    deleteFolderId?.let { id ->
        val folder = uiState.folders.find { it.id == id }
        DeleteConfirmDialog(
            title = stringResource(R.string.delete),
            text = stringResource(R.string.delete_folder_confirm, folder?.name ?: ""),
            onConfirm = {
                viewModel.deleteFolder(id)
                deleteFolderId = null
            },
            onDismiss = { deleteFolderId = null }
        )
    }

    dissolveFolderId?.let { id ->
        val folder = uiState.folders.find { it.id == id }
        DeleteConfirmDialog(
            title = stringResource(R.string.dissolve),
            text = stringResource(R.string.dissolve_folder_confirm, folder?.name ?: ""),
            confirmText = stringResource(R.string.dissolve),
            onConfirm = {
                viewModel.dissolveFolder(id)
                dissolveFolderId = null
            },
            onDismiss = { dissolveFolderId = null }
        )
    }

    if (showImportDialog) {
        var text by remember(importDialogText) { mutableStateOf(importDialogText) }
        LingjiDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text(stringResource(R.string.import_from_clipboard_dialog_title)) },
            text = {
                GlassOutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.import_from_clipboard_dialog_label)) },
                    placeholder = { Text(stringResource(R.string.import_from_clipboard_dialog_hint)) },
                    minLines = 4,
                    maxLines = 8
                )
            },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.import_label),
                    onClick = {
                        scope.launch {
                            val ok = text.isNotBlank() && viewModel.importSubject(text)
                            Toast.makeText(
                                context,
                                if (ok) context.getString(R.string.import_success) else context.getString(R.string.import_failed),
                                Toast.LENGTH_SHORT
                            ).show()
                            if (ok) {
                                showImportDialog = false
                                importDialogText = ""
                            }
                        }
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = { showImportDialog = false }
                )
            }
        )
    }

    if (showClipboardTooLargeDialog) {
        ClipboardTooLargeDialog(onDismiss = { showClipboardTooLargeDialog = false })
    }

    // 碎片输入入口 —— 仅笔记列表页显示；Haze 背景模糊实现毛玻璃效果
    if (pagerState.currentPage == 1) {
    Box(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(24.dp))
            .hazeChild(
                state = hazeState,
                style = HazeStyle(
                    backgroundColor = MaterialTheme.colorScheme.background,
                    tint = HazeTint(Color.White.copy(alpha = 0.22f)),
                    // 大半径均化卡片色块，避免滚动时玻璃亮度脉动观感如闪烁。
                    blurRadius = 48.dp,
                    noiseFactor = 0.15f
                )
            ) {
                // 大半径配合半分辨率采样：降采样空间内等效半径仍足够均化背景，
                // 既消除别名闪烁又避免全分辨率大半径的帧成本。
                inputScale = HazeInputScale.Fixed(0.5f)
            }
    ) {
        HomeChatBar(
            onClick = {
                viewModel.toggleHomeChat()
            },
        )
    }
    }

    AnimatedVisibility(
        visible = uiState.homeChatExpanded,
        enter = slideInVertically(initialOffsetY = { it }),
        exit = slideOutVertically(targetOffsetY = { it }),
        modifier = Modifier.fillMaxSize()
    ) {
        HomeChatSheet(
            fragments = uiState.homeFragments,
            onRecord = viewModel::addHomeFragment,
            onDeleteFragment = viewModel::removeHomeFragment,
            onEditFragment = viewModel::updateHomeFragment,
            onOrganizeFragments = { viewModel.organizeHomeFragments(context.getString(R.string.fragment_planning)) },
            plan = uiState.fragmentPlan,
            archiving = uiState.archivingFragments,
            onConfirmPlan = viewModel::confirmFragmentPlan,
            onDismissPlan = viewModel::dismissFragmentPlan,
            notice = uiState.fragmentNotice,
            onNoticeShown = viewModel::clearFragmentNotice,
            onDismiss = { viewModel.toggleHomeChat() }
        )
    }
    }
}

/**
 * 三页切换胶囊：Lingent | 笔记列表 | 聚合。
 *
 * 与 pagerState 双向同步，可点击切换；放在 pager 上方的独立头部区域，
 * 不再浮在内容之上，避免遮挡第一排笔记。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageSwitcher(
    labels: List<String>,
    selectedIndex: Int,
    unreadProactiveCount: Int,
    onSelect: (Int) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp, bottom = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(percent = 50),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        ) {
            // 信息岛：胶囊高度只贴合高亮区域。Surface(onClick) 默认套用 Material
            // 最小点按尺寸（48dp），会把每颗胶囊强行撑高，容器上下多出一截空白，
            // 这里关闭该约束，容器内边距也一并收到 3dp。
            CompositionLocalProvider(
                LocalMinimumInteractiveComponentSize provides Dp.Unspecified
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(3.dp)
                ) {
                    labels.forEachIndexed { index, label ->
                        val selected = selectedIndex == index
                        Surface(
                            shape = RoundedCornerShape(percent = 50),
                            color = if (selected) MaterialTheme.colorScheme.surface
                                else Color.Transparent,
                            onClick = { onSelect(index) }
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 12.dp, top = 5.dp, bottom = 5.dp)
                                )
                                if (index == 0 && unreadProactiveCount > 0) {
                                    Box(
                                        modifier = Modifier
                                            .padding(start = 5.dp, end = 10.dp)
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.error)
                                    )
                                } else {
                                    Spacer(modifier = Modifier.width(10.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptySubjectState(onCreate: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Default.Book,
            contentDescription = null,
            modifier = Modifier.size(96.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.empty_subjects),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(16.dp))
        Button(onClick = onCreate) {
            Icon(Icons.Default.Add, contentDescription = null)
            Text(stringResource(R.string.new_subject), modifier = Modifier.padding(start = 8.dp))
        }
    }
}

@Composable
fun AddSubjectCard(
    onAdd: (String, SubjectType, String?) -> Unit,
    folderId: String? = null,
    onCreateFolder: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var isCreating by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    // null 表示创建文件夹
    var type by remember { mutableStateOf<SubjectType?>(SubjectType.FRAGMENT) }
    val focusRequester = remember { FocusRequester() }
    val strokeColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)

    LaunchedEffect(isCreating) {
        if (isCreating) focusRequester.requestFocus()
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SubjectCardMinHeight)
            .clip(RoundedCornerShape(16.dp))
            .clickable(
                enabled = !isCreating,
                onClick = { isCreating = true }
            ),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.background
        ),
        border = null
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .dashedBorder(strokeColor),
            contentAlignment = Alignment.Center
        ) {
            // Invisible sizing reference to match the height of regular subject cards
            SubjectCardSizingReference(
                modifier = Modifier.alpha(0f)
            )
            if (isCreating) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    BasicTextField(
                        value = title,
                        onValueChange = { title = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            // 上下键不再把焦点带离新建输入框。
                            .arrowKeyFocusGuard(),
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center
                        ),
                        decorationBox = { innerTextField ->
                            Box {
                                if (title.isBlank()) {
                                    Text(
                                        text = stringResource(
                                            if (type == null) R.string.new_folder_hint else R.string.new_subject_hint
                                        ),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                        modifier = Modifier.fillMaxWidth(),
                                        textAlign = TextAlign.Center
                                    )
                                }
                                innerTextField()
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    TypeDropdown(
                        type = type,
                        onTypeChange = { type = it },
                        folderOption = onCreateFolder != null,
                        onFolderClick = { type = null },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        TextButton(
                            onClick = {
                                isCreating = false
                                title = ""
                                type = SubjectType.FRAGMENT
                            }
                        ) { Text(stringResource(R.string.cancel)) }
                        TextButton(
                            onClick = {
                                if (title.isNotBlank()) {
                                    val selectedType = type
                                    if (selectedType == null) {
                                        onCreateFolder?.invoke(title.trim())
                                    } else {
                                        onAdd(title.trim(), selectedType, folderId)
                                    }
                                    isCreating = false
                                    title = ""
                                    type = SubjectType.FRAGMENT
                                }
                            },
                            enabled = title.isNotBlank()
                        ) { Text(stringResource(R.string.confirm)) }
                    }
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(32.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.new_subject),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                    )
                }
            }
        }
    }
}

@Composable
private fun SubjectCardSizingReference(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp)
    ) {
        Text(
            text = "",
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 4.dp)
        ) {
            Spacer(modifier = Modifier.size(12.dp))
            Text(
                text = "",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(start = 4.dp)
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(modifier = Modifier.size(14.dp))
                Text(
                    text = "",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                // Match the 48.dp minimum touch target of IconButton
                Spacer(modifier = Modifier.size(48.dp))
                Spacer(modifier = Modifier.size(48.dp))
            }
        }
    }
}

@Composable
private fun TypeDropdown(
    type: SubjectType?,
    onTypeChange: (SubjectType) -> Unit,
    modifier: Modifier = Modifier,
    folderOption: Boolean = false,
    onFolderClick: () -> Unit = {}
) {
    var expanded by remember { mutableStateOf(false) }
    var triggerWidth by remember { mutableStateOf(0) }
    val shape = RoundedCornerShape(16.dp)
    val density = LocalDensity.current

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { triggerWidth = it.width }
                .clip(shape)
                .border(1.dp, MaterialTheme.colorScheme.outline, shape)
                .clickable { expanded = true }
                .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(type?.labelRes() ?: R.string.new_folder),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.width(with(density) { triggerWidth.toDp() })
        ) {
            SubjectType.entries.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(option.labelRes()),
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    onClick = {
                        onTypeChange(option)
                        expanded = false
                    },
                    trailingIcon = if (option == type) {
                        {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    } else {
                        null
                    }
                )
            }
            if (folderOption) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(R.string.new_folder),
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    onClick = {
                        onFolderClick()
                        expanded = false
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.CreateNewFolder,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    trailingIcon = if (type == null) {
                        {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    } else {
                        null
                    }
                )
            }
        }
    }
}

private fun SubjectType.labelRes(): Int = when (this) {
    SubjectType.FRAGMENT -> R.string.fragment_mode
    SubjectType.NOTEBOOK -> R.string.notebook_mode
    SubjectType.TODO -> R.string.todo_mode
}

private fun Modifier.dashedBorder(color: androidx.compose.ui.graphics.Color) = drawBehind {
    val strokeWidth = 2.dp.toPx()
    drawRoundRect(
        color = color,
        topLeft = Offset(strokeWidth / 2, strokeWidth / 2),
        size = Size(
            size.width - strokeWidth,
            size.height - strokeWidth
        ),
        style = Stroke(
            width = strokeWidth,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f)
        ),
        cornerRadius = CornerRadius(16.dp.toPx())
    )
}

@Composable
private fun AddSubjectDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, SubjectType) -> Unit,
    onCreateFolder: ((String) -> Unit)? = null
) {
    var title by remember { mutableStateOf("") }
    // null 表示创建文件夹
    var type by remember { mutableStateOf<SubjectType?>(SubjectType.FRAGMENT) }

    LingjiDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.add_subject)) },
        text = {
            Column {
                GlassOutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = {
                        Text(
                            stringResource(
                                if (type == null) R.string.new_folder_hint else R.string.hint_subject_title
                            )
                        )
                    },
                    singleLine = true
                )
                Spacer(modifier = Modifier.height(12.dp))
                TypeDropdown(
                    type = type,
                    onTypeChange = { type = it },
                    folderOption = onCreateFolder != null,
                    onFolderClick = { type = null },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            LingjiDialogConfirmButton(
                text = stringResource(R.string.save),
                enabled = title.isNotBlank(),
                onClick = {
                    val selectedType = type
                    if (selectedType == null) {
                        onCreateFolder?.invoke(title)
                    } else {
                        onConfirm(title, selectedType)
                    }
                    onDismiss()
                }
            )
        },
        dismissButton = {
            LingjiDialogDismissButton(
                text = stringResource(R.string.cancel),
                onClick = onDismiss
            )
        }
    )
}

