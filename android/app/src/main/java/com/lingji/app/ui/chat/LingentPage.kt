package com.lingji.app.ui.chat

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.lingji.agent.loop.Thinking
import com.lingji.agent.loop.ThinkingSeconds
import com.lingji.agent.search.WebCitation
import com.lingji.agent.search.WebCitations
import com.lingji.app.R
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.ImpressionEntity
import com.lingji.app.data.phone.AgentSettingsRequest
import com.lingji.app.ui.chat.html.HtmlPendingCard
import com.lingji.app.ui.chat.html.HtmlVisualView
import com.lingji.app.ui.chat.html.MessageSegment
import com.lingji.app.ui.chat.html.parseMessageSegments
import com.lingji.app.ui.components.DeleteConfirmDialog
import com.lingji.app.ui.components.DropdownMenu
import com.lingji.app.ui.components.DropdownMenuItem
import com.lingji.app.ui.components.GlassOutlinedTextField
import com.lingji.app.ui.components.GlassSurface
import com.lingji.app.ui.components.ImpressionCard
import com.lingji.app.ui.components.LingjiDialog
import com.lingji.app.ui.components.LingjiDialogConfirmButton
import com.lingji.app.ui.components.LingjiDialogDismissButton
import com.lingji.app.ui.components.MarkdownView
import com.lingji.app.ui.components.arrowKeyCursorBehavior
import com.lingji.app.ui.components.enterSendBehavior
import com.lingji.app.ui.components.rememberDecodedBitmap
import com.lingji.app.ui.components.uriToBase64
import com.lingji.app.ui.viewmodel.HomeChatMessage
import com.lingji.app.util.copyPlainText
import com.lingji.app.util.rememberHasHardwareKeyboard
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * TextFieldValue 不是 Bundle 原生类型；显式声明 Saver，避免 pager 重建或页面切换时崩溃。
 * 同时保存光标与输入法组合区，恢复后可以继续原位编辑。
 */
internal val LingentInputTextSaver: Saver<TextFieldValue, Any> = Saver(
    save = { value ->
        mapOf(
            "text" to value.text,
            "selectionStart" to value.selection.start,
            "selectionEnd" to value.selection.end,
            "compositionStart" to value.composition?.start,
            "compositionEnd" to value.composition?.end
        )
    },
    restore = { saved ->
        val value = saved as Map<*, *>
        val compositionStart = value["compositionStart"] as? Int
        val compositionEnd = value["compositionEnd"] as? Int
        TextFieldValue(
            text = value["text"] as String,
            selection = TextRange(value["selectionStart"] as Int, value["selectionEnd"] as Int),
            composition = if (compositionStart != null && compositionEnd != null) {
                TextRange(compositionStart, compositionEnd)
            } else {
                null
            }
        )
    }
)

/**
 * Lingent 页：agent 对话从首页浮层转正为与笔记列表、聚合并列的独立页面。
 * 消息/会话状态全部住在 SubjectViewModel，页内仅保存输入草稿与滚动位置
 * （rememberSaveable / rememberLazyListState），三页来回滑动不丢草稿。
 */
