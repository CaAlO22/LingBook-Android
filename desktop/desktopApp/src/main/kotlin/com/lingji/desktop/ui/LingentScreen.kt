package com.lingji.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.agent.loop.Thinking
import com.lingji.agent.loop.ThinkingSeconds
import com.lingji.agent.search.WebCitation
import com.lingji.agent.search.WebCitations
import com.lingji.desktop.data.repository.ConversationRepository
import com.lingji.desktop.data.repository.DesktopMessage
import com.lingji.desktop.markdown.MarkdownView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

@Composable
fun LingentScreen(
    controller: LingentController,
    ownerWindow: Window,
    onMemory: () -> Unit,
    onMcp: () -> Unit,
    onSettings: () -> Unit,
    onBack: () -> Unit,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var editing by remember { mutableStateOf<Pair<DesktopMessage, String>?>(null) }
    var renaming by remember { mutableStateOf<Pair<String, String>?>(null) }
    val dateFormat = remember { SimpleDateFormat("MM/dd HH:mm") }
    fun loadImage(load: () -> String) {
        scope.launch {
            try { controller.attach(withContext(Dispatchers.IO) { load() }) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { controller.reportError(e.message ?: "图片读取失败") }
        }
    }

    fun openUrl(url: String) {
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { openExternalUrl(url) } }
                .onFailure { controller.reportError(it.message ?: "打开链接失败") }
        }
    }

    LaunchedEffect(state.messages.size, state.progress.size, state.running) {
        val last = listState.layoutInfo.totalItemsCount - 1
        if (last >= 0) listState.animateScrollToItem(last)
    }
    Column(Modifier.fillMaxSize().background(Paper).padding(20.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            DeskButton("笔记库", Mark.Back, onClick = onBack)
            Spacer(Modifier.width(18.dp))
            Text("Lingent 助手", fontWeight = FontWeight.SemiBold, fontSize = 22.sp, color = Ink)
            Spacer(Modifier.width(24.dp))
            TextButton(onClick = onMemory) { Text("记忆") }
            TextButton(onClick = onMcp) { Text("MCP 服务器") }
            TextButton(onClick = onSettings) { Text("模型设置") }
            TextButton(onClick = { controller.refresh() }) { Text("刷新历史") }
            TextButton(enabled = state.messages.isNotEmpty(), onClick = {
                val chooser = JFileChooser().apply { selectedFile = File("Lingent.md") }
                if (chooser.showSaveDialog(ownerWindow) == JFileChooser.APPROVE_OPTION) {
                    val file = chooser.selectedFile
                    if (file.exists()) confirm = "覆盖已存在的导出文件？" to { controller.export(file) }
                    else controller.export(file)
                }
            }) { Text("导出对话") }
        }
        HorizontalDivider(color = Outline)
        Row(Modifier.weight(1f).padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Column(Modifier.width(210.dp).fillMaxHeight()) {
                Button(onClick = {
                    if (state.running) confirm = "开始新对话会停止当前任务，是否继续？" to controller::newConversation
                    else controller.newConversation()
                }, modifier = Modifier.fillMaxWidth()) { Text("新对话") }
                Spacer(Modifier.height(12.dp))
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(state.conversations, key = { it.id }) { conversation ->
                        Surface(shape = RoundedCornerShape(12.dp), color = if (state.conversationId == conversation.id) AccentSoft else CardWhite) {
                            Column(Modifier.fillMaxWidth().clickable { controller.select(conversation.id) }.padding(12.dp)) {
                                Text(conversation.title.ifBlank { "新对话" }, maxLines = 2, overflow = TextOverflow.Ellipsis, color = Ink)
                                Text(dateFormat.format(Date(conversation.updatedAt)), fontSize = 11.sp, color = InkSoft)
                                Row {
                                    TextButton(onClick = { renaming = conversation.id to conversation.title }) { Text("改名", fontSize = 11.sp) }
                                    TextButton(onClick = {
                                        confirm = "删除此会话及全部历史分支？删除会通过已启用的对话同步传播。" to
                                            { controller.deleteConversation(conversation.id) }
                                    }) { Text("删除", fontSize = 11.sp) }
                                }
                            }
                        }
                    }
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                if (state.messages.isEmpty() && !state.running) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(58.dp).background(AccentSoft, RoundedCornerShape(19.dp)), Alignment.Center) { Glyph(Mark.Spark, Accent, 32) }
                            Spacer(Modifier.height(18.dp))
                            Text("有什么需要一起完成？", fontFamily = FontFamily.Serif, fontSize = 24.sp, color = Ink)
                            Spacer(Modifier.height(12.dp))
                            Text("图片和截图只在发送后交给模型", color = InkSoft, fontSize = 13.sp)
                            Spacer(Modifier.height(24.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                DeskButton("查找笔记", Mark.Search, selected = true) { controller.setDraft("帮我查找与这个主题相关的笔记：") }
                                DeskButton("梳理知识点", Mark.Book, selected = true) { controller.setDraft("请梳理这篇笔记的知识点，并列出需要复习的部分：") }
                                DeskButton("制定计划", Mark.Todo, selected = true) { controller.setDraft("帮我制定一份一周学习计划，目标是：") }
                            }
                        }
                    }
                } else {
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(state.messages, key = { it.id }) { message ->
                            val siblings = ConversationRepository.siblings(state.allMessages, message.id)
                            val start = if (message.role == "user") message else ConversationRepository.turnStart(state.allMessages, message.id)
                            val version = siblings.indexOfFirst { it.id == start?.id }
                            MessageCard(message.role, message.content, dateFormat.format(Date(message.timestamp)),
                                thinkingMs = message.thinkingMs, citations = message.citations, onOpen = { openUrl(it) }) {
                                if (message.role == "user") TextButton(enabled = !state.running, onClick = {
                                    editing = message to LingentController.textOnly(message.content)
                                }) { Text("编辑") }
                                if (message.role == "assistant" || (message.role == "user" && message.id == state.messages.lastOrNull()?.id)) TextButton(enabled = !state.running, onClick = {
                                    confirm = "重新生成会保留旧版本，但已执行的工具操作不会撤销，再次调用可能产生重复操作。继续？" to
                                        { controller.retry(message) }
                                }) { Text("重试") }
                                TextButton(onClick = { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(message.content), null) }) { Text("复制") }
                                TextButton(enabled = !state.running, onClick = {
                                    confirm = "删除这条消息及其所有后续分支？此操作无法撤销。" to { controller.deleteMessage(message.id) }
                                }) { Text("删除") }
                                if (siblings.size > 1 && (message.role == "user" || message.role == "assistant")) {
                                    TextButton(enabled = !state.running && version > 0, onClick = { controller.switchVersion(message.id, -1) }) { Text("上一版") }
                                    Text("${version + 1}/${siblings.size}", fontSize = 11.sp)
                                    TextButton(enabled = !state.running && version < siblings.lastIndex, onClick = { controller.switchVersion(message.id, 1) }) { Text("下一版") }
                                }
                            }
                        }
                        items(state.progress) { (role, text) -> MessageCard(role, text, "运行中") }
                        if (state.reasoning.isNotEmpty()) item {
                            Surface(color = PaperDeep, shape = RoundedCornerShape(12.dp)) {
                                Column(Modifier.padding(14.dp)) {
                                    // 已实测到的思考用时直接挂在标题上，思考途中就在刷新
                                    Text(thinkingCardTitle(state.streamThinkingMs), color = Accent, fontWeight = FontWeight.Medium)
                                    SelectionContainer { Text(state.reasoning, color = InkSoft, fontSize = 13.sp) }
                                }
                            }
                        }
                        if (state.stream.isNotEmpty()) item { MessageCard("assistant", state.stream, "生成中", thinkingMs = state.streamThinkingMs, onOpen = { openUrl(it) }) }
                        if (state.running) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    }
                }
                state.error?.let { error ->
                    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(error, Modifier.weight(1f), color = MaterialTheme.colorScheme.onErrorContainer, fontSize = 12.sp)
                        TextButton(onClick = { controller.reportError(null) }) { Text("关闭") }
                    }
                }
                if (state.attachments.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).heightIn(max = 132.dp)) {
                    state.attachments.forEachIndexed { i, image ->
                        Column(Modifier.width(112.dp)) {
                            ChatImage(image, Modifier.height(80.dp))
                            TextButton(onClick = { controller.removeAttachment(i) }) { Text("移除 ${i + 1}") }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                NativeImeTextField(state.draft, controller::setDraft, Modifier.fillMaxWidth(), ownerWindow,
                    singleLine = false, placeholder = "输入消息，Enter 发送，Shift + Enter 换行", height = 80.dp,
                    onSubmit = { controller.setDraft(it); controller.send() })
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !state.running, onClick = {
                        val chooser = JFileChooser().apply { fileFilter = FileNameExtensionFilter("图片 PNG / JPEG", "png", "jpg", "jpeg") }
                        if (chooser.showOpenDialog(ownerWindow) == JFileChooser.APPROVE_OPTION) loadImage { ChatImages.fromFile(chooser.selectedFile) }
                    }) { Text("添加图片") }
                    TextButton(enabled = !state.running, onClick = { loadImage { ChatImages.fromClipboard() } }) { Text("粘贴图片") }
                    TextButton(enabled = !state.running, onClick = {
                        confirm = "截取当前灵记窗口并附到草稿中？只有点击发送后才会上传给模型。" to {
                            scope.launch {
                                kotlinx.coroutines.delay(250)
                                val origin = ownerWindow.locationOnScreen
                                loadImage { ChatImages.encode(Robot().createScreenCapture(Rectangle(origin.x, origin.y, ownerWindow.width, ownerWindow.height))) }
                            }
                        }
                    }) { Text("截图") }
                    Text("${state.attachments.size}/9 张", color = InkSoft, fontSize = 11.sp)
                    Spacer(Modifier.width(16.dp))
                    if (state.running) Button(onClick = { controller.stop(); controller.refresh() }) { Text("停止") }
                    else Button(enabled = state.draft.isNotBlank() || state.attachments.isNotEmpty(), onClick = controller::send) { Text("发送") }
                }
            }
        }
    }
    confirm?.let { (text, action) ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("请确认") }, text = { Text(text) },
            confirmButton = { TextButton(onClick = { confirm = null; action() }) { Text("继续") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } })
    }
    editing?.let { (message, text) ->
        AlertDialog(onDismissRequest = { editing = null }, title = { Text("编辑并重新生成（保留旧分支）") },
            text = { NativeImeTextField(text, { editing = message to it }, ownerWindow = ownerWindow, singleLine = false, height = 180.dp) },
            confirmButton = { TextButton(onClick = { controller.edit(message, text); editing = null }) { Text("生成新版本") } },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } })
    }
    renaming?.let { (id, text) ->
        AlertDialog(onDismissRequest = { renaming = null }, title = { Text("会话名称") },
            text = { NativeImeTextField(text, { renaming = id to it }, ownerWindow = ownerWindow) },
            confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { controller.rename(id, text); renaming = null }) { Text("保存") } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("取消") } })
    }
}

