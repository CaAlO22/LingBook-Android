package com.lingji.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity
import com.lingji.app.data.db.entities.WorkflowRunEntity
import com.lingji.app.data.db.entities.WorkflowRunMessageEntity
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
    private val runner: WorkflowRunner
) : ViewModel() {

    data class NodeDraft(
        val id: String = UUID.randomUUID().toString(),
        val name: String = "",
        val markdown: String = com.lingji.app.domain.workflow.WorkflowMarkdown.TEMPLATE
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
        val messages: List<WorkflowRunMessageEntity>
    )

    /** 历史记录条目：运行记录 + 所属工作流名称（工作流被删除时回退占位名）。 */
    data class HistoryItem(
        val run: WorkflowRunEntity,
        val workflowName: String
    )

    private val _workflows = MutableStateFlow<List<AgentWorkflowEntity>>(emptyList())
    val workflows: StateFlow<List<AgentWorkflowEntity>> = _workflows

    private val _activeRuns = MutableStateFlow<List<WorkflowRunEntity>>(emptyList())
    val activeRuns: StateFlow<List<WorkflowRunEntity>> = _activeRuns

    private val _editor = MutableStateFlow<EditorState?>(null)
    val editor: StateFlow<EditorState?> = _editor

    private val _runView = MutableStateFlow<RunView?>(null)
    val runView: StateFlow<RunView?> = _runView

    private val _history = MutableStateFlow<List<HistoryItem>>(emptyList())
    val history: StateFlow<List<HistoryItem>> = _history

    /** 执行页轮询次数：续聊后自增，让页面重新进入轮询。 */
    private val _runPollTick = MutableStateFlow(0)
    val runPollTick: StateFlow<Int> = _runPollTick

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
        val errors = com.lingji.app.domain.workflow.WorkflowMarkdown.validate(nodes.map { it.name to it.markdown })
        if (errors.isNotEmpty()) {
            _message.value = errors.first()
            return
        }
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val workflowId = state.workflowId ?: UUID.randomUUID().toString()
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
                        markdown = draft.markdown.trim(),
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

    fun deleteWorkflow(id: String) {
        viewModelScope.launch {
            if (runDao.getActiveOnce().any { it.workflowId == id }) {
                _message.value = "该工作流有正在执行/暂停的运行，请先终止"
                return@launch
            }
            workflowDao.deleteNodesByWorkflow(id)
            workflowDao.deleteById(id)
            loadWorkflows()
        }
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
                messages = runDao.getMessagesOnce(runId)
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

    /** 历史记录里打开一条已结束的运行继续对话。 */
    fun continueChat(runId: String, text: String) {
        if (text.isBlank()) return
        viewModelScope.launch {
            if (!runner.resumeConversation(runId, text.trim())) {
                _message.value = "当前运行不可继续（可能仍在执行）"
            } else {
                _runPollTick.value += 1
            }
            loadRun(runId)
            loadWorkflows()
        }
    }

    private companion object {
        const val HISTORY_LIMIT = 200
    }
}