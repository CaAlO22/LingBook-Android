package com.lingji.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowRun
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.agent.workflow.WorkflowReferences
import com.lingji.desktop.markdown.MarkdownView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Window
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

@Composable
fun WorkflowScreen(controller: WorkflowController, ownerWindow: Window, onBack: () -> Unit, onSettings: () -> Unit) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    val workflow = state.workflows.find { it.id == state.selectedId }
    fun image(onReady: (String) -> Unit, clipboard: Boolean) {
        val file = if (clipboard) null else JFileChooser().apply {
            fileFilter = FileNameExtensionFilter("图片 PNG / JPEG", "png", "jpg", "jpeg")
        }.let { if (it.showOpenDialog(ownerWindow) == JFileChooser.APPROVE_OPTION) it.selectedFile else return }
        scope.launch {
            try { onReady(withContext(Dispatchers.IO) { if (clipboard) ChatImages.fromClipboard() else ChatImages.fromFile(file!!) }) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { controller.reportError(e.message ?: "图片读取失败") }
        }
    }
    Column(Modifier.fillMaxSize().background(Paper).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WorkflowButton("返回", enabled = !state.busy) {
                if (state.editor != null) confirm = "放弃尚未保存的工作流编辑？" to { controller.cancelEditor(); onBack() } else onBack()
            }
            Text("工作流", fontFamily = FontFamily.Serif, fontSize = 24.sp, color = Ink)
            if (state.editor == null) {
                WorkflowButton("新建", primary = true, enabled = !state.busy, action = controller::newWorkflow)
                WorkflowButton("导入 ZIP", enabled = !state.busy) {
                    val chooser = JFileChooser().apply { fileFilter = FileNameExtensionFilter("灵记工作流 ZIP", "zip") }
                    if (chooser.showOpenDialog(ownerWindow) == JFileChooser.APPROVE_OPTION) controller.importZip(chooser.selectedFile)
                }
                WorkflowButton("模型设置", action = onSettings)
            }
            if (state.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        state.error?.let { message ->
            Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(message, Modifier.weight(1f), fontSize = 12.sp, color = MaterialTheme.colorScheme.onErrorContainer)
                TextButton(onClick = { controller.reportError(null) }) { Text("关闭") }
            }
        }
        state.notice?.let { Text(it, color = InkSoft, fontSize = 12.sp) }
        val editor = state.editor
        if (editor != null) {
            WorkflowEditor(editor, state.workflows, state.busy, ownerWindow, controller::editDraft, controller::save,
                onCancel = { confirm = "放弃尚未保存的工作流编辑？" to controller::cancelEditor },
                onOpenWorkflow = { target ->
                    confirm = "打开子工作流「${target.name}」会离开当前编辑，未保存的修改将丢失。继续？" to {
                        controller.cancelEditor(); controller.select(target.id)
                    }
                },
                onImage = { index, clipboard ->
                    image({ uri ->
                        val current = controller.state.value.editor
                        if (current?.id == editor.id && current.nodes.getOrNull(index)?.id == editor.nodes[index].id) {
                            controller.editDraft(current.copy(nodes = current.nodes.mapIndexed { i, node ->
                                if (i == index) node.copy(markdown = node.markdown + "\n![图示]($uri)") else node
                            }))
                        }
                    }, clipboard)
                })
        } else Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            LazyColumn(Modifier.width(220.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { Text("已保存 · ${state.workflows.size}", color = InkSoft, fontSize = 12.sp) }
                if (state.workflows.isEmpty()) item { Text("还没有工作流。新建节点或导入安卓导出的 ZIP。", color = InkSoft, fontSize = 13.sp) }
                items(state.workflows, key = { it.id }) { item ->
                    Surface(Modifier.fillMaxWidth().clickable(enabled = !state.busy) { controller.select(item.id) },
                        color = if (item.id == state.selectedId) AccentSoft else CardWhite, shape = RoundedCornerShape(14.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(item.name, color = Ink, fontWeight = FontWeight.Medium)
                            Text(item.description, color = InkSoft, fontSize = 12.sp, maxLines = 3)
                        }
                    }
                }
                item { Text("最近运行（本机）", color = InkSoft, fontSize = 12.sp, modifier = Modifier.padding(top = 12.dp)) }
                items(state.recentRuns, key = { "run-${it.id}" }) { run ->
                    Surface(Modifier.fillMaxWidth().clickable(enabled = !state.busy) { controller.selectRun(run) },
                        color = if (run.id == state.selectedRun?.id) AccentSoft else CardWhite, shape = RoundedCornerShape(12.dp)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(state.workflows.find { it.id == run.workflowId }?.name ?: "已删除的工作流", fontSize = 13.sp, color = Ink)
                            Text("${workflowStatus(run)} · ${SimpleDateFormat("MM/dd HH:mm").format(Date(run.updatedAt))}", fontSize = 11.sp, color = InkSoft)
                            Text(WorkflowReferences.displayNodeName(run.currentNodeName), fontSize = 11.sp, color = InkSoft)
                        }
                    }
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val run = state.selectedRun
                if (run != null) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Text("${workflow?.name ?: "运行记录"} · ${workflowStatus(run)}", color = Ink, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = controller::showDefinition) { Text("查看定义") }
                        if (run.status in listOf("running", "paused")) TextButton(enabled = !state.busy, onClick = {
                            confirm = "终止这次执行？已完成的电脑操作不会撤销。" to controller::stop
                        }) { Text("终止") }
                    }
                    Text("当前节点：${WorkflowReferences.displayNodeName(run.currentNodeName)} · 已访问 ${run.visitCount} 次", color = InkSoft, fontSize = 12.sp)
                    // 记事本：模型在节点之间交接的信息，只读；默认收起，避免挤掉执行日志
                    if (state.notebook.isNotEmpty()) {
                        var notebookOpen by remember(run.id) { mutableStateOf(false) }
                        WorkflowCard {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("记事本 · ${state.notebook.size} 条", color = Accent, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                TextButton(onClick = { notebookOpen = !notebookOpen }) { Text(if (notebookOpen) "收起" else "展开") }
                                if (!notebookOpen) Text(
                                    state.notebook.joinToString("、") { it.key }.take(90),
                                    color = InkSoft, fontSize = 12.sp
                                )
                            }
                            if (notebookOpen) Column(
                                Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                state.notebook.forEach { entry ->
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(entry.key, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                        Text(entry.value, color = Ink, fontSize = 13.sp)
                                        Text("来自「${WorkflowReferences.displayNodeName(entry.nodeName)}」", color = InkSoft, fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }
                    val logScroll = rememberLazyListState()
                    LaunchedEffect(run.id, state.messages.size, run.status) {
                        if (state.messages.isNotEmpty()) logScroll.scrollToItem(state.messages.lastIndex)
                    }
                    LazyColumn(Modifier.weight(1f), state = logScroll, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(state.messages, key = { it.id }) { message ->
                            WorkflowCard {
                                Text("${message.role} · 节点 ${message.nodeIndex + 1}", fontSize = 11.sp, color = InkSoft)
                                if (message.role == "reasoning" || message.role == "tool") Text(message.content, color = Ink, fontSize = 13.sp)
                                else MarkdownView(message.content, scrollable = false)
                                message.imageUri?.let { ChatImage(it) }
                            }
                        }
                        if (run.status == "running") item {
                            state.streams[run.id]?.let { (reasoning, output) ->
                                Text(reasoning, color = Accent, fontSize = 12.sp)
                                Text(output, color = Ink, fontSize = 13.sp)
                            }
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    }
                    if (run.status == "paused") {
                        WorkflowCard {
                            Text("等待你的回答", color = Accent, fontWeight = FontWeight.SemiBold)
                            Text(run.pendingQuestion.orEmpty(), color = Ink)
                            run.pendingImage?.let { ChatImage(it, Modifier.heightIn(max = 120.dp)) }
                        }
                    }
                    if (run.status != "running" && workflow != null) {
                        NativeImeTextField(state.answer, controller::setAnswer, ownerWindow = ownerWindow, singleLine = false,
                            submitOnEnter = false, height = 80.dp, placeholder = if (run.status == "paused") "回答后继续当前节点" else "讨论这次运行；普通消息不会自动恢复执行")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WorkflowButton(if (run.status == "paused") "回答并继续" else "发送消息", primary = true,
                                enabled = !state.busy && state.answer.isNotBlank()) { controller.sendAnswer() }
                            if (run.status != "paused") WorkflowButton("明确恢复执行", enabled = !state.busy && state.answer.isNotBlank()) {
                                confirm = "恢复后将从当前节点继续操控电脑，已执行的动作可能重复。确认继续？" to { controller.sendAnswer(resume = true) }
                            }
                        }
                    }
                } else if (workflow != null) {
                    Text(workflow.name, fontSize = 21.sp, color = Ink, fontWeight = FontWeight.SemiBold)
                    Text(workflow.description, color = InkSoft, fontSize = 13.sp)
                    val active = state.recentRuns.any { it.workflowId == workflow.id && it.status in listOf("running", "paused") }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        WorkflowButton("编辑", enabled = !state.busy && !active, action = controller::beginEdit)
                        WorkflowButton("导出 ZIP", enabled = !state.busy) {
                            val chooser = JFileChooser().apply { selectedFile = File(workflow.name.replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".lingji.zip") }
                            if (chooser.showSaveDialog(ownerWindow) == JFileChooser.APPROVE_OPTION) {
                                val file = chooser.selectedFile
                                if (file.exists()) confirm = "覆盖所选 ZIP 文件？" to { controller.exportZip(file) } else controller.exportZip(file)
                            }
                        }
                        WorkflowButton("删除", enabled = !state.busy && !active) {
                            confirm = "删除工作流「${workflow.name}」及其图示？删除会同步到其他设备；运行记录保留在本机。" to { controller.requestDelete(workflow.id) }
                        }
                    }
                    if (active) Text("有运行或暂停中的任务，终止后才能编辑/删除。", color = InkSoft, fontSize = 12.sp)
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(state.nodes, key = { it.id }) { node ->
                            val sub = remember(node.markdown) { WorkflowMarkdown.parse(node.markdown).subWorkflow }
                            val child = sub?.let { WorkflowReferences.resolve(it, state.workflows) }
                            WorkflowCard {
                                Text("${node.orderIndex + 1}. ${node.name}", color = Ink, fontWeight = FontWeight.SemiBold)
                                if (sub != null) Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        child?.let { "子工作流：${it.name}" }
                                            ?: "子工作流：${sub.name.ifBlank { sub.workflowId }}（本机未找到）",
                                        color = if (child != null) Accent else MaterialTheme.colorScheme.error, fontSize = 12.sp
                                    )
                                    if (child != null) TextButton(enabled = !state.busy, onClick = { controller.select(child.id) }) { Text("查看/编辑") }
                                }
                                WorkflowPreview(controller, node.workflowId, node.markdown)
                            }
                        }
                    }
                    if (state.images.isNotEmpty()) Row(Modifier.height(95.dp).horizontalScroll(rememberScrollState())) {
                        state.images.forEachIndexed { index, uri ->
                            Column(Modifier.width(100.dp)) { ChatImage(uri, Modifier.height(60.dp)); TextButton(onClick = { controller.removeImage(index) }) { Text("移除") } }
                        }
                    }
                    NativeImeTextField(state.input, controller::setInput, ownerWindow = ownerWindow, singleLine = false,
                        submitOnEnter = false, height = 64.dp, placeholder = "本次运行补充说明（可选）")
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WorkflowButton("附图", enabled = !state.busy) { image(controller::attach, false) }
                        WorkflowButton("粘贴图片", enabled = !state.busy) { image(controller::attach, true) }
                        WorkflowButton("运行", primary = true, enabled = !state.busy) {
                            confirm = "此工作流将在 Windows 上读取和操控前台窗口，截图及节点图示可能发送给当前模型。请先关闭隐私界面，确认工作流内容可信后继续。" to controller::start
                        }
                    }
                } else Box(Modifier.fillMaxSize().background(CardWhite, RoundedCornerShape(18.dp)), Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Box(Modifier.size(58.dp).background(AccentSoft, RoundedCornerShape(19.dp)), Alignment.Center) { Glyph(Mark.Flow, Accent, 32) }
                        Text("将常用任务保存为工作流", fontWeight = FontWeight.SemiBold, color = Ink, fontSize = 21.sp)
                        Text("为每一步添加说明、图示和完成条件，也可以导入手机端的 ZIP 文件。", color = InkSoft, fontSize = 13.sp)
                        DeskButton("新建工作流", Mark.Plus, primary = true) { if (!state.busy) controller.newWorkflow() }
                    }
                }
            }
        }
    }
    confirm?.let { (message, action) ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("请确认") }, text = { Text(message) },
            confirmButton = { TextButton(onClick = { confirm = null; action() }) { Text("继续") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } })
    }
    state.deletePrompt?.let { prompt ->
        AlertDialog(onDismissRequest = controller::dismissDeletePrompt, title = { Text("子工作流仍被引用") },
            text = {
                Text("「${prompt.workflow.name}」正被 ${prompt.referencedBy.joinToString("、")} 引用。删除后这些工作流运行到该节点会失败；已有运行记录不受影响。")
            },
            confirmButton = { TextButton(onClick = controller::confirmDeletePrompt) { Text("仍然删除") } },
            dismissButton = { TextButton(onClick = controller::dismissDeletePrompt) { Text("取消") } })
    }
}

