package com.lingji.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.net.Uri
import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowNode
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.agent.workflow.WorkflowReferences
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.db.dao.WorkflowNotebookDao
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity
import com.lingji.app.data.db.entities.WorkflowNotebookEntryEntity
import com.lingji.app.data.db.entities.WorkflowRunEntity
import com.lingji.app.data.db.entities.WorkflowRunMessageEntity
import com.lingji.app.data.workflow.WorkflowArchiveManager
import com.lingji.app.data.workflow.WorkflowAssets
import com.lingji.app.data.workflow.WorkflowImportResult
import com.lingji.app.domain.workflow.WorkflowRunner
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class WorkflowViewModel @Inject constructor(
    private val workflowDao: WorkflowDao,
    private val runDao: WorkflowRunDao,
    private val notebookDao: WorkflowNotebookDao,
    private val runner: WorkflowRunner,
    private val assets: WorkflowAssets,
    private val archiveManager: WorkflowArchiveManager
) : ViewModel() {

    data class NodeDraft(
        val id: String = UUID.randomUUID().toString(),
        val name: String = "",
        val markdown: String = com.lingji.agent.workflow.WorkflowMarkdown.TEMPLATE
    )

    data class EditorState(
        val workflowId: String?,
        val name: String,
        val description: String,
        val nodes: List<NodeDraft>
    )

    data class RunView(
        val run: WorkflowRunEntity,
        val workflowName: String,
        val nodeTitles: List<String>,
        val messages: List<WorkflowRunMessageEntity>,
        /** 本次运行的记事本条目（节点之间交接的信息），按最近更新排列。 */
        val notebook: List<WorkflowNotebookEntryEntity> = emptyList()
    )

    /** 历史记录条目：运行记录 + 所属工作流名称（工作流被删除时回退占位名）。 */
    data class HistoryItem(
        val run: WorkflowRunEntity,
        val workflowName: String
    )

    /** 删除确认：被其他工作流引用时列出引用方，避免误删导致引用悬空。 */
    data class DeletePrompt(
        val workflow: AgentWorkflowEntity,
        val referencedBy: List<String>
    )

    private val _workflows = MutableStateFlow<List<AgentWorkflowEntity>>(emptyList())
    val workflows: StateFlow<List<AgentWorkflowEntity>> = _workflows

    private val _deletePrompt = MutableStateFlow<DeletePrompt?>(null)
    val deletePrompt: StateFlow<DeletePrompt?> = _deletePrompt

    private val _activeRuns = MutableStateFlow<List<WorkflowRunEntity>>(emptyList())
    val activeRuns: StateFlow<List<WorkflowRunEntity>> = _activeRuns

    private val _editor = MutableStateFlow<EditorState?>(null)
    val editor: StateFlow<EditorState?> = _editor

    private val _runView = MutableStateFlow<RunView?>(null)
    val runView: StateFlow<RunView?> = _runView

    private val _history = MutableStateFlow<List<HistoryItem>>(emptyList())
    val history: StateFlow<List<HistoryItem>> = _history

    /** 执行页轮询次数：开始对话后自增，让页面重新进入轮询。 */
    private val _runPollTick = MutableStateFlow(0)
    val runPollTick: StateFlow<Int> = _runPollTick

    /** 结束/中断后的对话进行中；页面据此继续轮询并禁用发送。 */
    private val _chatting = MutableStateFlow(false)
    val chatting: StateFlow<Boolean> = _chatting

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    fun consumeMessage() {
        _message.value = null
    }

    fun loadWorkflows() {
        viewModelScope.launch {
            runner.recoverStaleRuns()
            _workflows.value = workflowDao.getAllOnce()
            _activeRuns.value = runDao.getActiveOnce()
        }
    }

    fun loadHistory() {
        viewModelScope.launch {
            val names = workflowDao.getAllOnce().associate { it.id to it.name }
            _history.value = runDao.getRecentOnce(HISTORY_LIMIT).map { run ->
                HistoryItem(run, names[run.workflowId] ?: "已删除的工作流")
            }
        }
    }

    fun openEditor(workflowId: String?) {
        viewModelScope.launch {
            if (workflowId == null) {
                _editor.value = EditorState(null, "", "", listOf(NodeDraft()))
                return@launch
            }
            val workflow = workflowDao.getByIdOnce(workflowId) ?: return@launch
            val nodes = workflowDao.getNodesOnce(workflowId).map { n ->
                NodeDraft(id = n.id, name = n.name, markdown = n.markdown)
            }
            _editor.value = EditorState(workflowId, workflow.name, workflow.description, nodes.ifEmpty { listOf(NodeDraft()) })
        }
    }

    fun updateEditor(transform: (EditorState) -> EditorState) {
        _editor.value = _editor.value?.let(transform)
    }

    /** 预览时把 `lingji://img/...` 解析回 data URI；文件缺失退化为文本。 */
    fun resolvePreview(markdown: String): String {
        val workflowId = _editor.value?.workflowId ?: return markdown
        return assets.resolveForDisplay(workflowId, markdown)
    }

    fun closeEditor() {
        _editor.value = null
    }

    fun saveEditor(onSaved: () -> Unit) {
        val state = _editor.value ?: return
        if (state.name.isBlank()) {
            _message.value = "请填写工作流名称"
            return
        }
        val nodes = state.nodes.filter { it.name.isNotBlank() || it.markdown.isNotBlank() }
        if (nodes.isEmpty()) {
            _message.value = "至少需要一个节点"
            return
        }
        val errors = WorkflowMarkdown.validate(nodes.map { it.name to it.markdown })
        if (errors.isNotEmpty()) {
            _message.value = errors.first()
            return
        }
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val workflowId = state.workflowId ?: UUID.randomUUID().toString()
            // 子流程引用：保存前检查环（A→B→A）；目标缺失允许保存，运行时给出可读原因
            if (nodes.any { WorkflowMarkdown.parse(it.markdown).isSubWorkflow }) {
                val (models, graph) = modelSnapshot()
                val refErrors = WorkflowReferences.validateForSave(
                    workflowId,
                    nodes.map { it.name.trim() to it.markdown },
                    graph,
                    models
                )
                if (refErrors.isNotEmpty()) {
                    _message.value = refErrors.first()
                    return@launch
                }
            }
            if (state.workflowId == null) {
                if (workflowDao.getByNameOnce(state.name.trim()) != null) {
                    _message.value = "已存在同名工作流"
                    return@launch
                }
                workflowDao.insert(
                    AgentWorkflowEntity(workflowId, state.name.trim(), state.description.trim(), now, now)
                )
            } else {
                workflowDao.update(workflowId, state.name.trim(), state.description.trim(), now)
                workflowDao.deleteNodesByWorkflow(workflowId)
            }
            nodes.forEachIndexed { i, draft ->
                workflowDao.insertNode(
                    WorkflowNodeEntity(
                        id = draft.id,
                        workflowId = workflowId,
                        orderIndex = i,
                        name = draft.name.trim(),
                        // 编辑器新插入的图片（data URI）在落库时转成资产引用，失败自动保留 base64
                        markdown = assets.migrateInlineImages(workflowId, draft.markdown.trim()),
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
            _editor.value = null
            loadWorkflows()
            onSaved()
        }
    }

    /** 提交删除；被引用时先弹确认，用户在对话框里确认后再带 force=true 删除。 */
    fun requestDelete(workflow: AgentWorkflowEntity) {
        viewModelScope.launch {
            val (_, graph) = modelSnapshot()
            val referencing = WorkflowReferences.referencingWorkflowIds(graph, workflow.id, workflow.name)
            if (referencing.isEmpty()) {
                deleteWorkflow(workflow.id)
            } else {
                val names = workflowDao.getAllOnce()
                    .filter { it.id in referencing }
                    .map { it.name }
                    .sorted()
                _deletePrompt.value = DeletePrompt(workflow, names)
            }
        }
    }

    fun dismissDeletePrompt() {
        _deletePrompt.value = null
    }

    fun confirmDeletePrompt() {
        val prompt = _deletePrompt.value ?: return
        _deletePrompt.value = null
        deleteWorkflow(prompt.workflow.id)
    }

    fun deleteWorkflow(id: String) {
        viewModelScope.launch {
            if (runDao.getActiveOnce().any { it.workflowId == id }) {
                _message.value = "该工作流有正在执行/暂停的运行，请先终止"
                return@launch
            }
            workflowDao.deleteNodesByWorkflow(id)
            workflowDao.deleteById(id)
            assets.deleteWorkflow(id)
            loadWorkflows()
        }
    }

    /**
     * 当前全部工作流模型与「工作流 id → 节点」映射。
     * 纯展示校验用，数量很小；避免在多个入口重复拼装。
     */
    private suspend fun modelSnapshot(): Pair<List<Workflow>, Map<String, List<WorkflowNode>>> {
        val entities = workflowDao.getAllOnce()
        val models = entities.map {
            Workflow(it.id, it.name, it.description, it.createdAt, it.updatedAt)
        }
        val graph = mutableMapOf<String, List<WorkflowNode>>()
        entities.forEach { entity ->
            graph[entity.id] = workflowDao.getNodesOnce(entity.id).map {
                WorkflowNode(
                    it.id, it.workflowId, it.orderIndex, it.name, it.markdown,
                    it.createdAt, it.updatedAt
                )
            }
        }
        return models to graph
    }

    fun startRun(workflowId: String, onStarted: (String) -> Unit) {
        viewModelScope.launch {
            try {
                val runId = runner.start(workflowId, announce = false)
                loadWorkflows()
                onStarted(runId)
            } catch (t: Throwable) {
                _message.value = t.message ?: "启动失败"
            }
        }
    }

    fun loadRun(runId: String) {
        viewModelScope.launch {
            val run = runDao.getByIdOnce(runId) ?: return@launch
            val workflow = workflowDao.getByIdOnce(run.workflowId)
            val nodes = workflowDao.getNodesOnce(run.workflowId)
            _runView.value = RunView(
                run = run,
                workflowName = workflow?.name ?: "工作流",
                nodeTitles = nodes.map { it.name },
                messages = runDao.getMessagesOnce(runId),
                notebook = notebookDao.entriesForRun(runId)
            )
        }
    }

    fun answer(runId: String, text: String) {
        if (text.isBlank()) return
        viewModelScope.launch {
            if (!runner.resume(runId, text.trim())) {
                _message.value = "当前运行不可恢复（可能已结束）"
            }
            loadRun(runId)
        }
    }

    fun cancelRun(runId: String) {
        viewModelScope.launch {
            runner.cancel(runId)
            loadRun(runId)
            loadWorkflows()
        }
    }

    /**
     * 已结束/被中断的运行里发消息：按普通对话处理，不自动续跑。
     * 是否恢复由 agent 看到中断上下文后显式调用 resume_workflow 决定。
     */
    fun chat(runId: String, text: String) {
        if (text.isBlank() || _chatting.value) return
        _chatting.value = true
        _runPollTick.value += 1
        viewModelScope.launch {
            try {
                if (!runner.chat(runId, text.trim())) {
                    _message.value = "当前运行不可对话（可能仍在执行或已暂停）"
                }
            } finally {
                _chatting.value = false
                loadRun(runId)
                loadWorkflows()
            }
        }
    }

    /** 导入 zip：始终新建工作流（id 重新生成），同名自动加序号，不覆盖本机已有数据。 */
    fun importWorkflow(uri: Uri) {
        viewModelScope.launch {
            when (val result = archiveManager.importFrom(uri)) {
                is WorkflowImportResult.Success -> {
                    val subNote = if (result.subWorkflowCount > 0) {
                        "，含 ${result.subWorkflowCount} 个子工作流"
                    } else {
                        ""
                    }
                    val assetNote = if (result.missingAssets.isEmpty()) "" else {
                        "；${result.missingAssets.size} 张图示缺失，将随同步补齐或降级显示"
                    }
                    val missingSubNote = if (result.missingSubWorkflows.isEmpty()) "" else {
                        "；以下子工作流未随包携带，需手动补齐：${result.missingSubWorkflows.joinToString("、")}"
                    }
                    _message.value =
                        "已导入工作流「${result.name}」（${result.nodeCount} 个节点$subNote）$assetNote$missingSubNote"
                    loadWorkflows()
                }
                is WorkflowImportResult.Failure -> _message.value = result.message
            }
        }
    }

    /** 导出到用户选定的 Uri；完成后通过 message 提示，缺子流程时明确警告。 */
    fun exportWorkflow(workflowId: String, uri: Uri) {
        viewModelScope.launch {
            try {
                val result = archiveManager.exportTo(workflowId, uri)
                _message.value = when {
                    result == null -> "工作流不存在"
                    result.missingSubWorkflows.isEmpty() -> "已导出工作流「${result.name}」"
                    else -> "已导出「${result.name}」，但以下被引用的子工作流缺失，未包含在包内：" +
                        result.missingSubWorkflows.joinToString("、")
                }
            } catch (t: Throwable) {
                _message.value = t.message ?: "导出失败"
            }
        }
    }

    fun exportFileName(name: String): String = archiveManager.exportFileName(name)

    private companion object {
        const val HISTORY_LIMIT = 200
    }
}