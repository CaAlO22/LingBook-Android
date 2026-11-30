package com.lingji.app.ui.chat

import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lingji.app.R
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.ImpressionEntity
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
import com.lingji.app.ui.components.uriToBase64
import com.lingji.app.ui.viewmodel.HomeChatMessage
import com.lingji.app.util.copyPlainText
import com.lingji.app.util.rememberHasHardwareKeyboard
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import java.text.SimpleDateFormat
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
    var pendingVersionFocus by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var suppressAutoScrollOnce by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val dateFormat = remember { SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()) }

    // 首次进入本页时拉起会话列表（原来由浮层展开时触发）
    LaunchedEffect(Unit) {
        if (conversations.isEmpty()) onLoadConversations()
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            val base64 = uriToBase64(context, uri)
            if (base64 != null) onImagesChange(selectedImages + base64)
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

    LaunchedEffect(messages, streamLine, errorMessage, pendingVersionFocus) {
        val versionFocus = pendingVersionFocus
        if (versionFocus != null) {
            // 等待 ViewModel 已切换到目标版本，再定位到被操作的气泡；避免消息数变化触发贴底。
            val targetIndex = messages.indexOfFirst {
                it.id == versionFocus.first && it.versionIndex == versionFocus.second
            }
            if (targetIndex >= 0) {
                listState.scrollToItem(targetIndex)
                suppressAutoScrollOnce = true
                pendingVersionFocus = null
            }
            return@LaunchedEffect
        }
        if (suppressAutoScrollOnce) {
            suppressAutoScrollOnce = false
            return@LaunchedEffect
        }
        if (messages.isNotEmpty() || streamLine.isNotEmpty() || !errorMessage.isNullOrBlank()) {
            // 等待布局完成、新消息出现以及 HTML 快照加载后的高度变化，始终贴到末项。
            // 只看一次消息数量会在快照完成后失效，导致长图示仍被输入框裁切。
            var previousTotal = 0
            var previousLatestHeight = 0
            snapshotFlow {
                val info = listState.layoutInfo
                val latestHeight = info.visibleItemsInfo
                    .firstOrNull { it.index == info.totalItemsCount - 1 }?.size ?: 0
                info.totalItemsCount to latestHeight
            }.distinctUntilChanged().collect { (total, latestHeight) ->
                if (total > 0 && (
                    total != previousTotal ||
                        (latestHeight > 0 && latestHeight != previousLatestHeight)
                )
                ) {
                    listState.animateScrollToItem(total - 1)
                }
                previousTotal = total
                previousLatestHeight = latestHeight
            }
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

        // --- Messages ---
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
        ) {
            if (messages.isEmpty() && streamLine.isEmpty() && errorMessage.isNullOrBlank()) {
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
                itemsIndexed(messages, key = { index, msg -> msg.id ?: "tmp_$index" }) { _, msg ->
                    val isUser = msg.role == "user"
                    val isTool = msg.role == "tool"
                    if (isTool) {
                        Row(
                            modifier = Modifier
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
                            modifier = Modifier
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
                                else -> null
                            }
                            Text(
                                text = if (isUser) "你" else if (sourceLabel != null) "灵记 · $sourceLabel" else "灵记",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isUser) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    else MaterialTheme.colorScheme.tertiary.copy(alpha = 0.8f),
                                modifier = Modifier.padding(start = 6.dp, bottom = 2.dp)
                            )
                            GlassSurface(
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.widthIn(max = maxBubbleWidth)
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
                                        segments.forEach { seg ->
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
                            // 消息操作行：落库消息且非生成中才显示。
                            // 用常驻小图标而非点击气泡弹出，避免与文字选择手势冲突。
                            if (msg.id != null && !isLoading) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    modifier = Modifier.padding(top = 2.dp, start = 2.dp, end = 2.dp)
                                ) {
                                    if (msg.versionCount > 1) {
                                        Text(
                                            text = "‹",
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                                alpha = if (msg.versionIndex > 0) 0.65f else 0.25f
                                            ),
                                            style = MaterialTheme.typography.labelMedium,
                                            modifier = Modifier
                                                .clickable(enabled = msg.versionIndex > 0) {
                                                    pendingVersionFocus = msg.id to (msg.versionIndex - 1)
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
                                                    pendingVersionFocus = msg.id to (msg.versionIndex + 1)
                                                    onSwitchVersion(msg.id, 1)
                                                }
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                    }
                                    if (isUser) {
                                        IconButton(
                                            onClick = { editingMessage = msg },
                                            modifier = Modifier.size(24.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Edit,
                                                contentDescription = stringResource(R.string.msg_edit),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                        IconButton(
                                            onClick = { pendingDeleteMessageId = msg.id },
                                            modifier = Modifier.size(24.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.DeleteSweep,
                                                contentDescription = stringResource(R.string.delete),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    } else if (!isUser) {
                                        if (msg.proactiveLevel == "URGENT" && msg.eventKey != null) {
                                            TextButton(
                                                onClick = { onMarkNotUrgent(msg) },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.say_not_urgent),
                                                    style = MaterialTheme.typography.labelSmall
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = { context.copyPlainText(msg.content) },
                                            modifier = Modifier.size(24.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.ContentCopy,
                                                contentDescription = stringResource(R.string.msg_copy),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                        if (msg.isProactive) {
                                            IconButton(
                                                onClick = { pendingDeleteMessageId = msg.id },
                                                modifier = Modifier.size(24.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.DeleteSweep,
                                                    contentDescription = stringResource(R.string.delete),
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                                    modifier = Modifier.size(14.dp)
                                                )
                                            }
                                        } else {
                                            IconButton(
                                                onClick = {
                                                    if (msg.turnHasTools) pendingRetryMessage = msg
                                                    else onRetryMessage(msg.id)
                                                },
                                                modifier = Modifier.size(24.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.Refresh,
                                                    contentDescription = stringResource(R.string.msg_retry),
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                                                    modifier = Modifier.size(14.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (streamLine.isNotEmpty()) {
                    item {
                        Column(
                            modifier = Modifier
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
                                val streamSegments = remember(streamLine) { parseMessageSegments(streamLine) }
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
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

                if (isLoading && streamLine.isEmpty()) {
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
                    val bitmap = remember(base64) {
                        try {
                            val bytes = Base64.decode(base64.substringAfter(","), Base64.NO_WRAP)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        } catch (e: Exception) { null }
                    }
                    if (bitmap != null) {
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
                    enabled = !isLoading,
                    maxLines = 5,
                    onTextLayout = { textLayout = it },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = if (!isLoading) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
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
}

/** 用户消息中的图片 Markdown（data URI），编辑时剥离展示、发送时由 ViewModel 保留。 */
private val EDIT_IMAGE_REGEX = Regex("""!\[[^\]]*]\(data:image/[^;)]+;base64,[^)]+\)""")