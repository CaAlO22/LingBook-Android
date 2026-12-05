package com.lingji.app.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.lingji.app.R
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.agent.workflow.WorkflowReferences
import com.lingji.app.ui.components.MarkdownView
import com.lingji.app.ui.components.ModeChip
import com.lingji.app.ui.components.OwnedBitmapState
import com.lingji.app.ui.components.WorkflowMarkdownImages
import com.lingji.app.ui.components.WorkflowMarkdownVisualTransformation
import com.lingji.app.ui.components.decodeBase64Image
import com.lingji.app.ui.components.rememberOwnedBitmapState
import com.lingji.app.ui.viewmodel.WorkflowViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkflowListScreen(
    onBack: () -> Unit,
    onEdit: (String?) -> Unit,
    onOpenRun: (String) -> Unit,
    onOpenHistory: () -> Unit,
    viewModel: WorkflowViewModel = hiltViewModel()
) {
    val workflows by viewModel.workflows.collectAsState()
    val activeRuns by viewModel.activeRuns.collectAsState()
    val message by viewModel.message.collectAsState()
    val deletePrompt by viewModel.deletePrompt.collectAsState()
    val context = LocalContext.current
    var exportTarget by remember { mutableStateOf<com.lingji.app.data.db.entities.AgentWorkflowEntity?>(null) }

    // 导入：任意 zip（部分文件管理器给 octet-stream，故带兜底 MIME）
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.importWorkflow(it) }
    }
    // 导出：用户选择保存位置后写入
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val target = exportTarget
        exportTarget = null
        if (target != null && uri != null) viewModel.exportWorkflow(target.id, uri)
    }

    LaunchedEffect(Unit) { viewModel.loadWorkflows() }
    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.consumeMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.workflow_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    IconButton(onClick = {
                        importLauncher.launch(
                            arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")
                        )
                    }) {
                        Icon(Icons.Default.FileUpload, contentDescription = stringResource(R.string.workflow_import))
                    }
                    IconButton(onClick = onOpenHistory) {
                        Icon(Icons.Default.History, contentDescription = stringResource(R.string.workflow_history))
                    }
                    IconButton(onClick = { onEdit(null) }) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.workflow_new))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (activeRuns.isNotEmpty()) {
                item {
                    Text(
                        stringResource(R.string.workflow_active_runs),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                items(activeRuns, key = { it.id }) { run ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    workflows.find { it.id == run.workflowId }?.name ?: run.workflowId,
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    stringResource(
                                        if (run.status == "paused") R.string.workflow_status_paused
                                        else R.string.workflow_status_running
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            TextButton(onClick = { onOpenRun(run.id) }) {
                                Text(stringResource(R.string.workflow_view))
                            }
                        }
                    }
                }
            }
            if (workflows.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.workflow_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 24.dp)
                    )
                }
            }
            items(workflows, key = { it.id }) { workflow ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(workflow.name, style = MaterialTheme.typography.titleMedium)
                        if (workflow.description.isNotBlank()) {
                            Text(
                                workflow.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = { viewModel.startRun(workflow.id, onOpenRun) }) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(stringResource(R.string.workflow_run), modifier = Modifier.padding(start = 4.dp))
                            }
                            TextButton(onClick = { onEdit(workflow.id) }) {
                                Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(stringResource(R.string.workflow_edit), modifier = Modifier.padding(start = 4.dp))
                            }
                            TextButton(onClick = {
                                exportTarget = workflow
                                exportLauncher.launch(viewModel.exportFileName(workflow.name))
                            }) {
                                Icon(
                                    Icons.Default.FileDownload,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    stringResource(R.string.workflow_export),
                                    modifier = Modifier.padding(start = 4.dp)
                                )
                            }
                            TextButton(onClick = { viewModel.requestDelete(workflow) }) {
                                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(stringResource(R.string.workflow_delete), modifier = Modifier.padding(start = 4.dp))
                            }
                        }
                    }
                }
            }
            item { androidx.compose.foundation.layout.Spacer(modifier = Modifier.size(24.dp)) }
        }
    }

    deletePrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissDeletePrompt() },
            title = { Text(stringResource(R.string.workflow_delete)) },
            text = {
                Column {
                    Text(stringResource(R.string.workflow_delete_confirm, prompt.workflow.name))
                    if (prompt.referencedBy.isNotEmpty()) {
                        Text(
                            stringResource(
                                R.string.workflow_delete_referenced,
                                prompt.referencedBy.joinToString("、")
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.confirmDeletePrompt() }) {
                    Text(stringResource(R.string.workflow_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissDeletePrompt() }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkflowHistoryScreen(
    onBack: () -> Unit,
    onOpenRun: (String) -> Unit,
    viewModel: WorkflowViewModel = hiltViewModel()
) {
    val history by viewModel.history.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current
    val timeFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

    LaunchedEffect(Unit) { viewModel.loadHistory() }
    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.consumeMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.workflow_history)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (history.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.workflow_history_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 24.dp)
                    )
                }
            }
            items(history, key = { it.run.id }) { item ->
                val run = item.run
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.workflowName, style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(workflowStatusRes(run.status)) + " · " +
                                    WorkflowReferences.displayNodeName(run.currentNodeName),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                timeFormat.format(Date(run.updatedAt)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (run.input.isNotBlank()) {
                                Text(
                                    run.input.replace('\n', ' ').take(60),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                        TextButton(onClick = { onOpenRun(run.id) }) {
                            Text(stringResource(R.string.workflow_view))
                        }
                    }
                }
            }
            item { androidx.compose.foundation.layout.Spacer(modifier = Modifier.size(24.dp)) }
        }
    }
}

