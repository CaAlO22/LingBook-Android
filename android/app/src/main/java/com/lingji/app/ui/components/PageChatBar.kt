package com.lingji.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lingji.app.R
import com.lingji.app.util.rememberHasHardwareKeyboard

enum class ChatMode { ASK, AGENT, FRAGMENT }
enum class ChatScope { PAGE, NOTE }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageChatBar(
    targetTitle: String,
    targetContent: String,
    conversationHistory: List<Pair<String, String>>,
    currentAnswer: String,
    isLoading: Boolean,
    onSend: (String, ChatMode, ChatScope) -> Unit,
    onClearHistory: () -> Unit,
    modifier: Modifier = Modifier,
    noteTitle: String = "",
    /**
     * 信息岛：NOTE 范围是否有可发送内容。
     * 之前传整本正文，组合期会为 PDF 笔记拼接数十 MB 字符串导致 OOM；
     * 真正发送时由 ViewModel 自己读取整本内容，这里只需要一个 O(1) 的可用性标记。
     */
    noteContentAvailable: Boolean = false,
    enableScopeToggle: Boolean = false,
    initialScope: ChatScope = ChatScope.PAGE,
    /**
     * 信息岛（紧凑正文布局）：为 true 时把「模式/范围芯片」与输入框收进同一行，
     * 折叠态高度由约 84dp 降到约 52dp，悬浮条压住的正文随之减少。
     * 默认 false 保持原来的两行形态，笔记本等页面渲染不变。
     */
    compact: Boolean = false,
    onCollapsedTopYChange: ((Float) -> Unit)? = null,
    onBarLayoutChange: ((Float, Float) -> Unit)? = null,
    /** 输入框自身焦点变化回调：宿主据此决定悬浮栏是否跟随键盘上浮。 */
    onInputFocusChange: ((Boolean) -> Unit)? = null
) {
    var question by remember { mutableStateOf(TextFieldValue("")) }
    var answerExpanded by remember { mutableStateOf(true) }
    var chatMode by remember { mutableStateOf(ChatMode.ASK) }
    var chatScope by remember { mutableStateOf(initialScope) }
    val hasHistory = conversationHistory.isNotEmpty() || currentAnswer.isNotBlank() || isLoading

    // 请求进行中会禁用输入框，而禁用会清掉焦点；请求结束后是否主动拿回焦点取决于输入设备：
    // - 接着物理键盘：还回去，用户可以直接接着敲字，软键盘也不会被叫起来；
    // - 纯触摸设备：不还焦点，否则软键盘会自己弹起，把刚生成的回答挡住。
    val hasHardwareKeyboard = rememberHasHardwareKeyboard()
    val inputFocusRequester = remember { FocusRequester() }
    var wasLoading by remember { mutableStateOf(false) }
    LaunchedEffect(isLoading) {
        if (wasLoading && !isLoading && hasHardwareKeyboard) {
            runCatching { inputFocusRequester.requestFocus() }
        }
        wasLoading = isLoading
    }

    val modeAskLabel = stringResource(R.string.chat_mode_ask)
    val modeAgentLabel = stringResource(R.string.chat_mode_agent)
    val scopeNoteLabel = stringResource(R.string.chat_scope_note)
    val unnamedPage = stringResource(R.string.unnamed_page)
    val pagePlaceholder = stringResource(R.string.chat_placeholder)
    val notePlaceholder = stringResource(R.string.note_chat_placeholder)
    val agentPlaceholder = stringResource(R.string.chat_agent_placeholder)
    val noContentPlaceholder = stringResource(R.string.chat_no_content_placeholder)

    // 根据模式和范围判断内容是否可用。
    // Agent 不需要静态内容；NOTE 范围由调用方用元数据判断，避免组合期拼接整本正文。
    val hasContentForScope = when {
        chatMode == ChatMode.AGENT -> true
        chatScope == ChatScope.NOTE -> noteContentAvailable
        else -> targetContent.isNotBlank()
    }
    // 「能否输入」与「能否发送」必须解耦：
    // ASK 模式需要目标内容非空才能提问，但目标内容为空时如果连输入框一起禁用，
    // 用户点不进输入框、光标都不出现，完全无法键入（碎片尚未整理成笔记时必现）。
    // 因此输入框只受请求进行中限制，内容为空改由发送按钮禁用 + placeholder 提示。
    val inputEnabled = !isLoading
    val canSend = question.text.isNotBlank() && !isLoading && hasContentForScope
    val listState = rememberLazyListState()
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }

    val submitQuestion: () -> Unit = {
        val text = question.text.trim()
        if (text.isNotBlank() && canSend) {
            answerExpanded = true
            onSend(text, chatMode, chatScope)
            question = TextFieldValue("")
        }
    }

    LaunchedEffect(conversationHistory.size, currentAnswer) {
        if (conversationHistory.isNotEmpty() || currentAnswer.isNotBlank()) {
            listState.animateScrollToItem(0)
        }
    }

    // 当前 placeholder
    val currentPlaceholder = when {
        chatMode == ChatMode.AGENT -> agentPlaceholder
        !hasContentForScope -> noContentPlaceholder
        chatScope == ChatScope.NOTE -> notePlaceholder
        else -> pagePlaceholder
    }

    GlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .onGloballyPositioned { coordinates ->
                val top = coordinates.positionInRoot().y
                val height = coordinates.size.height.toFloat()
                onBarLayoutChange?.invoke(top, height)
                if (!answerExpanded || !hasHistory) {
                    onCollapsedTopYChange?.invoke(top)
                }
            },
        shape = RoundedCornerShape(28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = if (compact) 6.dp else 10.dp)
        ) {
            AnimatedVisibility(visible = hasHistory) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.ai_answer),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                        Row {
                            if (conversationHistory.isNotEmpty()) {
                                IconButton(
                                    onClick = onClearHistory,
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.DeleteSweep,
                                        contentDescription = stringResource(R.string.cd_clear_history),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            IconButton(
                                onClick = { answerExpanded = !answerExpanded },
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(
                                    imageVector = if (answerExpanded) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                                    contentDescription = stringResource(R.string.cd_expand),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                    if (answerExpanded) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 180.dp)
                                .padding(vertical = 4.dp),
                            reverseLayout = true
                        ) {
                            if (isLoading && currentAnswer.isBlank()) {
                                item {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.tertiary
                                        )
                                        Text(
                                            text = " ${stringResource(R.string.thinking)}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            if (currentAnswer.isNotBlank()) {
                                item {
                                    MarkdownView(
                                        markdown = currentAnswer,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 4.dp)
                                    )
                                }
                            }
                            if (!isLoading && currentAnswer.isBlank() && conversationHistory.isNotEmpty()) {
                                item {
                                    Spacer(modifier = Modifier.height(0.dp))
                                }
                            }
                            items(conversationHistory.reversed()) { (q, a) ->
                                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                    Text(
                                        text = q,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    MarkdownView(
                                        markdown = a,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }
            }

            // ── 双区域可点击标签：左侧切换模式(ASK/AGENT)，右侧切换范围(当前页/整本笔记) ──
            val modeLabel = if (chatMode == ChatMode.ASK) modeAskLabel else modeAgentLabel
            val modeColor = if (chatMode == ChatMode.AGENT)
                MaterialTheme.colorScheme.tertiary
            else
                MaterialTheme.colorScheme.onSurfaceVariant

            val scopeLabel = when (chatScope) {
                ChatScope.PAGE -> targetTitle.takeIf { it.isNotBlank() } ?: unnamedPage
                ChatScope.NOTE -> if (noteTitle.isNotBlank()) noteTitle else scopeNoteLabel
            }
            val scopeColor = MaterialTheme.colorScheme.primary

            val modeChip: @Composable () -> Unit = {
                // 左侧：模式切换芯片
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = modeColor.copy(alpha = 0.12f),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            chatMode = if (chatMode == ChatMode.ASK) ChatMode.AGENT else ChatMode.ASK
                        }
                ) {
                    Text(
                        text = modeLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = modeColor,
                        maxLines = 1,
                        modifier = Modifier.padding(
                            horizontal = if (compact) 7.dp else 10.dp,
                            vertical = 4.dp
                        )
                    )
                }
            }

            val scopeChip: @Composable () -> Unit = {
                // 右侧：范围切换芯片
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (enableScopeToggle) scopeColor.copy(alpha = 0.10f) else Color.Transparent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = enableScopeToggle) {
                            chatScope = if (chatScope == ChatScope.PAGE) ChatScope.NOTE else ChatScope.PAGE
                        }
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(
                            horizontal = if (compact) 6.dp else 8.dp,
                            vertical = 4.dp
                        )
                    ) {
                        Text(
                            text = scopeLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (enableScopeToggle) scopeColor else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .then(if (compact) Modifier.widthIn(max = 92.dp) else Modifier)
                                .padding(end = if (enableScopeToggle) 2.dp else 0.dp)
                        )
                        if (enableScopeToggle) {
                            Icon(
                                imageVector = Icons.Default.SwapHoriz,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = scopeColor.copy(alpha = 0.7f)
                            )
                        }
                    }
                }
            }

            // 两行形态：芯片单独成行。紧凑形态把同一组芯片并进输入框那一行，
            // 悬浮条因此少掉整行高度（实测约 84dp → 约 52dp）。
            if (!compact) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 2.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    modeChip()
                    Text(
                        text = "：",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.padding(horizontal = 2.dp)
                    )
                    scopeChip()
                }
            }

            val inputTextStyle = if (compact) {
                MaterialTheme.typography.bodyMedium
            } else {
                MaterialTheme.typography.bodyLarge
            }

            val inputRow: @Composable () -> Unit = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 0.dp)
                ) {
                    if (compact) {
                        modeChip()
                        scopeChip()
                    }
                    BasicTextField(
                        value = question,
                        onValueChange = { question = it },
                        modifier = Modifier
                            .weight(1f)
                            .padding(
                                horizontal = if (compact) 6.dp else 12.dp,
                                vertical = if (compact) 8.dp else 10.dp
                            )
                            .focusRequester(inputFocusRequester)
                            // 把自身焦点状态报给宿主：悬浮栏据此判断是否跟随键盘上浮。
                            .onFocusChanged { state -> onInputFocusChange?.invoke(state.isFocused) }
                            // 方向键在 Preview 阶段被接管，避免焦点跳到相邻按钮。
                            .arrowKeyCursorBehavior(question, { question = it }) { textLayout }
                            .enterSendBehavior(submitQuestion),
                        enabled = inputEnabled,
                        maxLines = if (compact) 3 else 4,
                        onTextLayout = { textLayout = it },
                        textStyle = inputTextStyle.copy(
                            color = if (inputEnabled) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                            }
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        decorationBox = { innerTextField ->
                            Box(modifier = Modifier.fillMaxWidth()) {
                                if (question.text.isEmpty()) {
                                    Text(
                                        text = currentPlaceholder,
                                        style = inputTextStyle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                                        maxLines = if (compact) 1 else Int.MAX_VALUE,
                                        overflow = if (compact) TextOverflow.Ellipsis else TextOverflow.Clip
                                    )
                                }
                                innerTextField()
                            }
                        }
                    )
                    IconButton(
                        onClick = submitQuestion,
                        enabled = canSend,
                        modifier = if (compact) Modifier.size(34.dp) else Modifier
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = if (canSend) MaterialTheme.colorScheme.primary.copy(alpha = 0.9f) else Color.Transparent,
                            modifier = Modifier.size(if (compact) 30.dp else 40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Send,
                                    contentDescription = stringResource(R.string.cd_send),
                                    tint = if (canSend) {
                                        MaterialTheme.colorScheme.onPrimary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                    },
                                    modifier = Modifier.size(if (compact) 18.dp else 20.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (compact) {
                // 紧凑形态要压低整行，必须解除 Material3 默认的 48dp 最小触摸靶，
                // 否则单是发送按钮就把行高顶回 48dp。
                CompositionLocalProvider(
                    LocalMinimumInteractiveComponentSize provides Dp.Unspecified
                ) {
                    inputRow()
                }
            } else {
                inputRow()
            }
        }
    }
}