@Composable
fun LingentPage(
    messages: List<HomeChatMessage>,
    streamLine: String,
    /** 正在生成的这条回答已累计到的实测思考毫秒数（0 表示本轮没思考）。 */
    streamThinkingMillis: Long = 0L,
    isLoading: Boolean,
    conversations: List<HomeConversationEntity>,
    currentConversationId: String?,
    fragmentCount: Int,
    errorMessage: String?,
    supportsVision: Boolean,
    /** 输入附带的图片 data URI；由父级持有，避免 pager 销毁页面时丢失。 */
    selectedImages: List<String>,
    onImagesChange: (List<String>) -> Unit,
    /** 第三条回调在 ViewModel 确认用户消息落库后触发，用于安全消费草稿。 */
    onSend: (String, List<String>, () -> Unit) -> Unit,
    onNewConversation: () -> Unit,
    onLoadConversation: (String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onLoadConversations: () -> Unit,
    onExportConversation: (Uri, (Boolean) -> Unit) -> Unit,
    onEditMessage: (String, String) -> Unit,
    onDeleteMessage: (String) -> Unit,
    onRetryMessage: (String) -> Unit,
    onSwitchVersion: (String, Int) -> Unit,
    onMarkNotUrgent: (HomeChatMessage) -> Unit = { },
    impression: ImpressionEntity? = null,
    onDismissImpression: () -> Unit = { },
    onCorrectImpression: (String) -> Unit = { },
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    // 草稿跨页保持：pager 页滑出屏幕会销毁重建，rememberSaveable 保住输入内容。
    var inputText by rememberSaveable(stateSaver = LingentInputTextSaver) {
        mutableStateOf(TextFieldValue(""))
    }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }

    val hasHardwareKeyboard = rememberHasHardwareKeyboard()
    val inputFocusRequester = remember { FocusRequester() }
    var wasLoadingForFocus by remember { mutableStateOf(false) }
    LaunchedEffect(isLoading) {
        if (wasLoadingForFocus && !isLoading && hasHardwareKeyboard) {
            runCatching { inputFocusRequester.requestFocus() }
        }
        wasLoadingForFocus = isLoading
    }

    var showHistory by remember { mutableStateOf(false) }
    var pendingDeleteConversation by remember { mutableStateOf<HomeConversationEntity?>(null) }
    var showNewConversationConfirm by remember { mutableStateOf(false) }
    // 消息操作：编辑 / 删除 / 重试（含工具副作用确认）
    var editingMessage by remember { mutableStateOf<HomeChatMessage?>(null) }
    var pendingDeleteMessageId by remember { mutableStateOf<String?>(null) }
    var pendingRetryMessage by remember { mutableStateOf<HomeChatMessage?>(null) }
    // 版本切换后的定位：切版本后渲染的是另一条消息行，气泡 id 会变，
    // 只能靠「版本组锚点 + 组内序号 + 角色」认出目标气泡；第三维用于避免用户行与回答行撞 key。
    var pendingVersionFocus by remember { mutableStateOf<Triple<String, Int, String>?>(null) }
    // 信息岛：气泡操作改为长按菜单——用户气泡长按出现修改/删除，
    // agent 气泡长按出现复制/重试/选取文本；不再长期占用一行图标。
    var bubbleMenuMessage by remember { mutableStateOf<HomeChatMessage?>(null) }
    // 信息岛：长按触点在气泡内的位置（px）。菜单以此为零尺寸锚点展开——
    // 若以整个气泡为锚点，气泡很长时上下两侧都被气泡自身占满，菜单只能被压进
    // 屏幕边缘的窄缝里，表现为「弹窗位置奇怪、伸展不开」。
    var bubbleMenuAnchor by remember { mutableStateOf(Offset.Zero) }
    var selectingTextContent by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    // 条目高度锚定：LaTeX/图片/HTML 快照异步出图后重新排版，不再把用户正在看的内容顶走
    val chatScrollAnchor = remember(currentConversationId) { ChatScrollAnchor() }
    val dateFormat = remember { SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()) }
    // 气泡下方发送时间：当天只显示时分，跨天补上日期
    val bubbleTimeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val bubbleDayTimeFormat = remember { SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()) }

    // 首次进入本页时拉起会话列表（原来由浮层展开时触发）
    LaunchedEffect(Unit) {
        if (conversations.isEmpty()) onLoadConversations()
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            if (selectedImages.size >= MAX_CHAT_IMAGES) {
                // 信息岛：单条消息图片过多会让正文接近 SQLite 单行上限，限制数量兜底
                Toast.makeText(context, context.getString(R.string.chat_image_limit, MAX_CHAT_IMAGES), Toast.LENGTH_SHORT).show()
            } else {
                val base64 = uriToBase64(context, uri)
                if (base64 != null) onImagesChange(selectedImages + base64)
            }
        }
    }

    val exportFileNameFormat = remember { SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()) }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri: Uri? ->
        if (uri != null) {
            onExportConversation(uri) { success ->
                Toast.makeText(
                    context,
                    if (success) R.string.export_success else R.string.export_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val maxBubbleWidth = (screenWidthDp * 0.72f).coerceIn(320f, 560f).dp
    // 内联图示快照宽度 = 气泡宽度减去内边距；宽度变化（折叠屏/分屏）触发快照重渲染
    val htmlWidthPx = with(LocalDensity.current) { (maxBubbleWidth - 28.dp).toPx().toInt() }

    val submitInput: () -> Unit = {
        val text = inputText.text.trim()
        if ((text.isNotBlank() || selectedImages.isNotEmpty()) && !isLoading) {
            onSend(text, selectedImages) {
                inputText = TextFieldValue("")
                onImagesChange(emptyList())
            }
        }
    }

    // 信息岛：AI 流式输出期间的自动贴底。
    // 旧实现把观察循环放在以 streamLine 为 key 的 LaunchedEffect 里，每个流式 token 都会重启它，
    // 重启后计数归零又立刻触底滚动，表现为生成期间列表无法上滑、反复被拽回底部。
    // 现在：循环只在消息列表变化时重建，计数跨重建延续；并且只在用户仍停留在底部时
    // 跟随内容增长，用户上滑阅读后即停止跟随，滑回底部再恢复。
    val streaming = streamLine.isNotEmpty()
    // 切换会话时重置计数，让新会话的第一帧仍按旧行为直接贴底
    var autoFollowTotal by remember(currentConversationId) { mutableIntStateOf(0) }
    var autoFollowLatestHeight by remember(currentConversationId) { mutableIntStateOf(0) }
    // 版本切换后的定位要读最新列表：ViewModel 的更新通常比这次重组晚一帧
    val latestMessages by rememberUpdatedState(messages)

    LaunchedEffect(messages, streaming, errorMessage, pendingVersionFocus) {
        val versionFocus = pendingVersionFocus
        if (versionFocus != null) {
            // 等待 ViewModel 已切换到目标版本，再定位到被操作的气泡；避免消息数变化触发贴底。
            // 切版本后渲染的是另一条消息行（气泡 id 变了），只能按「版本组锚点 + 组内序号 + 角色」认目标。
            // 有限次等待后必须清空 pending：否则这里永久 return，自动贴底被关掉，生成新回复不再跟随。
            if (indexOfVersionMessage(messages, versionFocus) < 0) {
                withTimeoutOrNull(600) {
                    snapshotFlow { latestMessages }
                        .distinctUntilChanged()
                        .first { indexOfVersionMessage(it, versionFocus) >= 0 }
                }
            }
            val targetIndex = indexOfVersionMessage(latestMessages, versionFocus)
            if (targetIndex >= 0) listState.scrollToItem(targetIndex)
            pendingVersionFocus = null
            return@LaunchedEffect
        }
        if (messages.isEmpty() && !streaming && errorMessage.isNullOrBlank()) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo
            val latest = info.visibleItemsInfo.firstOrNull { it.index == info.totalItemsCount - 1 }
            // 末项底边溢出视口底部的距离：>0 说明还有内容被输入框遮住；末项不可见时给一个足够大的值
            val bottomGap = when {
                info.totalItemsCount == 0 -> 0
                latest == null -> Int.MAX_VALUE
                else -> latest.offset + latest.size - info.viewportEndOffset
            }
            Triple(info.totalItemsCount, latest?.size ?: 0, bottomGap)
        }.distinctUntilChanged().collect { (total, latestHeight, bottomGap) ->
            // 等待布局完成、新消息出现以及 HTML 快照加载后的高度变化，始终贴到末项。
            // 只看一次消息数量会在快照完成后失效，导致长图示仍被输入框裁切。
            val appended = total != autoFollowTotal
            val latestGrew = latestHeight > autoFollowLatestHeight
            // 刚发出的用户消息必须可见：末条是用户消息时无视上滑位置直接贴底
            val sentByUser = appended && messages.lastOrNull()?.role == "user"
            // 用户正在拖拽/惯性滑动时不要抢滚动，否则上滑阅读会被自动贴底打断。
            // 旧条件里的 autoFollowTotal == 0 会绕过这个判断，切会话后的第一帧若正好在拖拽，
            // stickToBottom 会直接把末条顶到视口顶部，表现为滑动中突然跳变。
            val canFollow = !listState.isScrollInProgress
            if (total > 0 && (appended || latestGrew) && canFollow &&
                (autoFollowTotal == 0 || bottomGap <= 24 || sentByUser)
            ) {
                listState.stickToBottom()
            }
            autoFollowTotal = total
            autoFollowLatestHeight = latestHeight
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 720.dp)
            .imePadding()
    ) {
        // --- Top Bar ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.page_lingent),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.weight(1f))

            Box {
                IconButton(
                    onClick = { showHistory = true },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.History,
                        contentDescription = stringResource(R.string.home_chat_history),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
                DropdownMenu(
                    expanded = showHistory,
                    onDismissRequest = { showHistory = false }
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.home_chat_new_conversation)) },
                        onClick = {
                            if (fragmentCount == 0) {
                                onNewConversation()
                            } else {
                                showNewConversationConfirm = true
                            }
                            showHistory = false
                        },
                        leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) }
                    )
                    if (conversations.isNotEmpty()) {
                        conversations.take(20).forEach { conv ->
                            val isActive = conv.id == currentConversationId
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            text = conv.title,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (isActive) MaterialTheme.colorScheme.tertiary
                                                else MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = dateFormat.format(Date(conv.updated_at)),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                },
                                onClick = {
                                    onLoadConversation(conv.id)
                                    showHistory = false
                                },
                                trailingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(24.dp)
                                            .clickable {
                                                pendingDeleteConversation = conv
                                                showHistory = false
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            Icons.Filled.DeleteSweep,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            )
                        }
                    }
                }
            }

            IconButton(
                onClick = {
                    if (messages.isEmpty()) {
                        Toast.makeText(context, R.string.home_chat_export_empty, Toast.LENGTH_SHORT).show()
                    } else {
                        exportLauncher.launch("灵记对话_${exportFileNameFormat.format(Date())}.md")
                    }
                },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.FileDownload,
                    contentDescription = stringResource(R.string.home_chat_export),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // 流式中的思考用时只在「本轮还在生成」时参与渲染：停止、收起、切会话都会清空流式行，
        // 若沿用旧值会撑出一个只有「思考 N 秒」的孤儿气泡。
        val streamThinking = if (isLoading) streamThinkingMillis else 0L

        // --- Messages ---
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
        ) {
            if (messages.isEmpty() && streamLine.isEmpty() && streamThinking == 0L && errorMessage.isNullOrBlank()) {
                Text(
                    text = stringResource(R.string.home_chat_empty),
                    modifier = Modifier.align(Alignment.Center),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize()
            ) {
                impression?.let { card ->
                    item(key = "__impression__") {
                        ImpressionCard(
                            impression = card,
                            onDismiss = onDismissImpression,
                            onCorrect = onCorrectImpression,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp)
                        )
                    }
                }
                if (!errorMessage.isNullOrBlank()) {
                    item {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = errorMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }
                }
                itemsIndexed(messages, key = { index, msg -> msg.id ?: "tmp_$index" }) { index, msg ->
                    val isUser = msg.role == "user"
                    val isTool = msg.role == "tool"
                    val anchorModifier = Modifier.chatScrollAnchor(
                        listState = listState,
                        scrollAnchor = chatScrollAnchor,
                        key = msg.id ?: "tmp_$index",
                        contentId = msg.content.hashCode()
                    )
                    if (isTool) {
                        Row(
                            modifier = anchorModifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp, horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                modifier = Modifier.widthIn(max = maxBubbleWidth)
                            ) {
                                Text(
                                    text = "🔧 ${msg.content}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                    } else {
                        Column(
                            modifier = anchorModifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalAlignment = if (isUser) Alignment.End
                                else Alignment.Start
                        ) {
                            val sourceLabel = when (msg.proactiveType) {
                                "PASSIVE" -> stringResource(R.string.say_source_passive)
                                "CHAT" -> stringResource(R.string.say_source_chat)
                                "URGENT" -> stringResource(R.string.say_source_urgent)
                                "NOTICE" -> stringResource(R.string.say_source_notice)
                                "CONFIRM" -> stringResource(R.string.say_source_confirm)
                                else -> null
                            }
                            Text(
                                text = if (isUser) "你" else if (sourceLabel != null) "灵记 · $sourceLabel" else "灵记",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isUser) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    else MaterialTheme.colorScheme.tertiary.copy(alpha = 0.8f),
                                modifier = Modifier.padding(start = 6.dp, bottom = 2.dp)
                            )
                            // 信息岛：长按气泡弹出操作菜单——用户气泡：修改/删除；
                            // agent 气泡：复制/重试/选取文本。文本选择改由菜单进入，
                            // 避免原生选择手势吞掉长按、菜单打不开。
                            val isBubbleMenuTarget =
                                msg.id != null && bubbleMenuMessage?.id == msg.id
                            Box {
                                GlassSurface(
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier
                                        .widthIn(max = maxBubbleWidth)
                                        .bubbleLongPress(
                                            enabled = msg.id != null && !isLoading,
                                            onLongPress = { touch ->
                                                bubbleMenuAnchor = touch
                                                bubbleMenuMessage = msg
                                            }
                                        )
                                ) {
                                    if (isUser) {
                                        MarkdownView(
                                            markdown = msg.content,
                                            textSizeSp = 13f,
                                            modifier = Modifier.padding(14.dp)
                                        )
                                    } else {
                                        // agent 气泡：markdown 段 + ```html 内联图示交替渲染
                                        val segments = remember(msg.content) { parseMessageSegments(msg.content) }
                                        Column(
                                            modifier = Modifier.padding(14.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            // 思考用时在正文之前：先给「想了多久」，再读结论
                                            ThinkingTimeLine(msg.thinkingMillis)
                                            segments.forEach { seg ->
                                                when (seg) {
                                                    is MessageSegment.Markdown -> MarkdownView(
                                                        markdown = seg.text,
                                                        textSizeSp = 15f
                                                    )
                                                    is MessageSegment.Html -> HtmlVisualView(
                                                        html = seg.code,
                                                        widthPx = htmlWidthPx
                                                    )
                                                    is MessageSegment.HtmlPending -> HtmlPendingCard()
                                                }
                                            }
                                            // 引用来源在正文之后，与气泡内其他辅助信息同风格
                                            if (msg.citations.isNotEmpty()) CitationLinks(msg.citations)
                                        }
                                    }
                                }
                                // 信息岛：菜单以长按触点为锚点（零尺寸节点）展开，
                                // 气泡再长也不会把菜单两侧的可用空间挤没。
                                Box(
                                    modifier = Modifier
                                        .offset {
                                            IntOffset(
                                                bubbleMenuAnchor.x.roundToInt(),
                                                bubbleMenuAnchor.y.roundToInt()
                                            )
                                        }
                                        .size(0.dp)
                                ) {
                                    DropdownMenu(
                                        expanded = isBubbleMenuTarget,
                                        onDismissRequest = { bubbleMenuMessage = null }
                                    ) {
                                        if (isUser) {
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.msg_edit)) },
                                                onClick = {
                                                    bubbleMenuMessage = null
                                                    editingMessage = msg
                                                },
                                                leadingIcon = {
                                                    Icon(Icons.Filled.Edit, contentDescription = null)
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.delete)) },
                                                onClick = {
                                                    bubbleMenuMessage = null
                                                    pendingDeleteMessageId = msg.id
                                                },
                                                leadingIcon = {
                                                    Icon(Icons.Filled.DeleteSweep, contentDescription = null)
                                                }
                                            )
                                        } else {
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.msg_copy)) },
                                                onClick = {
                                                    bubbleMenuMessage = null
                                                    context.copyPlainText(msg.content)
                                                },
                                                leadingIcon = {
                                                    Icon(Icons.Filled.ContentCopy, contentDescription = null)
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.msg_select_text)) },
                                                onClick = {
                                                    bubbleMenuMessage = null
                                                    selectingTextContent = msg.content
                                                }
                                            )
                                            if (msg.proactiveLevel == "URGENT" && msg.eventKey != null) {
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(R.string.say_not_urgent)) },
                                                    onClick = {
                                                        bubbleMenuMessage = null
                                                        onMarkNotUrgent(msg)
                                                    }
                                                )
                                            }
                                            if (msg.isProactive) {
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(R.string.delete)) },
                                                    onClick = {
                                                        bubbleMenuMessage = null
                                                        pendingDeleteMessageId = msg.id
                                                    },
                                                    leadingIcon = {
                                                        Icon(Icons.Filled.DeleteSweep, contentDescription = null)
                                                    }
                                                )
                                            } else if (msg.role != "note") {
                                                // 中途发言是回合内的过程记录，重试只挂在回合末的正式回答上
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(R.string.msg_retry)) },
                                                    onClick = {
                                                        bubbleMenuMessage = null
                                                        if (msg.turnHasTools) pendingRetryMessage = msg
                                                        else msg.id?.let(onRetryMessage)
                                                    },
                                                    leadingIcon = {
                                                        Icon(Icons.Filled.Refresh, contentDescription = null)
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            // 信息岛：其余操作已收进长按菜单，这里只常驻多版本切换
                            if (msg.id != null && msg.versionCount > 1 && !isLoading) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    modifier = Modifier.padding(top = 2.dp, start = 2.dp, end = 2.dp)
                                ) {
                                    Text(
                                        text = "‹",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                            alpha = if (msg.versionIndex > 0) 0.65f else 0.25f
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier
                                            .clickable(enabled = msg.versionIndex > 0) {
                                                pendingVersionFocus = Triple(msg.versionGroupKey, msg.versionIndex - 1, msg.role)
                                                onSwitchVersion(msg.id, -1)
                                            }
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                    Text(
                                        text = "${msg.versionIndex + 1}/${msg.versionCount}",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                    Text(
                                        text = "›",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                            alpha = if (msg.versionIndex < msg.versionCount - 1) 0.65f else 0.25f
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier
                                            .clickable(enabled = msg.versionIndex < msg.versionCount - 1) {
                                                pendingVersionFocus = Triple(msg.versionGroupKey, msg.versionIndex + 1, msg.role)
                                                onSwitchVersion(msg.id, 1)
                                            }
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            // 信息岛：气泡下方展示本条消息的发送时间，随气泡同侧对齐
                            val bubbleTime = remember(msg.timestamp) {
                                formatBubbleTime(msg.timestamp, bubbleTimeFormat, bubbleDayTimeFormat)
                            }
                            Text(
                                text = bubbleTime,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                modifier = Modifier.padding(top = 2.dp, start = 6.dp, end = 6.dp)
                            )
                        }
                    }
                }

                if (streamLine.isNotEmpty() || streamThinking > 0L) {
                    item(key = "__stream__") {
                        Column(
                            modifier = Modifier
                                .chatScrollAnchor(
                                    listState = listState,
                                    scrollAnchor = chatScrollAnchor,
                                    key = "__stream__",
                                    contentId = streamLine.hashCode() * 31 + streamThinking.hashCode()
                                )
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                        ) {
                            Text(
                                text = "灵记",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.8f),
                                modifier = Modifier.padding(start = 6.dp, bottom = 2.dp)
                            )
                            GlassSurface(
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.widthIn(max = maxBubbleWidth)
                            ) {
                                val streamSegments = remember(streamLine) {
                                    parseMessageSegments(streamLine, streaming = true)
                                }
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    // 思考进行中就在刷这一行（值来自共享层的实测累计），正文还没开始也有数
                                    ThinkingTimeLine(streamThinking)
                                    streamSegments.forEach { seg ->
                                        when (seg) {
                                            is MessageSegment.Markdown -> MarkdownView(
                                                markdown = seg.text,
                                                textSizeSp = 15f,
                                                selectable = true
                                            )
                                            is MessageSegment.Html -> HtmlVisualView(
                                                html = seg.code,
                                                widthPx = htmlWidthPx
                                            )
                                            is MessageSegment.HtmlPending -> HtmlPendingCard()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (isLoading && streamLine.isEmpty() && streamThinkingMillis == 0L) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                    }
                }
            }
        }

        // --- 图片预览区 ---
        if (selectedImages.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                selectedImages.forEachIndexed { index, base64 ->
                    // 缩略图只有 64dp，限边解码并交给统一策略管理所有权与释放（见 BitmapRelease）
                    val bitmap = rememberDecodedBitmap(base64, maxDimension = 256)
                    if (bitmap != null && !bitmap.isRecycled) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(8.dp))
                        ) {
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = "图片${index + 1}",
                                modifier = Modifier.fillMaxSize()
                            )
                            IconButton(
                                onClick = { onImagesChange(selectedImages.filterIndexed { i, _ -> i != index }) },
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.error.copy(alpha = 0.7f))
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.cd_remove_image),
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // --- 待用户确认的系统设置入口 ---
        // 信息岛：agent 调 open_settings 时不再直接跳转，改成这里的一个按钮，
        // 让用户先读完助手的说明，再自己决定何时离开应用去设置。
        val pendingSettings by AgentSettingsRequest.pending.collectAsState()
        pendingSettings?.let { request ->
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(start = 14.dp, top = 10.dp, end = 6.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.agent_settings_pending_title) + "：" +
                                stringResource(AgentSettingsRequest.labelRes(request.page)),
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = stringResource(R.string.agent_settings_pending_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { AgentSettingsRequest.clear() }) {
                        Text(stringResource(R.string.agent_settings_pending_ignore))
                    }
                    TextButton(
                        onClick = {
                            AgentSettingsRequest.intent(context, request.page)?.let { intent ->
                                runCatching {
                                    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                            }
                            AgentSettingsRequest.clear()
                        }
                    ) {
                        Text(stringResource(R.string.agent_settings_pending_go))
                    }
                }
            }
        }

        // --- Input Area ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            if (supportsVision && !isLoading) {
                IconButton(
                    onClick = { galleryLauncher.launch("image/*") },
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.AddPhotoAlternate,
                        contentDescription = stringResource(R.string.cd_add_image),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
            }
            GlassSurface(
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.weight(1f)
            ) {
                BasicTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                        .focusRequester(inputFocusRequester)
                        .arrowKeyCursorBehavior(inputText, { inputText = it }) { textLayout }
                        .enterSendBehavior(submitInput),
                    // 信息岛：生成期间输入框保持可编辑，方便用户先把下一条内容打好草稿；
                    // 发送仍由 submitInput / 发送按钮的 !isLoading 守卫拦截，避免并发请求。
                    maxLines = 5,
                    onTextLayout = { textLayout = it },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.tertiary),
                    decorationBox = { innerTextField ->
                        Box(modifier = Modifier.fillMaxWidth()) {
                            if (inputText.text.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.home_chat_placeholder),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                )
                            }
                            innerTextField()
                        }
                    }
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            val canSend = (inputText.text.isNotBlank() || selectedImages.isNotEmpty()) && !isLoading
            TextButton(
                onClick = submitInput,
                enabled = canSend,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.height(44.dp)
            ) {
                Text(
                    text = "发送",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (canSend) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                )
            }
        }
    }

    pendingDeleteConversation?.let { conv ->
        DeleteConfirmDialog(
            title = stringResource(R.string.delete),
            text = stringResource(R.string.delete_conversation_confirm, conv.title),
            onConfirm = {
                onDeleteConversation(conv.id)
                pendingDeleteConversation = null
            },
            onDismiss = { pendingDeleteConversation = null }
        )
    }

    if (showNewConversationConfirm) {
        DeleteConfirmDialog(
            title = stringResource(R.string.home_chat_new_conversation),
            text = stringResource(R.string.new_conversation_clear_confirm, fragmentCount),
            confirmText = stringResource(R.string.clear_and_start),
            onConfirm = {
                onNewConversation()
                showNewConversationConfirm = false
            },
            onDismiss = { showNewConversationConfirm = false }
        )
    }

    // 编辑用户消息：只展示文字部分，原图片由 ViewModel 自动保留
    editingMessage?.let { msg ->
        val plainText = remember(msg.id) { msg.content.replace(EDIT_IMAGE_REGEX, "").trim() }
        var editContent by remember(msg.id) { mutableStateOf(plainText) }
        LingjiDialog(
            onDismissRequest = { editingMessage = null },
            title = { Text(stringResource(R.string.msg_edit_title)) },
            text = {
                Column {
                    GlassOutlinedTextField(
                        value = editContent,
                        onValueChange = { editContent = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 4,
                        maxLines = 8
                    )
                    if (EDIT_IMAGE_REGEX.containsMatchIn(msg.content)) {
                        Text(
                            text = stringResource(R.string.msg_edit_images_kept),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.msg_edit_resend),
                    enabled = editContent.isNotBlank(),
                    onClick = {
                        msg.id?.let { onEditMessage(it, editContent) }
                        editingMessage = null
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = { editingMessage = null }
                )
            }
        )
    }

    pendingDeleteMessageId?.let { id ->
        DeleteConfirmDialog(
            title = stringResource(R.string.delete),
            text = stringResource(R.string.msg_delete_confirm),
            onConfirm = {
                onDeleteMessage(id)
                pendingDeleteMessageId = null
            },
            onDismiss = { pendingDeleteMessageId = null }
        )
    }

    // 含工具调用的回合重试前确认：副作用不回滚
    pendingRetryMessage?.let { msg ->
        LingjiDialog(
            onDismissRequest = { pendingRetryMessage = null },
            title = { Text(stringResource(R.string.msg_retry)) },
            text = { Text(stringResource(R.string.msg_retry_tools_hint)) },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.msg_retry),
                    onClick = {
                        msg.id?.let { onRetryMessage(it) }
                        pendingRetryMessage = null
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = { pendingRetryMessage = null }
                )
            }
        )
    }

    // 信息岛：长按菜单的「选取文本」——在弹窗内自由选择复制，
    // 气泡本身保持非选择态，长按才能稳定唤出操作菜单。
    selectingTextContent?.let { content ->
        LingjiDialog(
            onDismissRequest = { selectingTextContent = null },
            title = { Text(stringResource(R.string.msg_select_text)) },
            text = {
                Box(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    MarkdownView(
                        markdown = content,
                        textSizeSp = 15f,
                        selectable = true
                    )
                }
            },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.msg_copy),
                    onClick = {
                        context.copyPlainText(content)
                        selectingTextContent = null
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = { selectingTextContent = null }
                )
            }
        )
    }
}

