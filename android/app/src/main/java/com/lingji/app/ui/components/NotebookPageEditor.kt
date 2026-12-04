package com.lingji.app.ui.components

import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lingji.app.R
import com.lingji.app.domain.model.NotebookPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

private data class PageEditState(val title: String, val content: String)

/** 连续输入合并成一步撤销：整页正文可能内联几十万字节的图片 Base64，逐键存档会复制同一份内容几十遍。 */
private const val UNDO_COALESCE_MILLIS = 800L

/**
 * 将页面内容解析为可编辑的文本段与图片段，按原有顺序混排。
 * internal 是为了让“大正文（整页图片 Base64）不会被当成纯文本反复复制”这一点能进单测。
 */
internal sealed class PageSegment {
    data class Text(val text: String) : PageSegment()
    data class Image(val url: String) : PageSegment()
}

internal fun imageMarkdown(url: String): String = "![图片]($url)"

internal fun parsePageContent(content: String): List<PageSegment> {
    if (content.isEmpty()) return listOf(PageSegment.Text(""))
    val result = mutableListOf<PageSegment>()
    var lastIndex = 0
    NOTEBOOK_IMAGE_REGEX.findAll(content).forEach { match ->
        if (match.range.first > lastIndex) {
            result.add(PageSegment.Text(content.substring(lastIndex, match.range.first)))
        }
        result.add(PageSegment.Image(match.groupValues[1]))
        lastIndex = match.range.last + 1
    }
    if (lastIndex < content.length) {
        result.add(PageSegment.Text(content.substring(lastIndex)))
    } else if (result.lastOrNull() is PageSegment.Image) {
        result.add(PageSegment.Text(""))
    }
    return result
}

internal fun List<PageSegment>.toContent(): String = joinToString("") {
    when (it) {
        is PageSegment.Text -> it.text
        is PageSegment.Image -> imageMarkdown(it.url)
    }
}

private fun List<PageSegment>.offsetBefore(textIndex: Int): Int {
    var offset = 0
    for (i in 0 until textIndex.coerceAtMost(size)) {
        offset += when (val segment = this[i]) {
            is PageSegment.Text -> segment.text.length
            is PageSegment.Image -> imageMarkdown(segment.url).length
        }
    }
    return offset
}

/**
 * 用于将 [NotebookPageEditor] 内部的撤销/重做等操作暴露给外部宿主的状态持有者。
 */
class NotebookPageEditorHostState internal constructor(initialPreview: Boolean = false) {
    var onUndo by mutableStateOf<(() -> Unit)?>(null)
        internal set
    var onRedo by mutableStateOf<(() -> Unit)?>(null)
        internal set
    var canUndo by mutableStateOf(false)
        internal set
    var canRedo by mutableStateOf(false)
        internal set
    var isDirty by mutableStateOf(false)
        internal set
    var isPreview by mutableStateOf(initialPreview)
        internal set
    var cursorPosition by mutableStateOf(0)
        internal set
    var scrollByOp by mutableStateOf<((Float) -> Unit)?>(null)
        internal set
    var scrollViewportTop by mutableStateOf(0f)
        internal set
    var scrollViewportBottom by mutableStateOf(0f)
        internal set
    var isScrollInProgress by mutableStateOf(false)
        internal set

    fun setPreview(value: Boolean) {
        isPreview = value
    }

    fun scrollBy(delta: Float) {
        scrollByOp?.invoke(delta)
    }
}

