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
import androidx.compose.foundation.text.selection.SelectionContainer
import com.lingji.core.model.Subject
import com.lingji.desktop.markdown.MarkdownView
import kotlinx.coroutines.*

@Composable
internal fun StudyPlanDialog(note: Subject, ai: AiController, store: LibraryStore, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(note.studyPlan) }
    var preview by remember { mutableStateOf(draft.isNotBlank()) }
    var deadline by remember { mutableStateOf("") }
    var reasoning by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf("plan") }
    fun close() {
        if (job != null || draft != note.studyPlan || output.isNotBlank()) discard = true else dismiss()
    }
    fun generate() {
        mode = "result"
        error = ""
        output = ""
        reasoning = ""
        job = scope.launch {
            val active = coroutineContext.job
            try {
                val generated = ai.studyPlan(note.withSources(), deadline, { if (active.isActive) output += it },
                    { if (active.isActive) reasoning += it })
                ensureActive()
                require(generated.isNotBlank()) { "未收到计划内容" }
                output = generated
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "生成失败" }
            finally { if (isActive) job = null }
        }
    }
    AlertDialog(onDismissRequest = ::close, containerColor = CardWhite, title = { Text("学习计划") },
        text = { Column(Modifier.fillMaxWidth().heightIn(max = 540.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row {
                DeskButton("编辑", Mark.Edit, selected = mode == "plan" && !preview) { mode = "plan"; preview = false }
                DeskButton("预览", selected = mode == "plan" && preview) { mode = "plan"; preview = true }
                DeskButton("AI 生成", Mark.Spark, selected = mode == "result") { mode = "result" }
            }
            if (mode == "plan") {
                if (preview) {
                    if (draft.isBlank()) Text("还没有计划，可手动编写或通过 AI 生成。", color = InkSoft)
                    else SelectionContainer { MarkdownView(draft, Modifier.weight(1f, fill = false)) }
                } else OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth().weight(1f, fill = false),
                    placeholder = { Text("写下学习目标、每天的任务和复习安排…") }, minLines = 8, maxLines = 16)
            } else {
                OutlinedTextField(deadline, { deadline = it }, singleLine = true, enabled = job == null,
                    label = { Text("完成时长（可选）") }, placeholder = { Text("例如 2 周，每天 30 分钟") }, modifier = Modifier.fillMaxWidth())
                Text("仅将本篇正文和待整理碎片的文字发送给主模型。", color = InkSoft, fontSize = 12.sp)
                if (job == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DeskButton(if (output.isEmpty()) "开始生成" else "重新生成", Mark.Spark, primary = true, onClick = ::generate)
                    if (output.isNotBlank() && error.isBlank()) DeskButton("使用这份计划", Mark.Done, selected = true) {
                        draft = output; preview = true; mode = "plan"; output = ""
                    }
                } else DeskButton("停止生成", Mark.Close) { job?.cancel(); job = null; error = "已停止" }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, maxLines = 3)
                if (reasoning.isNotEmpty()) SelectionContainer {
                    Text(reasoning, Modifier.heightIn(max = 100.dp).verticalScroll(rememberScrollState()), fontSize = 12.sp, color = InkSoft)
                }
                if (output.isNotBlank()) SelectionContainer { MarkdownView(output, Modifier.weight(1f, fill = false)) }
            }
        } }, dismissButton = { TextButton(onClick = ::close) { Text("关闭") } },
        confirmButton = { Button(enabled = mode == "plan" && job == null && draft != note.studyPlan,
            onClick = { store.updatePlan(draft); dismiss() }) { Text("保存计划") } })
    if (discard) Confirm("放弃未保存的计划？", "已保存的计划不会改变。", "放弃", { discard = false }, dismiss)
}