/** 用户消息中的图片 Markdown（data URI），编辑时剥离展示、发送时由 ViewModel 保留。 */
private val EDIT_IMAGE_REGEX = Regex("""!\[[^\]]*]\(data:image/[^;)]+;base64,[^)]+\)""")

/**
 * 信息岛：单条消息最多附带的图片数量。
 * 单张编码后约 150KB（base64 约 200KB），4 张约 800KB，低于消息修复阈值 900KB，
 * 避免正常消息在下次启动时被误判为超大消息。
 */
private const val MAX_CHAT_IMAGES = 4

/**
 * 版本组定位键：同组气泡共享（回答取所属回合的用户消息，用户消息取父行）。
 *
 * 切换版本后界面渲染的是另一条消息行，气泡 id 必然变化，只有组键在切换前后保持稳定。
 * 早期没有 parent_id 的历史行判不出锚点，退回气泡自身 id（认不出目标时定位自动放弃，不影响切换）。
 */
private val HomeChatMessage.versionGroupKey: String get() = versionAnchorId ?: id ?: ""

/** 在消息列表里找目标版本气泡的下标；找不到返回 -1（由调用方限时等待后放弃定位）。 */
private fun indexOfVersionMessage(
    messages: List<HomeChatMessage>,
    focus: Triple<String, Int, String>
): Int = messages.indexOfFirst {
    it.role == focus.third && it.versionIndex == focus.second && it.versionGroupKey == focus.first
}

