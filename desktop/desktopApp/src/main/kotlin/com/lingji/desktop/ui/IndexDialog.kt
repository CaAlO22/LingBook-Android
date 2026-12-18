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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import com.lingji.core.model.NotebookPage
import com.lingji.core.model.PageIndexEntry
import com.lingji.core.model.Subject
import com.lingji.core.model.SearchResult
import kotlinx.coroutines.*

@Composable
internal fun IndexDialog(note: Subject, store: LibraryStore, ai: AiController, dismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val pages = note.pages.orEmpty()
    val indexes = remember(note) { note.usableIndexes() }
    val numbers = remember(pages) { pages.mapIndexed { i, p -> p.id to i + 1 }.toMap() }
    val pending = remember(pages, indexes) { pages.filter { it.id !in indexes && it.content.isNotBlank() } }
    val results by produceState(emptyList<SearchResult>(), query, note) {
        value = withContext(Dispatchers.Default) { note.searchPages(query) }
    }
    var manual by remember { mutableStateOf<NotebookPage?>(null) }
    var batch by remember { mutableStateOf<List<NotebookPage>?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("") }
    var warning by remember { mutableStateOf("") }
    var stream by remember { mutableStateOf("") }
    var reasoning by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    fun open(page: NotebookPage) {
        ai.leavePage()
        store.selectPage(page.id)
        dismiss()
    }
    fun stop() {
        job?.cancel()
        job = null
        status = "已停止，已完成的索引会保留"
    }
    fun build(targets: List<NotebookPage>) {
        val settings = ai.settings
        warning = ""
        job = scope.launch {
            try {
                for ((i, page) in targets.withIndex()) {
                    status = "正在建立索引    ${i + 1} / ${targets.size}    第 ${numbers[page.id]} 页"
                    stream = ""
                    val active = coroutineContext.job
                    val entry = ai.generateIndex(page, settings,
                        { token -> if (active.isActive) stream += token },
                        { token -> if (active.isActive) reasoning += token })
                    ensureActive()
                    store.applyPageIndex(page, entry)
                    check(store.flush()) { "索引未保存，请检查本机存储" }
                }
                status = "已更新 ${targets.size} 页索引"
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) {
                warning = e.message.orEmpty()
                status = "本次索引未全部完成"
            } finally { if (isActive) job = null }
        }
    }
    AlertDialog(onDismissRequest = { if (job == null) dismiss() }, containerColor = CardWhite,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text("搜索本书", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            Text("已索引  ${indexes.size} / ${pages.size} 页", fontSize = 13.sp, color = InkSoft)
        } },
        text = { Column(Modifier.fillMaxWidth().heightIn(max = 510.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            OutlinedTextField(query, { query = it }, singleLine = true,
                placeholder = { Text("页标题、正文、摘要或关键词", fontSize = 14.sp) },
                leadingIcon = { Glyph(Mark.Search) }, shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && it.key == Key.Enter && job == null) {
                        results.firstOrNull()?.let { hit -> open(hit.page) }
                        true
                    } else false
                })
            LaunchedEffect(Unit) { focus.requestFocus() }
            Text(status.ifBlank { "本地搜索 · 可手动编辑索引，或用 AI 补充近义词和摘要。" }, fontSize = 12.sp, color = InkSoft)
            if (job != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (warning.isNotBlank()) Text(warning, Modifier.heightIn(max = 62.dp).verticalScroll(rememberScrollState()), color = MaterialTheme.colorScheme.error)
            if (reasoning.isNotEmpty() || stream.isNotEmpty()) SelectionContainer {
                Text(listOf(reasoning, stream).filter { it.isNotEmpty() }.joinToString("\n"),
                    Modifier.fillMaxWidth().heightIn(max = 92.dp).background(PaperDeep, RoundedCornerShape(10.dp))
                        .verticalScroll(rememberScrollState()).padding(9.dp), fontSize = 12.sp, color = InkSoft)
            }
            if (results.isEmpty()) Text("未找到匹配页面", Modifier.padding(vertical = 16.dp), color = InkSoft)
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                items(results, key = { it.page.id }) { result ->
                    val page = result.page
                    val entry = indexes[page.id]
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp)).background(Paper)
                        .clickable(enabled = job == null) { open(page) }.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${numbers[page.id]}    " + page.title.ifBlank { "未命名页" }, Modifier.weight(1f),
                                color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (job == null) {
                                DeskButton("", Mark.Edit, title = "编辑索引") { manual = page }
                                if (page.content.isNotBlank()) DeskButton("", Mark.Spark, title = "AI 索引本页") { batch = listOf(page) }
                            }
                        }
                        Text(result.summarySnippet.ifBlank { page.content.take(100).substringBefore("data:image/").ifBlank { "空白页" } },
                            fontSize = 13.sp, lineHeight = 20.sp, color = InkSoft, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val keywords = result.matchedKeywords.ifEmpty { entry?.keywords.orEmpty() }
                        if (keywords.isNotEmpty()) Text(keywords.joinToString("   "), fontSize = 12.sp, color = Accent, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        } },
        dismissButton = { if (job == null) TextButton(dismiss) { Text("关闭") } },
        confirmButton = {
            if (job != null) Button(onClick = ::stop) { Text("停止生成") }
            else Button(enabled = pending.isNotEmpty(), onClick = { batch = pending }) { Text("AI 更新索引（${pending.size}）") }
        })
    batch?.let { selected ->
        Confirm("生成 ${selected.size} 页索引？", "这些页面的标题、正文和内嵌图片将发送给当前主模型。只会更新索引，原文不变。",
            "开始", { batch = null }) { build(selected) }
    }
    manual?.let { page ->
        val entry = indexes[page.id]
        var summary by remember { mutableStateOf(entry?.summary.orEmpty()) }
        var words by remember { mutableStateOf(entry?.keywords?.joinToString("、").orEmpty()) }
        AlertDialog(onDismissRequest = { manual = null }, containerColor = CardWhite, title = { Text("编辑索引") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedTextField(summary, { summary = it }, Modifier.fillMaxWidth(), minLines = 3, maxLines = 6, label = { Text("页面摘要") })
                OutlinedTextField(words, { words = it }, Modifier.fillMaxWidth(), maxLines = 4, label = { Text("关键词，用逗号或顿号分隔") })
            } }, dismissButton = { TextButton({ manual = null }) { Text("取消") } }, confirmButton = {
                Button(enabled = summary.isNotBlank() || words.isNotBlank(), onClick = {
                    val tags = words.split('、', ',', '，', '\n').map { it.trim() }.filter { it.isNotBlank() }.distinct()
                    store.applyPageIndex(page, PageIndexEntry(page.id, page.title, tags, summary.trim()))
                    manual = null
                }) { Text("保存") }
            })
    }
}