@Composable
private fun MessageCard(
    role: String,
    content: String,
    time: String,
    /** 本轮实测思考毫秒数（0 = 没开启思考，不显示这一行）。 */
    thinkingMs: Long = 0L,
    /** 本轮 web_search 被引用到的链接（空 = 不显示引用段）。 */
    citations: List<WebCitation> = emptyList(),
    onOpen: (String) -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
) {
    Surface(color = if (role == "user") AccentSoft else CardWhite, shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("${when (role) { "user" -> "你"; "tool" -> "工具调用"; "system" -> "系统"; else -> "Lingent" }} · $time", color = InkSoft, fontSize = 11.sp)
            Spacer(Modifier.height(6.dp))
            // 思考用时在正文之前；取值与四舍五入口径都在共享层，与安卓一致
            ThinkingLine(thinkingMs)
            SelectionContainer { MarkdownView(LingentController.textOnly(content), scrollable = false) }
            LingentController.imageUris(content).forEach { ChatImage(it) }
            if (citations.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("引用来源", color = InkSoft, fontSize = 11.sp)
                Spacer(Modifier.height(2.dp))
                citations.forEach { citation ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(PaperDeep)
                            .clickable { onOpen(citation.url) }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            "${citation.index}. ${citation.title.ifBlank { citation.url }}",
                            color = Accent,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            WebCitations.displayHost(citation.url),
                            color = InkSoft,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, content = actions)
        }
    }
}

/** 「思考 xx 秒」一行；没有实测到思考（0 毫秒）时整行不渲染。 */
@Composable
private fun ThinkingLine(millis: Long) {
    val label = ThinkingSeconds.label(millis) ?: return
    Text(label, color = InkSoft, fontSize = 11.sp)
    Spacer(Modifier.height(6.dp))
}

/** 运行中的「思考过程」卡片标题：附上同一份实测用时，避免出现两种计时口径。 */
private fun thinkingCardTitle(millis: Long): String = when (val thinking = ThinkingSeconds.display(millis)) {
    null -> "思考过程"
    Thinking.UnderOneSecond -> "思考过程 · 不到 1 秒"
    is Thinking.Seconds -> "思考过程 · ${thinking.seconds} 秒"
}

/** 用系统默认浏览器打开引用链接（不走 WindowsExecutor.openUrl，那条路会强制拉起 Chrome 代理档）。 */
private fun openExternalUrl(url: String) {
    if (!Desktop.isDesktopSupported()) error("当前系统不支持打开外部链接")
    val desktop = Desktop.getDesktop()
    if (!desktop.isSupported(Desktop.Action.BROWSE)) error("当前系统不支持打开外部链接")
    desktop.browse(URI(url))
}