/** 气泡发送时间：当天显示 HH:mm，跨天显示 MM/dd HH:mm。 */
private fun formatBubbleTime(
    timestamp: Long,
    sameDayFormat: SimpleDateFormat,
    crossDayFormat: SimpleDateFormat
): String {
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = timestamp }
    val isSameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    return (if (isSameDay) sameDayFormat else crossDayFormat).format(Date(timestamp))
}

/**
 * 贴到列表真正末尾。
 *
 * 不能直接 `scrollToItem(lastIndex)`：末条回答往往远高于视口，那个 API 会把它的**顶部**
 * 对齐到视口顶部，等于把阅读位置往回拽一整条长回答（表现为滑动时突然闪跳）。
 * 末项可见时按“底边距视口底部的差值”精确滚动，不可见时先把它滚进视口，
 * 下一次布局回调再补足差值，最终稳定停在末尾。
 */
private suspend fun LazyListState.stickToBottom() {
    val before = layoutInfo
    if (before.totalItemsCount == 0) return
    val lastIndex = before.totalItemsCount - 1
    val lastVisible = before.visibleItemsInfo.lastOrNull()
    if (lastVisible == null || lastVisible.index != lastIndex) {
        // 末项还不可见：先把它滚进视口，再按底边差值补足
        scrollToItem(lastIndex)
    }
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull()
    if (last != null && last.index == info.totalItemsCount - 1) {
        val gap = last.offset + last.size - info.viewportEndOffset
        if (gap > 0) scrollBy(gap.toFloat())
    }
}