@Composable
private fun WorkflowEditor(editor: WorkflowController.Editor, workflows: List<Workflow>, busy: Boolean, owner: Window,
    onEdit: (WorkflowController.Editor) -> Unit, onSave: () -> Unit, onCancel: () -> Unit,
    onOpenWorkflow: (Workflow) -> Unit, onImage: (Int, Boolean) -> Unit) {
    fun nodeEdit(index: Int, node: WorkflowController.NodeDraft) = onEdit(editor.copy(nodes = editor.nodes.mapIndexed { i, old -> if (i == index) node else old }))
    var addMenu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WorkflowButton("保存", primary = true, enabled = !busy, action = onSave)
            WorkflowButton("取消", enabled = !busy, action = onCancel)
            Box {
                WorkflowButton("添加节点 ▾", enabled = !busy) { addMenu = true }
                DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                    DropdownMenuItem(text = { Text("添加节点") }, onClick = {
                        addMenu = false
                        onEdit(editor.copy(nodes = editor.nodes + WorkflowController.NodeDraft()))
                    })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("添加工作流（递归调用）") }, enabled = false, onClick = {})
                    val candidates = workflows.filter { it.id != editor.id }
                    if (candidates.isEmpty()) {
                        DropdownMenuItem(text = { Text("还没有可引用的工作流", fontSize = 12.sp) }, enabled = false, onClick = {})
                    } else candidates.forEach { target ->
                        DropdownMenuItem(text = { Text(target.name, fontSize = 13.sp) }, onClick = {
                            addMenu = false
                            val ref = WorkflowMarkdown.SubWorkflowRef(target.id, target.name)
                            val name = WorkflowReferences.uniqueNodeName(
                                "调用「${target.name}」", editor.nodes.map { it.name })
                            onEdit(editor.copy(nodes = editor.nodes + WorkflowController.NodeDraft(
                                name = name, markdown = WorkflowMarkdown.subWorkflowMarkdown(ref))))
                        })
                    }
                }
            }
        }
        Text("沿用安卓四字段 Markdown；代理者保留「手机操作」，在此由 Windows 同名工具执行。节点按名称跳转，重命名后请同步修改跳转目标。「添加工作流」生成子流程节点，运行时进入子流程执行完再返回本节点。", color = InkSoft, fontSize = 12.sp)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                NativeImeTextField(editor.name, { onEdit(editor.copy(name = it)) }, ownerWindow = owner, placeholder = "工作流名称")
                Spacer(Modifier.height(8.dp))
                NativeImeTextField(editor.description, { onEdit(editor.copy(description = it)) }, ownerWindow = owner, placeholder = "工作流描述")
            }
            items(editor.nodes.size, key = { editor.nodes[it].id }) { index ->
                val node = editor.nodes[index]
                val sub = remember(node.markdown) { WorkflowMarkdown.parse(node.markdown).subWorkflow }
                val child = sub?.let { WorkflowReferences.resolve(it, workflows) }
                WorkflowCard {
                    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Text("节点 ${index + 1}", color = Ink, fontWeight = FontWeight.SemiBold)
                        TextButton(enabled = !busy && index > 0, onClick = {
                            val nodes = editor.nodes.toMutableList(); nodes[index] = nodes[index - 1]; nodes[index - 1] = node; onEdit(editor.copy(nodes = nodes))
                        }) { Text("上移") }
                        TextButton(enabled = !busy && index < editor.nodes.lastIndex, onClick = {
                            val nodes = editor.nodes.toMutableList(); nodes[index] = nodes[index + 1]; nodes[index + 1] = node; onEdit(editor.copy(nodes = nodes))
                        }) { Text("下移") }
                        TextButton(enabled = !busy && editor.nodes.size > 1, onClick = { onEdit(editor.copy(nodes = editor.nodes.filterIndexed { i, _ -> i != index })) }) { Text("移除节点") }
                        TextButton(enabled = !busy, onClick = { onImage(index, false) }) { Text("插入图示") }
                        TextButton(enabled = !busy, onClick = { onImage(index, true) }) { Text("粘贴图示") }
                    }
                    if (sub != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (child != null) "子工作流：${child.name}" else "子工作流：${sub.name.ifBlank { sub.workflowId }}（本机未找到，运行会失败）",
                                color = if (child != null) Accent else MaterialTheme.colorScheme.error, fontSize = 12.sp
                            )
                            if (child != null) TextButton(enabled = !busy, onClick = { onOpenWorkflow(child) }) { Text("查看/编辑") }
                        }
                    }
                    NativeImeTextField(node.name, { nodeEdit(index, node.copy(name = it)) }, ownerWindow = owner, placeholder = "节点名称")
                    NativeImeTextField(node.markdown, { nodeEdit(index, node.copy(markdown = it)) }, ownerWindow = owner,
                        singleLine = false, submitOnEnter = false, height = 290.dp, mirrorMaxLines = 16)
                    Text("Enter 换行；点击框外结束编辑。图片在保存时转为 lingji://img 资产。", color = InkSoft, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun WorkflowPreview(controller: WorkflowController, id: String, markdown: String) {
    val parsed = remember(markdown) { WorkflowMarkdown.parse(markdown) }
    var images by remember(id, markdown) { mutableStateOf<List<String>>(emptyList()) }
    var missing by remember(id, markdown) { mutableStateOf(0) }
    LaunchedEffect(id, markdown) {
        val resolved = withContext(Dispatchers.IO) { parsed.images.map { if (WorkflowMarkdown.isAssetRef(it)) controller.assets.read(id, it) else it } }
        images = resolved.filterNotNull(); missing = resolved.count { it == null }
    }
    MarkdownView(parsed.plainMarkdown.replace(Regex("(?m)^#(描述|代理者|操作与结束条件|下个节点名称|子工作流)"), "### $1"), scrollable = false)
    images.forEach { ChatImage(it) }
    if (missing > 0) Text("$missing 张图示尚未下载或已缺失，请检查工作流同步。", fontSize = 12.sp, color = InkSoft)
}

@Composable
private fun WorkflowCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = CardWhite, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, Outline)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun WorkflowButton(text: String, primary: Boolean = false, enabled: Boolean = true, action: () -> Unit) {
    Button(action, enabled = enabled, shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, if (primary) Accent else Outline),
        colors = ButtonDefaults.buttonColors(containerColor = if (primary) Accent else CardWhite, contentColor = if (primary) Color.White else Ink)) { Text(text, fontSize = 12.sp) }
}

private fun workflowStatus(run: WorkflowRun): String = when (run.status) {
    "running" -> "执行中"; "paused" -> "等待回答"; "done" -> "已完成"; "aborted" -> "已终止"; else -> "失败"
}