@Composable
fun rememberNotebookPageEditorHostState(
    initialPreview: Boolean = false,
    resetKey: Any? = Unit
): NotebookPageEditorHostState = remember(resetKey) {
    NotebookPageEditorHostState(initialPreview)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NotebookPageEditor(
    page: NotebookPage,
    onUpdate: (NotebookPage) -> Unit,
    onFocus: () -> Unit,
    autoFocusContent: Boolean = false,
    fillHeight: Boolean = false,
    hostState: NotebookPageEditorHostState = remember { NotebookPageEditorHostState() },
    modifier: Modifier = Modifier,
    onCursorYChange: ((Float) -> Unit)? = null,
    onDebugInfo: ((String) -> Unit)? = null,
    onImageClick: ((String, Int) -> Unit)? = null
) {
    val undoManager = remember(page.id) { UndoManager(PageEditState(page.title, page.content)) }
    val editState = undoManager.value
    val title = editState.title
    val content = editState.content
    val isDirty = page.indexedAt <= 0 || page.updatedAt > page.indexedAt
    val isPreview = hostState.isPreview
    val windowClass = rememberNotebookWindowClass()
    val configuration = LocalConfiguration.current
    val isWindowLandscape = configuration.screenWidthDp > configuration.screenHeightDp

    val segments = remember(content) { parsePageContent(content) }
    val textFieldValues = remember { mutableStateMapOf<Int, TextFieldValue>() }
    var focusedTextIndex by remember { mutableStateOf<Int?>(null) }
    // 按 page.id 重置 FocusRequester，避免翻页时旧 BasicTextField 已卸载、新尚未挂载导致的未初始化崩溃。
    val firstTextFocusRequester = remember(page.id) { FocusRequester() }
    val layoutResults = remember { mutableStateMapOf<Int, TextLayoutResult>() }
    var focusedCoordsY by remember { mutableStateOf(0f) }
    var focusedSelection by remember { mutableStateOf(0) }

    // 当外部传入的页面数据与当前编辑状态不一致时（如从其他端同步），重置历史。
    LaunchedEffect(page.title, page.content) {
        val current = undoManager.value
        if (page.title != current.title || page.content != current.content) {
            undoManager.reset(PageEditState(page.title, page.content))
        }
    }

    // 外部 content 变化时同步各文本段的 TextFieldValue（例如插入图片、撤销/重做后）。
    LaunchedEffect(content) {
        segments.forEachIndexed { index, segment ->
            if (segment is PageSegment.Text) {
                val existing = textFieldValues[index]
                if (existing == null || existing.text != segment.text) {
                    textFieldValues[index] = TextFieldValue(
                        segment.text,
                        selection = TextRange(0)
                    )
                }
            }
        }
    }

    // 将撤销/重做等操作暴露给宿主（如页面上方工具栏）。
    SideEffect {
        hostState.canUndo = undoManager.canUndo
        hostState.canRedo = undoManager.canRedo
        hostState.isDirty = isDirty
        hostState.onUndo = {
            undoManager.undo()?.let { updated ->
                onUpdate(page.copy(title = updated.title, content = updated.content, updatedAt = System.currentTimeMillis()))
            }
        }
        hostState.onRedo = {
            undoManager.redo()?.let { updated ->
                onUpdate(page.copy(title = updated.title, content = updated.content, updatedAt = System.currentTimeMillis()))
            }
        }
        hostState.cursorPosition = focusedTextIndex?.let { index ->
            val offsetBefore = segments.offsetBefore(index)
            val selectionEnd = textFieldValues[index]?.selection?.end ?: 0
            (offsetBefore + selectionEnd).coerceIn(0, content.length)
        } ?: content.length
    }

    // 聚焦段的光标 Y 坐标变化时，通过回调对外汇报。
    // focusedCoordsY <= 0 表示文本段尚未完成定位（如预览切回编辑后首次获焦），
    // 此时跳过汇报，避免光标跟随逻辑基于错误坐标触发多余滚动。
    LaunchedEffect(focusedTextIndex, focusedCoordsY, focusedSelection, layoutResults) {
        val index = focusedTextIndex ?: return@LaunchedEffect
        val layout = layoutResults[index] ?: return@LaunchedEffect
        val value = textFieldValues[index] ?: return@LaunchedEffect
        if (layout.layoutInput.text.text != value.text) return@LaunchedEffect
        if (focusedCoordsY <= 0f) return@LaunchedEffect
        val offset = focusedSelection.coerceIn(0, layout.layoutInput.text.text.length)
        onCursorYChange?.invoke(focusedCoordsY + layout.getCursorRect(offset).top)
    }

    // 失焦（如滚轮滚动、点击空白）后清空对外汇报的光标坐标，
    // 避免宿主持有陈旧坐标继续触发光标保持滚动。
    LaunchedEffect(focusedTextIndex) {
        if (focusedTextIndex == null) onCursorYChange?.invoke(0f)
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .padding(16.dp)
    ) {
        val scrollState = rememberScrollState()
        val scope = rememberCoroutineScope()
        val focusManager = LocalFocusManager.current
        // 标记是否为程序化滚动（光标跟随），与用户手动滚动区分。
        var isProgrammaticScroll by remember { mutableStateOf(false) }
        // 跟踪上一次的 scroll 值，用于判断是否发生用户拖动
        var lastScrollValue by remember { mutableStateOf(0) }
        // 记录焦点被设定的时间，用于抑制获焦后惯性滚动导致的误清除
        var lastFocusTimeMs by remember { mutableStateOf(0L) }
        // 最近一次真实输入（打字/删除）的时间，以及上次测量的最大滚动量。
        // 删除文本会让内容变短、maxValue 变小，系统把 value 夹回去，看起来就像"用户向上滚动"；
        // 长按删除时若把它当成用户拖动去清焦点，删除会中途停住、光标离开输入框。
        var lastTextEditMs by remember { mutableStateOf(0L) }
        var lastMaxScrollValue by remember { mutableStateOf(scrollState.maxValue) }
        // ── 收起输入法后恢复原滚动位置 ──
        // 键盘开始弹出时记录当前滚动值；键盘完全收起后，若期间用户没有主动拖拽滚动，
        // 则平滑滚回该位置。光标跟随产生的程序滚动不影响恢复。
        val density = LocalDensity.current
        val imeVisible = WindowInsets.ime.getBottom(density) > 0
        var scrollViewportHeight by remember { mutableStateOf(0.dp) }
        val effectiveViewportHeight = if (scrollViewportHeight > 0.dp) {
            scrollViewportHeight
        } else {
            maxHeight
        }
        val maxInlineImageWidth = (maxWidth - 24.dp).coerceAtLeast(0.dp)
        var scrollBeforeIme by remember { mutableStateOf<Int?>(null) }
        var userScrolledWhileIme by remember { mutableStateOf(false) }
        // 文本区至少撑满剩余可视空间，保证内容短时也能沉浸在输入栏后方。
        val contentHeight = if (fillHeight) {
            (maxHeight - 80.dp).coerceAtLeast(220.dp)
        } else {
            220.dp
        }

        // ── 调试：监控滚动状态 ──
        var debugMaxHeightDp by remember { mutableStateOf(0f) }
        SideEffect { debugMaxHeightDp = maxHeight.value }
        LaunchedEffect(Unit) {
            snapshotFlow {
                floatArrayOf(
                    scrollState.value.toFloat(), scrollState.maxValue.toFloat(),
                    debugMaxHeightDp,
                    (focusedTextIndex ?: -1).toFloat(),
                    if (scrollState.isScrollInProgress) 1f else 0f
                )
            }.collect { arr ->
                val msg = "scroll=${arr[0].toInt()}/${arr[1].toInt()} maxH=${arr[2].toInt()}dp focus=${arr[3].toInt()} prog=${arr[4].toInt()}"
                onDebugInfo?.invoke(msg)
                Log.d("NbEditorDebug", msg)
            }
        }

        // 将平滑滚动能力暴露给宿主（光标跟随功能）。
        SideEffect {
            hostState.scrollByOp = { delta ->
                scope.launch {
                    // 已到滚动边界时目标值不变，直接放弃，避免光标保持逻辑反复发起无效滚动。
                    val target = (scrollState.value + delta.toInt())
                        .coerceIn(0, scrollState.maxValue)
                    if (target == scrollState.value) return@launch
                    isProgrammaticScroll = true
                    if (abs(delta) > 160f) {
                        // 大跨度修正（如点击远处文本）用动画平滑过渡。
                        Log.d("NbEditorDebug", "scrollBy(anim) delta=$delta target=$target current=${scrollState.value} max=${scrollState.maxValue}")
                        scrollState.animateScrollTo(target)
                    } else {
                        // 打字时的小步跟随直接即时滚动：弹簧动画每次按键都会被打断重启，
                        // 叠加"动画中跳过修正、结束后再补一次"会造成一卡一卡的阶梯感。
                        Log.d("NbEditorDebug", "scrollBy(now) delta=$delta current=${scrollState.value} max=${scrollState.maxValue}")
                        scrollState.scroll { scrollBy(delta) }
                    }
                }
            }
        }

        // 同步滚动状态到宿主，供光标跟随逻辑判断是否跳过修正。
        // 动画结束后重置 isProgrammaticScroll，恢复用户拖拽检测能力。
        LaunchedEffect(scrollState.isScrollInProgress) {
            hostState.isScrollInProgress = scrollState.isScrollInProgress
            if (!scrollState.isScrollInProgress) {
                isProgrammaticScroll = false
            }
        }

        // 键盘弹出/收起时记录与恢复滚动位置。
        LaunchedEffect(imeVisible) {
            if (imeVisible) {
                userScrolledWhileIme = false
                if (scrollBeforeIme == null) scrollBeforeIme = scrollState.value
            } else {
                val target = scrollBeforeIme
                scrollBeforeIme = null
                if (target != null && !userScrolledWhileIme) {
                    isProgrammaticScroll = true
                    scrollState.animateScrollTo(target.coerceIn(0, scrollState.maxValue))
                }
            }
        }

        // 用户手动拖拽滚动时取消焦点，避免光标跟随冲突。
        // 只有"确是用户主动拖动"才清焦点：内容变短被夹回、刚打完字都不算。
        LaunchedEffect(Unit) {
            snapshotFlow { scrollState.value to scrollState.maxValue }
                .collect { (current, maxValue) ->
                    val delta = current - lastScrollValue
                    val now = System.currentTimeMillis()
                    // 内容高度变化（删除后变短被夹回、键盘弹起改变可视高度）不是用户拖动。
                    val contentResized = maxValue != lastMaxScrollValue
                    // 刚输入/删除过的 500ms 内不清理：此时布局收缩与光标跟随的滚动会和输入交织，
                    // 一旦清焦点，长按删除就会中断、光标离开输入框。
                    val recentlyEditing = now - lastTextEditMs < 500
                    if ((delta > 8 || delta < -8) && !isProgrammaticScroll &&
                        !contentResized && !recentlyEditing
                    ) {
                        userScrolledWhileIme = true
                        if (focusedTextIndex != null && now - lastFocusTimeMs > 500) {
                            Log.d(
                                "NbEditorDebug",
                                "clearFocus by drag: delta=$delta maxValue=$maxValue"
                            )
                            focusManager.clearFocus()
                        }
                    }
                    lastScrollValue = current
                    lastMaxScrollValue = maxValue
                }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            UnderlinedTitleField(
                value = title,
                onValueChange = {
                    undoManager.update(
                        PageEditState(it, content),
                        coalesceMillis = UNDO_COALESCE_MILLIS
                    )
                    val updated = undoManager.value
                    onUpdate(page.copy(title = updated.title, content = updated.content, updatedAt = System.currentTimeMillis()))
                },
                onFocus = onFocus,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(10.dp))

            if (autoFocusContent) {
                androidx.compose.runtime.LaunchedEffect(page.id) {
                    // 预览模式下不渲染 BasicTextField，FocusRequester 未挂载，跳过聚焦以免崩溃。
                    if (hostState.isPreview) return@LaunchedEffect
                    try {
                        firstTextFocusRequester.requestFocus()
                    } catch (_: IllegalStateException) {
                        // 翻页过渡期间 FocusRequester 可能尚未挂载到节点，忽略本次聚焦。
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .onGloballyPositioned { coords ->
                        val top = coords.positionInRoot().y
                        hostState.scrollViewportTop = top
                        hostState.scrollViewportBottom =
                            top + coords.size.height.toFloat()
                        scrollViewportHeight = with(density) { coords.size.height.toDp() }
                    }
                    // 信息岛：键鼠场景下的滚轮浏览——滚轮滚动不经过触摸拖动，
                    // 编辑器不会自动失焦，光标保持机制会把内容一次次拉回去与滚轮打架。
                    // 这里把滚轮事件视为用户主动浏览，直接清除焦点让两者不再互相拉扯。
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.type == PointerEventType.Scroll) {
                                    userScrolledWhileIme = true
                                    focusManager.clearFocus()
                                }
                            }
                        }
                    }
                    .verticalScroll(scrollState)
                    .padding(bottom = 160.dp)
            ) {
                Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = contentHeight)
            ) {
                if (isPreview) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                    ) {
                        MarkdownView(
                            markdown = content,
                            modifier = Modifier.fillMaxWidth(),
                            onImageClick = onImageClick,
                            maxImageHeightPx = with(density) {
                                (effectiveViewportHeight * INLINE_IMAGE_VIEWPORT_FRACTION).roundToPx()
                            },
                            limitImageHeight = remember(windowClass, isWindowLandscape) {
                                { imageWidth: Int, imageHeight: Int ->
                                    windowClass == NotebookWindowClass.EXPANDED ||
                                        (isWindowLandscape && imageWidth >= imageHeight)
                                }
                            }
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                    ) {
                        var textFieldCount = 0
                        var imageOrdinal = 0
                        segments.forEachIndexed { index, segment ->
                            when (segment) {
                                is PageSegment.Text -> {
                                    val isFirstTextField = textFieldCount == 0
                                    textFieldCount++
                                    val value = textFieldValues[index]
                                        ?: TextFieldValue(segment.text)
                                    val onTextChanged: (TextFieldValue) -> Unit = { newValue ->
                                        textFieldValues[index] = newValue
                                        lastTextEditMs = System.currentTimeMillis()
                                        if (focusedTextIndex == index) {
                                            focusedSelection = newValue.selection.end
                                        }
                                        val newContent = segments.mapIndexed { i, seg ->
                                            when {
                                                i == index && seg is PageSegment.Text -> newValue.text
                                                seg is PageSegment.Text -> seg.text
                                                seg is PageSegment.Image -> imageMarkdown(seg.url)
                                                else -> ""
                                            }
                                        }.joinToString("")
                                        if (newContent != content) {
                                            undoManager.update(
                                                PageEditState(title, newContent),
                                                coalesceMillis = UNDO_COALESCE_MILLIS
                                            )
                                            val updated = undoManager.value
                                            onUpdate(
                                                page.copy(
                                                    title = updated.title,
                                                    content = updated.content,
                                                    updatedAt = System.currentTimeMillis()
                                                )
                                            )
                                        }
                                        hostState.cursorPosition =
                                            (segments.offsetBefore(index) + newValue.selection.end)
                                                .coerceIn(0, newContent.length)
                                    }
                                    BasicTextField(
                                        value = value,
                                        onValueChange = onTextChanged,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .then(
                                                if (isFirstTextField) {
                                                    Modifier.focusRequester(firstTextFocusRequester)
                                                } else {
                                                    Modifier
                                                }
                                            )
                                            // 长按选词不弹键盘（短按仍正常弹），避免键盘遮住正文、inset 变化带动页面滚动
                                            .imeSelectionBehavior(focused = focusedTextIndex == index)
                                            .onFocusChanged { focusState ->
                                                Log.d("NbEditorDebug", "focusChanged: idx=$index focused=${focusState.isFocused} scrollVal=${scrollState.value}")
                                                if (focusState.isFocused) {
                                                    lastFocusTimeMs = System.currentTimeMillis()
                                                    focusedTextIndex = index
                                                    onFocus()
                                                } else if (focusedTextIndex == index) {
                                                    focusedTextIndex = null
                                                }
                                            }
                                            .onGloballyPositioned { coords ->
                                                val y = coords.positionInRoot().y
                                                Log.d("NbEditorDebug", "tf positioned: idx=$index y=$y scrollVal=${scrollState.value}")
                                                if (focusedTextIndex == index) {
                                                    focusedCoordsY = y
                                                }
                                            }
                                            // 方向键只移动光标，不被焦点系统当成按钮间导航。
                                            .arrowKeyCursorBehavior(
                                                value,
                                                onTextChanged
                                            ) { layoutResults[index] },
                                        onTextLayout = { result ->
                                            layoutResults[index] = result
                                        },
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                                            color = MaterialTheme.colorScheme.onSurface
                                        ),
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        decorationBox = { innerTextField ->
                                            Box(modifier = Modifier.fillMaxWidth()) {
                                                if (value.text.isEmpty() && content.isEmpty()) {
                                                    Text(
                                                        text = stringResource(R.string.content_hint),
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                                                    )
                                                }
                                                innerTextField()
                                            }
                                        }
                                    )
                                }
                                is PageSegment.Image -> {
                                    val ordinal = imageOrdinal++
                                    ImageCard(
                                        imageUrl = segment.url,
                                        ordinal = ordinal,
                                        maxContentWidth = maxInlineImageWidth,
                                        viewportHeight = effectiveViewportHeight,
                                        windowClass = windowClass,
                                        isWindowLandscape = isWindowLandscape,
                                        onImageClick = onImageClick,
                                        onRemove = {
                                            val newSegments = segments.toMutableList().apply {
                                                removeAt(index)
                                            }
                                            val newContent = newSegments.toContent()
                                            if (newContent != content) {
                                                undoManager.update(PageEditState(title, newContent))
                                                val updated = undoManager.value
                                                onUpdate(
                                                    page.copy(
                                                        title = updated.title,
                                                        content = updated.content,
                                                        updatedAt = System.currentTimeMillis()
                                                    )
                                                )
                                            }
                                        },
                                        modifier = Modifier.padding(vertical = 8.dp)
                                    )
                                }
                            }
                            if (index != segments.lastIndex) {
                                Spacer(modifier = Modifier.height(8.dp))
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
private fun UnderlinedTitleField(
    value: String,
    onValueChange: (String) -> Unit,
    onFocus: () -> Unit,
    modifier: Modifier = Modifier
) {
    var focused by remember { mutableStateOf(false) }
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .padding(end = 8.dp)
            // 长按选标题也不弹键盘，理由同正文
            .imeSelectionBehavior(focused = focused)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocus()
            }
            // 上下键不再把焦点带离标题输入框。
            .arrowKeyFocusGuard(),
        singleLine = true,
        textStyle = MaterialTheme.typography.titleMedium.copy(
            color = MaterialTheme.colorScheme.onSurface
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorationBox = { innerTextField ->
            Column {
                innerTextField()
                Spacer(modifier = Modifier.height(4.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                )
            }
        }
    )
}

@Composable
private fun ImageCard(
    imageUrl: String,
    ordinal: Int,
    maxContentWidth: Dp,
    viewportHeight: Dp,
    windowClass: NotebookWindowClass,
    isWindowLandscape: Boolean,
    onImageClick: ((String, Int) -> Unit)?,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    // 位图的解码、所有权、释放统一交给 [BitmapRelease]（笔记 / 聊天 / 工作流同一套策略）。
    // 旧实现把解码与回收散在这里，onDispose 读的是被委托的 var：null→位图 在同一次 applyChanges
    // 里完成，dispose 又早于绘制，于是回收了本帧正要画的那张图，表现为“插入图片即崩、
    // 重开该笔记再崩”（Canvas: trying to use a recycled bitmap）。
    val image = rememberOwnedBitmapState(imageUrl) {
        decodeBase64Image(imageUrl, maxDimension = 720)
    }
    val bitmap = (image as? OwnedBitmapState.Ready)?.bitmap
    val loadFailed = image is OwnedBitmapState.Failed

    val targetSize = bitmap?.takeIf { !it.isRecycled }?.let { bmp ->
        computeInlineImageSize(
            imageWidthPx = bmp.width,
            imageHeightPx = bmp.height,
            maxWidth = maxContentWidth,
            viewportHeight = viewportHeight,
            windowClass = windowClass,
            isWindowLandscape = isWindowLandscape
        )
    }
    val displayHeight = targetSize?.takeIf { it.width > 0.dp && it.height > 0.dp }?.height

    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = if (displayHeight != null) 36.dp else 120.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = onImageClick != null) {
                onImageClick?.invoke(imageUrl, ordinal)
            },
        contentAlignment = Alignment.Center
    ) {
        bitmap?.let { bmp ->
            if (!bmp.isRecycled && targetSize != null && displayHeight != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = stringResource(R.string.cd_view_image),
                    modifier = Modifier.size(targetSize.width, targetSize.height),
                    contentScale = ContentScale.Fit
                )
            }
        }
        if (loadFailed) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Default.BrokenImage,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.image_load_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        IconButton(
            onClick = onRemove,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(4.dp)
                .size(28.dp)
        ) {
            Surface(shape = RoundedCornerShape(percent = 50), color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.9f)) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.cd_remove_image),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(4.dp).size(16.dp)
                )
            }
        }
    }
}