@StringRes
private fun workflowStatusRes(status: String): Int = when (status) {
    "running" -> R.string.workflow_status_running
    "paused" -> R.string.workflow_status_paused
    "done" -> R.string.workflow_status_done
    "aborted" -> R.string.workflow_status_aborted
    else -> R.string.workflow_status_failed
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkflowEditScreen(
    workflowId: String?,
    onBack: () -> Unit,
    onOpenWorkflow: (String) -> Unit = {},
    viewModel: WorkflowViewModel = hiltViewModel()
) {
    val editor by viewModel.editor.collectAsState()
    val workflows by viewModel.workflows.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var editingNode by remember { mutableIntStateOf(-1) }
    var nodeDraft by remember { mutableStateOf(WorkflowViewModel.NodeDraft()) }
    var nodePreview by remember { mutableStateOf(false) }
    var addMenuOpen by remember { mutableStateOf(false) }
    // -2 关闭；-1 追加子工作流节点；>=0 替换指定节点
    var pickerFor by remember { mutableIntStateOf(-2) }
    var subEditing by remember { mutableIntStateOf(-1) }
    val imagePlaceholder = stringResource(R.string.workflow_image_placeholder)
    val markdownTransformation = remember(imagePlaceholder) {
        WorkflowMarkdownVisualTransformation(imagePlaceholder)
    }
    // 信息岛：小屏 / 横屏下节点弹窗高度不足，内容统一放进可滚动区域，
    // 避免「插入模板 / 添加图示」等按钮与帮助文案被挤出屏幕。
    val configuration = LocalConfiguration.current
    val compactDialog = configuration.screenHeightDp < 720
    val dialogMaxHeight = (configuration.screenHeightDp.dp - 190.dp).coerceAtLeast(180.dp)

    LaunchedEffect(workflowId) { viewModel.openEditor(workflowId) }
    LaunchedEffect(Unit) { viewModel.loadWorkflows() }
    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.consumeMessage()
        }
    }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        // 记录发起选择时的节点，解码期间用户若切换/关闭了编辑对象则丢弃结果
        val targetNode = editingNode
        if (uri != null && targetNode >= 0) {
            scope.launch {
                val dataUri = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            val original = BitmapFactory.decodeStream(input) ?: return@runCatching null
                            val maxSide = 1024
                            val scale = minOf(1f, maxSide.toFloat() / maxOf(original.width, original.height))
                            val scaled = if (scale < 1f) {
                                Bitmap.createScaledBitmap(
                                    original,
                                    (original.width * scale).toInt().coerceAtLeast(1),
                                    (original.height * scale).toInt().coerceAtLeast(1),
                                    true
                                ).also { original.recycle() }
                            } else original
                            val out = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                            scaled.recycle()
                            "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        }
                    }.getOrNull()
                }
                if (dataUri != null && editingNode == targetNode) {
                    nodeDraft = nodeDraft.copy(markdown = nodeDraft.markdown + "\n![图示]($dataUri)")
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.workflow_edit)) },
                navigationIcon = {
                    IconButton(onClick = {
                        viewModel.closeEditor()
                        onBack()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    TextButton(onClick = { viewModel.saveEditor(onBack) }) {
                        Text(stringResource(R.string.workflow_save))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        val state = editor
        if (state == null) {
            Column(modifier = Modifier.fillMaxSize().padding(padding)) {}
            return@Scaffold
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                OutlinedTextField(
                    value = state.name,
                    onValueChange = { v -> viewModel.updateEditor { it.copy(name = v) } },
                    label = { Text(stringResource(R.string.workflow_name_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
            }
            item {
                OutlinedTextField(
                    value = state.description,
                    onValueChange = { v -> viewModel.updateEditor { it.copy(description = v) } },
                    label = { Text(stringResource(R.string.workflow_desc_hint)) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item {
                Text(
                    stringResource(R.string.workflow_nodes),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            items(state.nodes.size, key = { state.nodes[it].id }) { index ->
                val node = state.nodes[index]
                val parsed = remember(node.markdown) {
                    com.lingji.agent.workflow.WorkflowMarkdown.parse(node.markdown)
                }
                val subRef = parsed.subWorkflow
                val subTarget = subRef?.let { ref ->
                    workflows.firstOrNull { it.id == ref.workflowId }
                        ?: workflows.firstOrNull { it.name.equals(ref.name, ignoreCase = true) }
                }
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${index + 1}. ${node.name.ifBlank { "（未命名）" }}", style = MaterialTheme.typography.bodyLarge)
                            if (subRef != null) {
                                val label = subTarget?.name ?: subRef.name.ifBlank { subRef.workflowId }
                                Text(
                                    "子工作流：$label" + if (subTarget == null) "（已删除，运行会失败）" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (subTarget == null) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.primary
                                )
                                if (parsed.description.isNotBlank()) {
                                    Text(
                                        parsed.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2
                                    )
                                }
                                Text(
                                    "其全部节点完成后 → " + parsed.nextTargets.joinToString(";").ifBlank { "?" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                if (parsed.description.isNotBlank()) {
                                    Text(
                                        parsed.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2
                                    )
                                }
                                Text(
                                    "代理：${parsed.agent.ifBlank { "?" }} → ${parsed.nextTargets.joinToString(";").ifBlank { "?" }}" +
                                        if (parsed.images.isNotEmpty()) " · ${parsed.images.size} 张图示" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        IconButton(onClick = {
                            if (index > 0) viewModel.updateEditor {
                                val list = it.nodes.toMutableList()
                                list.add(index - 1, list.removeAt(index))
                                it.copy(nodes = list)
                            }
                        }) { Icon(Icons.Default.ArrowUpward, contentDescription = null, modifier = Modifier.size(18.dp)) }
                        IconButton(onClick = {
                            if (index < state.nodes.size - 1) viewModel.updateEditor {
                                val list = it.nodes.toMutableList()
                                list.add(index + 1, list.removeAt(index))
                                it.copy(nodes = list)
                            }
                        }) { Icon(Icons.Default.ArrowDownward, contentDescription = null, modifier = Modifier.size(18.dp)) }
                        IconButton(onClick = {
                            if (subRef != null) {
                                subEditing = index
                            } else {
                                editingNode = index
                                nodeDraft = node
                                nodePreview = false
                            }
                        }) { Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp)) }
                        IconButton(onClick = {
                            viewModel.updateEditor {
                                it.copy(nodes = it.nodes.filterIndexed { i, _ -> i != index })
                            }
                        }) { Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp)) }
                    }
                }
            }
            item {
                Box {
                    OutlinedButton(
                        onClick = { addMenuOpen = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            stringResource(R.string.workflow_add_node),
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = addMenuOpen,
                        onDismissRequest = { addMenuOpen = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.workflow_add_node)) },
                            onClick = {
                                addMenuOpen = false
                                val newIndex = state.nodes.size
                                viewModel.updateEditor {
                                    it.copy(nodes = it.nodes + WorkflowViewModel.NodeDraft())
                                }
                                editingNode = newIndex
                                nodeDraft = WorkflowViewModel.NodeDraft()
                                nodePreview = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.workflow_add_subflow)) },
                            onClick = {
                                addMenuOpen = false
                                pickerFor = -1
                            }
                        )
                    }
                }
            }
            item { androidx.compose.foundation.layout.Spacer(modifier = Modifier.size(24.dp)) }
        }
    }

    if (editingNode >= 0) {
        AlertDialog(
            onDismissRequest = {
                editingNode = -1
                nodePreview = false
            },
            title = { Text(stringResource(R.string.workflow_node_edit_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = dialogMaxHeight)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = nodeDraft.name,
                        onValueChange = { nodeDraft = nodeDraft.copy(name = it) },
                        label = { Text(stringResource(R.string.workflow_node_name_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Surface(
                            shape = RoundedCornerShape(percent = 50),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(2.dp)
                            ) {
                                ModeChip(
                                    label = stringResource(R.string.workflow_mode_edit),
                                    selected = !nodePreview,
                                    onClick = { nodePreview = false }
                                )
                                ModeChip(
                                    label = stringResource(R.string.workflow_mode_preview),
                                    selected = nodePreview,
                                    onClick = { nodePreview = true }
                                )
                            }
                        }
                    }
                    // 操作按钮放在输入框上方：矮屏上正文一多也不会把「添加图示」挤出视野
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            nodeDraft = nodeDraft.copy(markdown = com.lingji.agent.workflow.WorkflowMarkdown.TEMPLATE)
                        }) {
                            Text(stringResource(R.string.workflow_insert_template))
                        }
                        OutlinedButton(onClick = { imagePicker.launch("image/*") }) {
                            Text(stringResource(R.string.workflow_add_image))
                        }
                    }
                    if (nodePreview) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 200.dp, max = if (compactDialog) 240.dp else 360.dp),
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                        ) {
                            Column(
                                modifier = Modifier
                                    .verticalScroll(rememberScrollState())
                                    .padding(12.dp)
                            ) {
                                MarkdownView(
                                    markdown = remember(nodeDraft.markdown, editor?.workflowId) {
                                        viewModel.resolvePreview(nodeDraft.markdown)
                                    },
                                    textColor = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    } else {
                        OutlinedTextField(
                            value = nodeDraft.markdown,
                            // 信息岛：图示占位符被删坏时立即整段移除残片，
                            // 否则底层 base64 会直接铺进输入框导致卡死
                            onValueChange = {
                                nodeDraft = nodeDraft.copy(markdown = WorkflowMarkdownImages.removeBroken(it))
                            },
                            label = { Text(stringResource(R.string.workflow_node_markdown_hint)) },
                            visualTransformation = markdownTransformation,
                            minLines = if (compactDialog) 5 else 8,
                            maxLines = if (compactDialog) 9 else 14,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Text(
                        stringResource(R.string.workflow_markdown_help),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val index = editingNode
                    viewModel.updateEditor {
                        it.copy(nodes = it.nodes.mapIndexed { i, n -> if (i == index) nodeDraft else n })
                    }
                    editingNode = -1
                    nodePreview = false
                }) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    editingNode = -1
                    nodePreview = false
                }) { Text(stringResource(android.R.string.cancel)) }
            }
        )
    }

    // 子工作流节点：查看引用目标、打开编辑或更换
    if (subEditing >= 0) {
        val node = editor?.nodes?.getOrNull(subEditing)
        val ref = node?.let { WorkflowMarkdown.parse(it.markdown).subWorkflow }
        val target = ref?.let { value ->
            workflows.firstOrNull { it.id == value.workflowId }
                ?: workflows.firstOrNull { it.name.equals(value.name, ignoreCase = true) }
        }
        AlertDialog(
            onDismissRequest = { subEditing = -1 },
            title = { Text(node?.name ?: stringResource(R.string.workflow_subflow_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "子工作流：" + (target?.name ?: ref?.name?.ifBlank { ref.workflowId }.orEmpty())
                    )
                    if (target == null) {
                        Text(
                            stringResource(R.string.workflow_subflow_missing),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (ref != null) {
                        Text(
                            "引用 id：${ref.workflowId}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = {
                        pickerFor = subEditing
                        subEditing = -1
                    }) { Text(stringResource(R.string.workflow_subflow_change)) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = target != null,
                    onClick = {
                        target?.let { onOpenWorkflow(it.id) }
                        subEditing = -1
                    }
                ) { Text(stringResource(R.string.workflow_subflow_open)) }
            },
            dismissButton = {
                TextButton(onClick = { subEditing = -1 }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    // 选择已有工作流作为子流程；排除自身（间接环由保存前校验拦截）
    if (pickerFor >= -1) {
        val editingId = editor?.workflowId
        val candidates = workflows.filter { it.id != editingId }
        AlertDialog(
            onDismissRequest = { pickerFor = -2 },
            title = { Text(stringResource(R.string.workflow_subflow_pick)) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (candidates.isEmpty()) {
                        Text(stringResource(R.string.workflow_subflow_empty))
                    }
                    candidates.forEach { candidate ->
                        OutlinedButton(
                            onClick = {
                                val ref = WorkflowMarkdown.SubWorkflowRef(candidate.id, candidate.name)
                                val replacing = pickerFor
                                viewModel.updateEditor { current ->
                                    if (replacing < 0) {
                                        val name = WorkflowReferences.uniqueNodeName(
                                            "调用「${candidate.name}」",
                                            current.nodes.map { it.name }
                                        )
                                        current.copy(
                                            nodes = current.nodes + WorkflowViewModel.NodeDraft(
                                                name = name,
                                                markdown = WorkflowMarkdown.subWorkflowMarkdown(ref)
                                            )
                                        )
                                    } else {
                                        current.copy(
                                            nodes = current.nodes.mapIndexed { i, draft ->
                                                if (i != replacing) draft else {
                                                    val next = WorkflowMarkdown.parse(draft.markdown)
                                                        .nextTargets.firstOrNull() ?: WorkflowMarkdown.END
                                                    draft.copy(
                                                        markdown = WorkflowMarkdown.subWorkflowMarkdown(ref, next)
                                                    )
                                                }
                                            }
                                        )
                                    }
                                }
                                pickerFor = -2
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(candidate.name)
                                if (candidate.description.isNotBlank()) {
                                    Text(
                                        candidate.description,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { pickerFor = -2 }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkflowRunScreen(
    runId: String,
    onBack: () -> Unit,
    viewModel: WorkflowViewModel = hiltViewModel()
) {
    val view by viewModel.runView.collectAsState()
    val message by viewModel.message.collectAsState()
    val pollTick by viewModel.runPollTick.collectAsState()
    val chatting by viewModel.chatting.collectAsState()
    val context = LocalContext.current
    var answer by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    // 对话进行中（状态仍是终态）也保持轮询，等回复落库后再停
    LaunchedEffect(runId, pollTick, chatting) {
        while (isActive) {
            viewModel.loadRun(runId)
            val status = viewModel.runView.value?.run?.status
            if (!chatting && (status == "done" || status == "failed" || status == "aborted")) break
            delay(1500)
        }
    }
    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.consumeMessage()
        }
    }
    val messages = view?.messages ?: emptyList()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(view?.workflowName ?: stringResource(R.string.workflow_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        // 信息岛：键盘弹出时整页随 IME 上抬，回答输入框不会被键盘盖住。
        // Scaffold 的内边距已扣掉系统栏，先消费掉再叠加 imePadding，避免底部重复留白。
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
                .padding(horizontal = 16.dp)
        ) {
            val run = view?.run
            if (run != null) {
                val statusText = stringResource(workflowStatusRes(run.status))
                val nodeTitle = run.currentNodeName.ifBlank {
                    view?.nodeTitles?.getOrNull(run.currentNodeIndex) ?: ""
                }.let { WorkflowReferences.displayNodeName(it) }
                Text(
                    stringResource(
                        R.string.workflow_node_progress,
                        run.currentNodeIndex + 1,
                        view?.nodeTitles?.size ?: 0,
                        nodeTitle
                    ) + " · " + statusText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 6.dp)
                )
            }
            // 记事本：模型在节点之间交接的信息，只读展示。运行中会随日志轮询一起刷新。
            val notebook = view?.notebook.orEmpty()
            if (notebook.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .padding(10.dp)
                            .heightIn(max = 180.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            stringResource(R.string.workflow_notebook_title, notebook.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        notebook.forEach { entry ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    entry.entryKey,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                                Text(
                                    entry.value,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                                Text(
                                    stringResource(R.string.workflow_notebook_from, entry.nodeName),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.7f)
                                )
                            }
                        }
                    }
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(messages, key = { it.id }) { msg ->
                    if (msg.role == "system") {
                        Text(
                            msg.content,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (msg.role == "user") MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                if (msg.imageUri != null) {
                                    RunLogImage(
                                        image = msg.imageUri,
                                        modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)
                                    )
                                }
                                if (msg.content.isNotBlank()) {
                                    Text(msg.content, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
            }
            if (run?.status == "paused") {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        run.pendingQuestion?.let {
                            Text(it, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (run.pendingImage != null) {
                            RunLogImage(
                                image = run.pendingImage,
                                modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp).padding(top = 8.dp)
                            )
                        }
                        OutlinedTextField(
                            value = answer,
                            onValueChange = { answer = it },
                            label = { Text(stringResource(R.string.workflow_answer_hint)) },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = { viewModel.cancelRun(runId) }) {
                                Text(stringResource(R.string.workflow_abort))
                            }
                            TextButton(onClick = {
                                viewModel.answer(runId, answer)
                                answer = ""
                            }) { Text(stringResource(R.string.workflow_send)) }
                        }
                    }
                }
            } else if (run?.status == "running") {
                OutlinedButton(
                    onClick = { viewModel.cancelRun(runId) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
                ) {
                    Text(stringResource(R.string.workflow_abort))
                }
            } else if (run != null) {
                // 已结束/被中断：发消息是普通对话，不自动续跑；恢复由助手显式调用 resume_workflow
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                        Text(
                            stringResource(R.string.workflow_chat_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = answer,
                                onValueChange = { answer = it },
                                placeholder = { Text(stringResource(R.string.workflow_continue_hint)) },
                                maxLines = 4,
                                modifier = Modifier.weight(1f),
                                enabled = !chatting
                            )
                            if (chatting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(22.dp).padding(start = 8.dp)
                                )
                            } else {
                                TextButton(
                                    onClick = {
                                        viewModel.chat(runId, answer)
                                        answer = ""
                                    },
                                    enabled = answer.isNotBlank()
                                ) { Text(stringResource(R.string.workflow_send)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
/**
 * 运行记录里的截图/附图。
 *
 * Coil 2.6 没有 data: 协议的 Fetcher，直接给 AsyncImage 只会静默空白；
 * 截图和数据 URI 统一走项目已有的 [decodeBase64Image] 在 IO 线程解码后再渲染。
 *
 * 位图不再在本页自行 `recycle()`：滚出屏幕时由 [rememberOwnedBitmapState] 按笔记 / 聊天
 * 同一套 [com.lingji.app.ui.components.BitmapRelease] 策略登记延迟释放，既不常驻也不会在
 * 还有帧没画完时把位图抽走（Canvas: trying to use a recycled bitmap）。
 */
@Composable
private fun RunLogImage(image: String, modifier: Modifier = Modifier) {
    val state = rememberOwnedBitmapState(image) {
        if (isInlineDataImage(image)) decodeBase64Image(image) else null
    }
    when {
        state is OwnedBitmapState.Ready && !state.bitmap.isRecycled -> Image(
            bitmap = state.bitmap.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = modifier
        )
        // Loading，以及理论上不该再出现的“已解码但位图已被别处回收”，都退回占位而不是画坏图
        state is OwnedBitmapState.Ready -> RunLogImagePlaceholder(R.string.processing_image, modifier)
        state is OwnedBitmapState.Loading -> RunLogImagePlaceholder(R.string.processing_image, modifier)
        else -> RunLogImagePlaceholder(runLogImageFailure(image), modifier)
    }
}

/** 只有 `data:image/` 内联图片才值得解码；工作流截图与用户附图都是这一类。 */
private fun isInlineDataImage(image: String): Boolean =
    image.isNotBlank() && image.startsWith("data:image/", ignoreCase = true)

/** 没出图时的具体原因，供占位文案区分“没有图 / 不是图片 / 图片读坏了”。 */
@StringRes
private fun runLogImageFailure(image: String): Int = when {
    image.isBlank() -> R.string.workflow_run_image_empty
    !image.startsWith("data:image/", ignoreCase = true) -> R.string.workflow_run_image_unsupported
    else -> R.string.image_load_failed
}

@Composable
private fun RunLogImagePlaceholder(@StringRes textRes: Int, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(12.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(textRes),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}
