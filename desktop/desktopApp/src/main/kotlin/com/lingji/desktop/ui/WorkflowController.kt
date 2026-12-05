package com.lingji.desktop.ui

import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowNode
import com.lingji.agent.model.WorkflowNotebookEntry
import com.lingji.agent.model.WorkflowRun
import com.lingji.agent.model.WorkflowRunMessage
import com.lingji.agent.port.NoticeSink
import com.lingji.agent.port.RunLogSink
import com.lingji.agent.port.RunStatusSink
import com.lingji.agent.port.SettingsSource
import com.lingji.agent.tool.Tool
import com.lingji.agent.workflow.WorkflowCompletionReport
import com.lingji.agent.workflow.WorkflowCompletionSink
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.agent.workflow.WorkflowReferences
import com.lingji.agent.workflow.WorkflowRunOrigin
import com.lingji.agent.workflow.WorkflowRunner
import com.lingji.core.agent.desktop.DesktopAgentLlm
import com.lingji.core.agent.desktop.SimpleToolRegistry
import com.lingji.core.agent.desktop.WindowsDeviceProfile
import com.lingji.core.agent.windows.WindowsExecutor
import com.lingji.core.agent.windows.WindowsTools
import com.lingji.core.llm.ApiKeyEnv
import com.lingji.core.llm.LLMService
import com.lingji.core.model.AISettings
import com.lingji.desktop.data.repository.DesktopWorkflowNotebookStore
import com.lingji.desktop.data.repository.DesktopWorkflowRunStore
import com.lingji.desktop.data.repository.WorkflowRepository
import com.lingji.desktop.data.workflow.DesktopWorkflowAssets
import com.lingji.desktop.data.workflow.WorkflowPackageContent
import com.lingji.desktop.data.workflow.WorkflowPackageFiles
import com.lingji.desktop.data.workflow.WorkflowPackageNode
import com.lingji.desktop.data.workflow.WorkflowPackageWorkflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class WorkflowController(
    val repository: WorkflowRepository,
    val runs: DesktopWorkflowRunStore,
    val notebooks: DesktopWorkflowNotebookStore,
    val assets: DesktopWorkflowAssets,
    private val packages: WorkflowPackageFiles,
    private val settings: () -> AISettings,
    private val scope: CoroutineScope,
) {
    data class NodeDraft(val id: String = UUID.randomUUID().toString(), val name: String = "", val markdown: String = WorkflowMarkdown.TEMPLATE)
    data class Editor(val id: String = UUID.randomUUID().toString(), val existing: Boolean = false,
        val name: String = "", val description: String = "", val nodes: List<NodeDraft> = listOf(NodeDraft()))
    /** 删除被其他工作流引用的子流程前，必须先向用户说明影响。 */
    data class DeletePrompt(val workflow: Workflow, val referencedBy: List<String>)
    data class State(
        val open: Boolean = false, val workflows: List<Workflow> = emptyList(), val selectedId: String? = null,
        val nodes: List<WorkflowNode> = emptyList(), val editor: Editor? = null,
        val recentRuns: List<WorkflowRun> = emptyList(), val selectedRun: WorkflowRun? = null,
        val messages: List<WorkflowRunMessage> = emptyList(), val input: String = "", val images: List<String> = emptyList(),
        /** 本次运行记事本条目（节点之间交接的信息），执行页只读展示。 */
        val notebook: List<WorkflowNotebookEntry> = emptyList(),
        val answer: String = "", val busy: Boolean = false, val error: String? = null, val notice: String? = null,
        val streams: Map<String, Pair<String, String>> = emptyMap(),
        val deletePrompt: DeletePrompt? = null,
    )
    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private val runners = ConcurrentHashMap<String, WorkflowRunner>()
    /** agent 发起的工作流结束回执；由 Main 接到 Lingent 会话。 */
    @Volatile var onAgentRunFinished: (suspend (WorkflowCompletionReport) -> Unit)? = null
    private val refreshLock = Mutex()
    private var operation: Job? = null
    private var refreshJob: Job? = null
    private var initialized = false
    @Volatile private var closing = false

    fun open() {
        mutableState.update { it.copy(open = true) }
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            try {
                if (!initialized) {
                    // 只回收上次进程遗留的运行；本进程内 agent 已启动的 run 有 runner 在跑，不能误判。
                    runs.active().filter { it.status == "running" && !runners.containsKey(it.id) }.forEach { run ->
                        runs.finish(run.id, "failed", System.currentTimeMillis())
                        runs.insertMessage(WorkflowRunMessage(UUID.randomUUID().toString(), run.id, run.currentNodeIndex,
                            "system", "应用曾退出，本次执行已中断；不会自动重新执行。", null, System.currentTimeMillis()))
                    }
                    initialized = true
                }
                while (!closing && mutableState.value.open) { reload(); delay(400) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { reportError(e.message ?: "工作流读取失败") }
        }
    }
    fun close() { mutableState.update { it.copy(open = false) }; refreshJob?.cancel() }
    fun reportError(message: String?) { mutableState.update { it.copy(error = message) } }
    fun setInput(text: String) { mutableState.update { it.copy(input = text) } }
    fun setAnswer(text: String) { mutableState.update { it.copy(answer = text) } }
    fun editDraft(editor: Editor) { mutableState.update { if (it.busy) it else it.copy(editor = editor) } }
    fun newWorkflow() { mutableState.update { it.copy(editor = Editor(), error = null) } }
    fun cancelEditor() { mutableState.update { it.copy(editor = null) } }
    fun select(id: String) {
        mutableState.update { it.copy(selectedId = id, selectedRun = null, nodes = emptyList(), messages = emptyList(), notebook = emptyList(), input = "", images = emptyList(), answer = "", error = null) }
        action { reload() }
    }
    fun selectRun(run: WorkflowRun) {
        mutableState.update { it.copy(selectedId = run.workflowId, selectedRun = run, messages = emptyList(), notebook = emptyList(), answer = "", error = null) }
        action { reload() }
    }
    fun showDefinition() { mutableState.update { it.copy(selectedRun = null, messages = emptyList(), notebook = emptyList(), answer = "") } }
    fun attach(image: String) {
        if (mutableState.value.images.size >= 9) reportError("最多附带 9 张图片")
        else mutableState.update { it.copy(images = it.images + image) }
    }
    fun removeImage(index: Int) { mutableState.update { it.copy(images = it.images.filterIndexed { i, _ -> i != index }) } }
    fun beginEdit() {
        val current = mutableState.value
        val workflow = current.workflows.find { it.id == current.selectedId } ?: return
        mutableState.update { it.copy(editor = Editor(workflow.id, true, workflow.name, workflow.description,
            current.nodes.map { node -> NodeDraft(node.id, node.name, node.markdown) })) }
    }
    fun save() {
        val editor = mutableState.value.editor ?: return
        action {
            require(editor.name.isNotBlank()) { "请输入工作流名称" }
            val errors = WorkflowMarkdown.validate(editor.nodes.map { it.name to it.markdown })
            require(errors.isEmpty()) { errors.joinToString("；") }
            val draftPairs = editor.nodes.map { it.name to it.markdown }
            if (draftPairs.any { WorkflowMarkdown.parse(it.second).subWorkflow != null }) {
                val (workflows, nodesByWorkflow) = snapshot()
                val cycleErrors = WorkflowReferences.validateForSave(editor.id, draftPairs, nodesByWorkflow, workflows)
                require(cycleErrors.isEmpty()) { cycleErrors.joinToString("；") }
            }
            val existing = repository.byId(editor.id)
            check(!editor.existing || existing != null) { "工作流已被删除，请重新打开" }
            val now = System.currentTimeMillis()
            val nodes = editor.nodes.mapIndexed { index, node -> WorkflowNode(node.id, editor.id, index, node.name.trim(),
                assets.migrateInlineImages(editor.id, node.markdown.trim()), now, now) }
            repository.save(Workflow(editor.id, editor.name.trim(), editor.description.trim(), existing?.createdAt ?: now, now), nodes)
            mutableState.update { it.copy(editor = null, selectedId = editor.id, selectedRun = null, notice = "工作流已保存") }
            reload()
        }
    }
    /** 删除前先读一遍引用关系：被引用时弹窗说明，不静默断开其他工作流。 */
    fun requestDelete(id: String) {
        val workflow = mutableState.value.workflows.find { it.id == id } ?: return
        action {
            val (workflows, nodesByWorkflow) = snapshot()
            val referencedBy = WorkflowReferences.referencingWorkflowIds(nodesByWorkflow, id, workflow.name)
                .mapNotNull { refId -> workflows.find { it.id == refId }?.name }
                .sorted()
            if (referencedBy.isEmpty()) deleteFlow(id)
            else mutableState.update { it.copy(deletePrompt = DeletePrompt(workflow, referencedBy)) }
        }
    }
    fun dismissDeletePrompt() { mutableState.update { it.copy(deletePrompt = null) } }
    fun confirmDeletePrompt() {
        val prompt = mutableState.value.deletePrompt ?: return
        mutableState.update { it.copy(deletePrompt = null) }
        action { deleteFlow(prompt.workflow.id) }
    }
    private suspend fun deleteFlow(id: String) {
        repository.delete(id)
        assets.deleteWorkflow(id)
        mutableState.update { if (it.selectedId == id) it.copy(selectedId = null, selectedRun = null, nodes = emptyList(), messages = emptyList(), notebook = emptyList()) else it }
        reload()
    }
    /** 脚本化/验证入口：调用方已确认影响，不再弹引用提示。 */
    fun delete(id: String) = action { deleteFlow(id) }
    fun importZip(file: File) = action {
        require(file.length() <= 72L * 1024 * 1024) { "压缩包不能超过 72 MiB" }
        val id = UUID.randomUUID().toString()
        val savedIds = mutableListOf<String>()
        try {
            val content = withContext(Dispatchers.IO) { packages.import(file.inputStream(), id) }
            val now = System.currentTimeMillis()
            suspend fun uniqueName(base: String): String {
                if (repository.byName(base) == null) return base
                for (suffix in 2..999) {
                    val candidate = "$base ($suffix)"
                    if (repository.byName(candidate) == null) return candidate
                }
                return "$base ${UUID.randomUUID().toString().take(4)}"
            }
            suspend fun importedNodes(workflowId: String, nodes: List<WorkflowPackageNode>) = nodes.sortedBy { it.order }
                .mapIndexed { index, node ->
                    WorkflowNode(UUID.randomUUID().toString(), workflowId, index, node.name,
                        assets.migrateInlineImages(workflowId, node.markdown), now, now)
                }

            val name = uniqueName(content.name.ifBlank { "导入的工作流" })
            repository.save(Workflow(id, name, content.description, now, now), importedNodes(id, content.nodes))
            savedIds += id
            val subNames = mutableListOf<String>()
            content.subWorkflows.forEach { sub ->
                val subName = uniqueName(sub.name.ifBlank { "导入的子工作流" })
                repository.save(Workflow(sub.id, subName, sub.description, now, now), importedNodes(sub.id, sub.nodes))
                savedIds += sub.id
                subNames += subName
            }
            val warnings = buildList {
                if (content.subWorkflows.isNotEmpty()) add("随包导入 ${content.subWorkflows.size} 个子工作流")
                if (content.missingAssets.isNotEmpty()) add("缺失图示：${content.missingAssets.joinToString()}")
                if (content.missingSubWorkflows.isNotEmpty()) {
                    add("包内未携带子工作流：${content.missingSubWorkflows.joinToString()}，请手动补齐")
                }
            }
            mutableState.update { it.copy(selectedId = id, selectedRun = null,
                notice = "已导入为新工作流「$name」" + warnings.takeIf { it.isNotEmpty() }?.joinToString("；", prefix = "；") .orEmpty()) }
            reload()
        } catch (e: Exception) {
            // 失败只回滚本次写入的工作流（含子流程），不触碰已有数据
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                savedIds.asReversed().forEach { saved ->
                    try { repository.delete(saved) } catch (_: Exception) { }
                    assets.deleteWorkflow(saved)
                }
            }
            throw e
        }
    }
    fun exportZip(file: File) {
        val id = mutableState.value.selectedId ?: return
        action {
            val workflow = requireNotNull(repository.byId(id)) { "工作流不存在" }
            val (workflows, nodesByWorkflow) = snapshot()
            fun resolveName(name: String) = workflows.firstOrNull { it.name.equals(name, ignoreCase = true) }?.id
            val reachable = WorkflowReferences.reachableFrom(
                id, nodesByWorkflow, resolveByName = ::resolveName,
                resolveRef = { ref -> WorkflowReferences.resolve(ref, workflows)?.id }
            )
            val entities = workflows.associateBy { it.id }
            val missing = reachable.drop(1).filter { it !in entities }
                .map { missingId ->
                    nodesByWorkflow.values.flatten().asSequence()
                        .mapNotNull { WorkflowMarkdown.parse(it.markdown).subWorkflow }
                        .firstOrNull { it.workflowId == missingId }
                        ?.let { it.name.ifBlank { it.workflowId } } ?: missingId
                }.distinct()
            val subs = reachable.drop(1).mapNotNull { subId ->
                entities[subId]?.let { sub ->
                    WorkflowPackageWorkflow(sub.id, sub.name, sub.description,
                        nodesByWorkflow[sub.id].orEmpty().sortedBy { it.orderIndex }
                            .map { WorkflowPackageNode(it.name, it.orderIndex, it.markdown) })
                }
            }
            val bytes = withContext(Dispatchers.IO) {
                packages.export(id, WorkflowPackageContent(workflow.name, workflow.description,
                    nodesByWorkflow[id].orEmpty().sortedBy { it.orderIndex }
                        .map { WorkflowPackageNode(it.name, it.orderIndex, it.markdown) },
                    id = id, subWorkflows = subs))
            }
            withContext(Dispatchers.IO) { file.outputStream().use { it.write(bytes) } }
            val warning = if (missing.isEmpty()) "" else "；引用的子工作流未找到，未打包：${missing.joinToString()}"
            mutableState.update { it.copy(notice = "已导出 ${file.name}$warning") }
        }
    }

    /** 读取全部工作流与节点，供引用关系/循环检测使用。 */
    private suspend fun snapshot(): Pair<List<Workflow>, Map<String, List<WorkflowNode>>> {
        val workflows = repository.all()
        val nodesByWorkflow = mutableMapOf<String, List<WorkflowNode>>()
        workflows.forEach { workflow -> nodesByWorkflow[workflow.id] = repository.nodes(workflow.id) }
        return workflows to nodesByWorkflow
    }
    fun start() {
        val current = mutableState.value
        val id = current.selectedId ?: return
        action {
            val runner = createRunner()
            val runId = runner.start(id, current.input, current.images, announce = false)
            runners[runId] = runner
            val run = runs.run(runId)
            mutableState.update { it.copy(selectedRun = run, input = "", images = emptyList(), answer = "") }
            reload()
        }
    }

    /**
     * agent 工具调用启动工作流：不占用编辑页的 busy 状态，直接返回 runId；
     * origin=AGENT 让共享层在运行结束后把回执送回发起方会话。
     */
    suspend fun startFromAgent(
        workflowId: String,
        input: String,
        images: List<String>,
        originRef: String?
    ): String {
        val runner = createRunner()
        val runId = runner.start(
            workflowId,
            input,
            images,
            announce = false,
            origin = WorkflowRunOrigin.AGENT,
            originRef = originRef
        )
        runners[runId] = runner
        reload()
        return runId
    }
    fun stop() {
        val run = mutableState.value.selectedRun ?: return
        action {
            val active = runners[run.id]
            if (active != null) active.cancel(run.id)
            else if (runs.run(run.id)?.status in listOf("running", "paused")) {
                runs.finish(run.id, "aborted", System.currentTimeMillis())
                runs.insertMessage(WorkflowRunMessage(UUID.randomUUID().toString(), run.id, run.currentNodeIndex,
                    "system", "用户终止了执行", null, System.currentTimeMillis()))
            }
            reload()
        }
    }
    fun sendAnswer(resume: Boolean = false) {
        val current = mutableState.value
        val run = current.selectedRun ?: return
        if (current.answer.isBlank()) return
        action {
            val runner = runner(run.id)
            val success = when {
                run.status == "paused" -> runner.resume(run.id, current.answer)
                resume -> runner.resumeConversation(run.id, current.answer)
                else -> runner.chat(run.id, current.answer)
            }
            check(success) { "当前状态无法执行该操作，请刷新后重试" }
            mutableState.update { it.copy(answer = "") }
            reload()
        }
    }
    private suspend fun runner(id: String): WorkflowRunner = runners[id] ?: createRunner(id).also { runners[id] = it }
    private suspend fun createRunner(runId: String = ""): WorkflowRunner {
        val config = settings()
        require(ApiKeyEnv.resolve(config.apiKey).isNotBlank() && config.modelName.isNotBlank() && config.baseUrl.isNotBlank()) { "请先配置主模型与 API Key" }
        val images = InMemoryImageStore()
        val currentRunId = java.util.concurrent.atomic.AtomicReference(runId)
        suspend fun logEvent(role: String, text: String) {
            val id = currentRunId.get()
            val run = runs.run(id) ?: return
            runs.insertMessage(WorkflowRunMessage(UUID.randomUUID().toString(), id, run.currentNodeIndex, role, text, null, System.currentTimeMillis()))
        }
        val gateway = DesktopAgentLlm(LLMService(), config)
        val llm = object : com.lingji.agent.port.AgentLlm by gateway {
            override suspend fun streamChat(messages: List<com.lingji.agent.llm.ChatMessage>, tools: com.google.gson.JsonArray,
                onToken: (String) -> Unit, onReasoning: (String) -> Unit): com.lingji.agent.llm.ChatResponse {
                val reasoning = StringBuilder()
                val output = StringBuilder()
                fun publish() {
                    val id = currentRunId.get()
                    mutableState.update { it.copy(streams = it.streams + (id to (reasoning.toString() to output.toString()))) }
                }
                try {
                    return gateway.streamChat(messages, tools, { output.append(it); publish(); onToken(it) },
                        { reasoning.append(it); publish(); onReasoning(it) })
                } finally {
                    if (reasoning.isNotEmpty()) withContext(kotlinx.coroutines.NonCancellable) { logEvent("reasoning", reasoning.toString()) }
                }
            }
        }
        val tools = withContext(Dispatchers.IO) { WindowsTools.create(WindowsExecutor(), images, config) }.map { tool -> object : Tool by tool {
            override suspend fun execute(params: com.google.gson.JsonObject): String {
                currentCoroutineContext().ensureActive()
                val result = tool.execute(params)
                currentCoroutineContext().ensureActive()
                logEvent("tool", "${tool.name}\n参数：$params\n$result")
                return result
            }
        } }
        return WorkflowRunner(llm, object : SettingsSource {
            override suspend fun isConfigured() = true
        }, SimpleToolRegistry(tools), repository, runs, object : RunLogSink {
            override suspend fun log(message: WorkflowRunMessage) { runs.insertMessage(message) }
        }, object : NoticeSink {
            override suspend fun notifyResult(title: String, text: String) { mutableState.update { it.copy(notice = "$title：$text") } }
        }, object : RunStatusSink {
            override fun syncWorkflow(runId: String, running: Boolean, taskName: String, nodeName: String, detail: String) { currentRunId.set(runId) }
            override fun syncWorkflowStream(runId: String, reasoningLine: String, outputLine: String) = Unit
        }, images, WindowsDeviceProfile(), assets, completions = object : WorkflowCompletionSink {
            override suspend fun onWorkflowCompleted(report: WorkflowCompletionReport) {
                if (report.origin == WorkflowRunOrigin.AGENT) onAgentRunFinished?.invoke(report)
            }
        }, notebooks = notebooks)
    }
    private fun action(block: suspend () -> Unit) {
        if (closing || mutableState.value.busy) return
        mutableState.update { it.copy(busy = true, error = null, notice = null) }
        operation = scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { reportError(e.message ?: "操作失败") }
            finally { mutableState.update { it.copy(busy = false) } }
        }
    }
    suspend fun reload() = refreshLock.withLock {
        val selected = mutableState.value.selectedId
        val runId = mutableState.value.selectedRun?.id
        val workflows = repository.all()
        val nodes = selected?.let { repository.nodes(it) }.orEmpty()
        val recent = runs.recent(100)
        val run = runId?.let { runs.run(it) }
        val messages = runId?.let { runs.messages(it) }.orEmpty()
        val notebook = runId?.let { notebooks.entries(it) }.orEmpty()
        mutableState.update {
            if (it.selectedId == selected && it.selectedRun?.id == runId)
                it.copy(workflows = workflows, nodes = nodes, recentRuns = recent, selectedRun = run, messages = messages, notebook = notebook)
            else it.copy(workflows = workflows, recentRuns = recent)
        }
    }
    suspend fun shutdown() {
        closing = true
        refreshJob?.cancelAndJoin()
        operation?.cancelAndJoin()
        runners.values.toSet().forEach { it.cancelAll() }
    }
}