/**
 * 「思考 xx 秒」一行，放在气泡正文之前。
 *
 * 时长是共享层 `AgentTurnTrace` 的单调钟实测值（推理首个增量 → 该段结束），
 * 阈值与四舍五入也在共享层定（[ThinkingSeconds]），两端只会显示同一种说法。
 * 没开启思考 → 返回 null → 整行不渲染。样式沿用气泡内既有辅助信息。
 */
@Composable
private fun ThinkingTimeLine(millis: Long) {
    val text = when (val thinking = ThinkingSeconds.display(millis)) {
        null -> return
        Thinking.UnderOneSecond -> stringResource(R.string.chat_thinking_under_one_second)
        is Thinking.Seconds -> stringResource(R.string.chat_thinking_seconds, thinking.seconds)
    }
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    )
}

/**
 * 引用来源：本轮 `web_search` 真实返回、且被这条回答引用到的链接。
 *
 * 渲染成原生可点行，而不是把 markdown 链接塞进正文——气泡正文是 Markwon 的 TextView，
 * 现有实现没有挂 URL 点击（只挂了图片点击），这里自己起 Intent 更可靠。
 * 链接能进这个列表就说明共享层已确认它是 http(s)，不会点开是 javascript: 之类。
 */
@Composable
private fun CitationLinks(citations: List<WebCitation>) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = stringResource(R.string.chat_citations_title),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        )
        citations.forEach { citation ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        val opened = runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(citation.url))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.isSuccess
                        if (!opened) Toast.makeText(context, R.string.chat_citations_open_failed, Toast.LENGTH_SHORT).show()
                    }
            ) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text(
                        text = "${citation.index}. ${citation.title.ifBlank { citation.url }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = WebCitations.displayHost(citation.url),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * 气泡长按：在 Initial 阶段旁路观察按压。
 *
 * 不能用 combinedClickable——气泡内容是 AndroidView（Markwon 的 TextView）和图示图片，
 * 子级一旦挂了自己的 click（例如图示的「点击查看可交互版本」），按下事件会被子级消费，
 * 父级的长按就永远收不到。这里在 Initial 阶段自己计时，只有长按成立后才吞掉剩余事件，
 * 普通点击仍完整交给子级处理。
 */
@Composable
private fun Modifier.bubbleLongPress(enabled: Boolean, onLongPress: (Offset) -> Unit): Modifier {
    // 回调随重组变化，但手势不能跟着重启，否则按住时的一次重组就会打断计时。
    val latestOnLongPress = rememberUpdatedState(onLongPress)
    return if (!enabled) this else pointerInput(enabled) {
        val longPressTimeout = viewConfiguration.longPressTimeoutMillis
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            // 超时仍未抬手/未超出滑动阈值即为长按；提前结束返回 Unit 表示这次不是长按。
            val interrupted = withTimeoutOrNull(longPressTimeout) {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null || !change.pressed) return@withTimeoutOrNull
                    if ((change.position - down.position).getDistance() > touchSlop) return@withTimeoutOrNull
                }
            }
            if (interrupted != null) return@awaitEachGesture
            // 回调附带触点位置（相对气泡左上角），供长按菜单以此为锚点定位
            latestOnLongPress.value(down.position)
            // 长按已成立：吞掉这次按压的剩余事件，避免松手时又触发气泡内的点击。
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                change.consume()
                if (!change.pressed) break
            }
        }
    }
}