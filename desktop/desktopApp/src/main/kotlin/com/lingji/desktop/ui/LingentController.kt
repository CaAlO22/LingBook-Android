package com.lingji.desktop.ui

import com.google.gson.JsonObject
import com.lingji.agent.image.ImageStore
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ImageContentPart
import com.lingji.agent.llm.ImageUrl
import com.lingji.agent.llm.TextContentPart
import com.lingji.agent.loop.AgentCallbacks
import com.lingji.agent.loop.AgentInterruption
import com.lingji.agent.loop.AgentTurnSummary
import com.lingji.agent.conversation.ChatContextPolicy
import com.lingji.agent.conversation.ChatInterruption
import com.lingji.agent.port.PromptContext
import com.lingji.agent.port.PromptHabit
import com.lingji.agent.port.WorkflowAssetStore
import com.lingji.agent.port.WorkflowLauncher
import com.lingji.agent.port.WorkflowRunStore
import com.lingji.agent.port.WorkflowStore
import com.lingji.agent.tool.Tool
import com.lingji.agent.workflow.WorkflowCompletionReport
import com.lingji.agent.workflow.WorkflowRunOrigin
import com.lingji.agent.workflow.WorkflowTools
import com.lingji.core.agent.desktop.DesktopAgentRunner
import com.lingji.core.agent.desktop.DesktopNoteStore
import com.lingji.core.agent.desktop.WindowsDeviceProfile
import com.lingji.core.llm.ApiKeyEnv
import com.lingji.core.model.AISettings
import com.lingji.desktop.data.repository.ConversationRepository
import com.lingji.desktop.data.repository.DesktopConversation
import com.lingji.desktop.data.repository.DesktopMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Lingent 对话接入工作流的依赖：存储、运行记录、图示与 agent 发起入口。
 * [start] 由 WorkflowController 实现，origin 固定为 AGENT，回执按会话 id 送回。
 */
class LingentWorkflowSupport(
    val store: WorkflowStore,
    val runs: WorkflowRunStore,
    val assets: WorkflowAssetStore?,
    val start: suspend (
        workflowId: String,
        input: String,
        inputImages: List<String>,
        conversationId: String?
    ) -> String,
)

class LingentController(
    val repository: ConversationRepository,
    private val notes: DesktopNoteStore,
    private val settings: () -> AISettings,
    private val scope: CoroutineScope,
    private val memories: suspend () -> List<Pair<String, String>> = { emptyList() },
    private val extraTools: suspend (ImageStore) -> List<Tool> = { emptyList() },
    private val workflowSupport: LingentWorkflowSupport? = null,
) {
    data class Permission(val name: String, val arguments: String)
    data class State(
        val open: Boolean = false,
        val conversations: List<DesktopConversation> = emptyList(),
        val conversationId: String? = null,
        val allMessages: List<DesktopMessage> = emptyList(),
        val messages: List<DesktopMessage> = emptyList(),
        val draft: String = "",
        val attachments: List<String> = emptyList(),
        val running: Boolean = false,
        val stream: String = "",
        val reasoning: String = "",
        /** 正在生成的这条回答已累计到的实测思考毫秒数（0 表示本轮没思考）。 */
        val streamThinkingMs: Long = 0L,
        val progress: List<Pair<String, String>> = emptyList(),
        val error: String? = null,
        val permission: Permission? = null,
    )

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    @Volatile private var generation = 0L
    private var approval: CompletableDeferred<Boolean>? = null
    private var images = InMemoryImageStore()

    fun open() {
        mutableState.update { it.copy(open = true) }
        refresh()
    }

    fun close() { mutableState.update { it.copy(open = false) } }
    fun setDraft(value: String) { mutableState.update { it.copy(draft = value) } }
    fun reportError(message: String?) { mutableState.update { it.copy(error = message) } }

    /**
     * agent 发起的工作流结束回执：写回发起会话，但只作为 agent 上下文，不在界面展示。
     * 回执只在共享层去重后送来一次；写入失败不打断其他会话操作。
     */
    suspend fun appendWorkflowReport(report: WorkflowCompletionReport) {
        if (report.origin != WorkflowRunOrigin.AGENT) return
        val conversationId = report.originRef?.takeIf { it.isNotBlank() }
            ?: mutableState.value.conversationId ?: return
        try {
            val appended = withContext(Dispatchers.IO) {
                val conversation = repository.conversation(conversationId) ?: return@withContext false
                repository.append(conversationId, WorkflowCompletionReport.CONTEXT_ONLY_ROLE,
                    report.toAgentMessage(), conversation.activeLeafId)
                true
            }
            if (!appended) return
            if (mutableState.value.conversationId == conversationId) loadNow(conversationId)
            refresh()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { reportError("工作流回执写入失败：${e.message}") }
    }

    fun attach(uri: String) {
        if (mutableState.value.attachments.size >= 9) {
            reportError("每条消息最多附带 9 张图片")
            return
        }
        mutableState.update { it.copy(attachments = it.attachments + uri) }
    }

    fun removeAttachment(index: Int) {
        mutableState.update { it.copy(attachments = it.attachments.filterIndexed { i, _ -> i != index }) }
    }

    fun approve(allowed: Boolean) {
        approval?.complete(allowed)
        mutableState.update { it.copy(permission = null) }
    }

    fun stop() {
        generation++
        job?.cancel()
        approval?.cancel()
        approval = null
        mutableState.update { it.copy(running = false, permission = null, stream = "", streamThinkingMs = 0L, progress = emptyList()) }
    }

    fun newConversation() {
        stop()
        images = InMemoryImageStore()
        mutableState.update {
            it.copy(conversationId = null, allMessages = emptyList(), messages = emptyList(),
                draft = "", attachments = emptyList(), stream = "", reasoning = "", progress = emptyList(), error = null)
        }
    }

    fun select(id: String) {
        stop()
        images = InMemoryImageStore()
        mutableState.update {
            it.copy(conversationId = id, draft = "", attachments = emptyList(), stream = "",
                reasoning = "", progress = emptyList(), error = null, messages = emptyList(), allMessages = emptyList())
        }
        refresh()
    }

    fun refresh() {
        val token = generation
        scope.launch {
            try {
                val id = mutableState.value.conversationId
                val loaded = withContext(Dispatchers.IO) {
                    Triple(repository.conversations(), id?.let(repository::conversation),
                        id?.let(repository::messages).orEmpty())
                }
                mutableState.update {
                    if (generation != token) it
                    else if (it.conversationId != id) it.copy(conversations = loaded.first)
                    else it.copy(conversations = loaded.first,
                        conversationId = loaded.second?.id,
                        allMessages = loaded.third,
                        messages = ConversationRepository.path(loaded.third, loaded.second?.activeLeafId)
                            .filter { msg -> ConversationRepository.isVisibleMessage(msg) })
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { reportError("读取会话失败：${e.message}") }
        }
    }

    private fun configured(): AISettings? = try {
        settings().also {
            require(ApiKeyEnv.resolve(it.apiKey).isNotBlank()) { "请先在模型设置中配置 API Key" }
            require(it.modelName.isNotBlank() && it.baseUrl.isNotBlank()) { "请先配置模型与 API 地址" }
        }
    } catch (e: Exception) {
        reportError(e.message ?: "模型未配置")
        null
    }

    fun send() {
        val current = mutableState.value
        if (current.running || (current.draft.isBlank() && current.attachments.isEmpty())) return
        val config = configured() ?: return
        val text = current.draft.trim()
        val attached = current.attachments.toList()
        val token = ++generation
        mutableState.update { it.copy(running = true, error = null, stream = "", reasoning = "", streamThinkingMs = 0L, progress = emptyList()) }
        job = scope.launch {
            try {
                val user = withContext(Dispatchers.IO) {
                    val conversation = current.conversationId?.let(repository::conversation)
                        ?: if (current.conversationId == null) repository.create(text.ifBlank { "图片对话" }.take(50))
                        else error("会话已被删除，请新建对话")
                    repository.append(conversation.id, "user", displayContent(text, attached), conversation.activeLeafId)
                }
                if (generation != token) return@launch
                mutableState.update { it.copy(conversationId = user.conversationId, draft = "", attachments = emptyList()) }
                loadNow(user.conversationId)
                runTurn(user, config, token)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == token) reportError("对话失败：${e.message}") }
            finally { if (generation == token) mutableState.update { it.copy(running = false, permission = null) } }
        }
    }

    fun edit(message: DesktopMessage, text: String) {
        if (mutableState.value.running || message.role != "user" || text.isBlank()) return
        val config = configured() ?: return
        launchBranch(config) {
            repository.append(message.conversationId, "user", displayContent(text.trim(), imageUris(message.content)), message.parentId)
        }
    }

    fun retry(message: DesktopMessage) {
        if (mutableState.value.running) return
        val config = configured() ?: return
        val path = ConversationRepository.path(mutableState.value.allMessages, message.id)
        val user = path.lastOrNull { it.role == "user" } ?: return
        launchBranch(config) { user }
    }

    private fun launchBranch(config: AISettings, user: () -> DesktopMessage) {
        val token = ++generation
        mutableState.update { it.copy(running = true, error = null, stream = "", reasoning = "", streamThinkingMs = 0L, progress = emptyList()) }
        job = scope.launch {
            try {
                val root = withContext(Dispatchers.IO) { user() }
                if (generation != token) return@launch
                loadNow(root.conversationId, root.id)
                runTurn(root, config, token)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == token) reportError("生成失败：${e.message}") }
            finally {
                if (generation == token) {
                    mutableState.update { it.copy(running = false, permission = null) }
                    mutableState.value.conversationId?.let { loadNow(it) }
                }
            }
        }
    }

    /**
     * 工作流回执可能在生成期间先落库并推进 leaf；此时把回答接在回执之后，
     * 避免回执成为兄弟分支而从活动路径消失。分支已切换到别处时不猜测归属。
     */
    private fun turnParent(user: DesktopMessage): String {
        val conversation = repository.conversation(user.conversationId) ?: return user.id
        val leaf = conversation.activeLeafId ?: return user.id
        if (leaf == user.id) return user.id
        val path = ConversationRepository.path(repository.messages(user.conversationId), leaf)
        return if (path.any { it.id == user.id }) leaf else user.id
    }

    private suspend fun loadNow(id: String, leaf: String? = null) {
        val loaded = withContext(Dispatchers.IO) {
            Triple(repository.conversations(), repository.conversation(id), repository.messages(id))
        }
        mutableState.update {
            if (it.conversationId != id) it else it.copy(conversations = loaded.first, allMessages = loaded.third,
                messages = ConversationRepository.path(loaded.third, leaf ?: loaded.second?.activeLeafId)
                    .filter { msg -> ConversationRepository.isVisibleMessage(msg) })
        }
    }

    private suspend fun runTurn(user: DesktopMessage, config: AISettings, token: Long) {
        val all = withContext(Dispatchers.IO) { repository.messages(user.conversationId) }
        val prior = modelHistory(ConversationRepository.path(all, user.id).dropLast(1))
        val visible = mutableListOf<Pair<String, String>>()
        var answer: String? = null
        var failure: String? = null
        // 共享层在 onComplete / onInterrupted / onError 之前交出的回合派生数据（实测思考用时 + 引用链接）
        var summary: AgentTurnSummary? = null

        /**
         * 被打断的半截回答落库：走和完整回答同一条 [ConversationRepository.appendTurn] 路径，
         * 只是末条 assistant 行的正文换成带中断标记的半截，两端规则一致。
         *
         * 调用点是共享层的 `onInterrupted`（suspend）。此刻取消已经在传下来，
         * 普通 `withContext(Dispatchers.IO)` 会在第一次挂起就被丢弃，必须 NonCancellable 写完再返回。
         */
        suspend fun preserveInterruption(info: AgentInterruption) {
            // 一个字都没流出来、也没有中间行时不落库：那只是「没连上」，不是「答了一半」。
            if (!info.worthPersisting(visible.size)) return
            val content = ChatInterruption.mark(info.partial, info.reason)
            withContext(NonCancellable + Dispatchers.IO) {
                // 半截保存失败不去顶掉真正的中断归因，静默即可（错误提示由 onError / 调用方负责）。
                runCatching {
                    repository.appendTurn(
                        user.conversationId, turnParent(user), visible + ("assistant" to content),
                        assistantCitationsJson = summary?.citationsJson,
                        assistantThinkingMs = summary?.thinkingMillis ?: 0L
                    )
                }
                // 流式行已被 stop()/清场抹掉，这条半截现在才是正式消息：只要界面还停在这条会话就重载。
                // 放在 NonCancellable 里是因为 loadNow 自己也要挂起，取消作用域里它跑不到读库。
                runCatching { loadNow(user.conversationId) }
            }
        }
        val prompts = object : PromptContext {
            override val device = WindowsDeviceProfile()
            override suspend fun memories() = this@LingentController.memories()
            override suspend fun diaries(): List<Pair<String, String>> = emptyList()
            override suspend fun habits(): List<PromptHabit> = emptyList()
            override suspend fun workflows(): List<Pair<String, String>> = runCatching {
                workflowSupport?.store?.all()?.map { it.id to it.name }
            }.getOrNull().orEmpty()
        }
        val imageStore = images
        val support = workflowSupport
        withContext(Dispatchers.IO) {
            val tools = extraTools(imageStore) + if (support != null) {
                WorkflowTools.create(
                    support.store, support.runs,
                    object : WorkflowLauncher {
                        override suspend fun start(
                            workflowId: String,
                            input: String,
                            inputImages: List<String>,
                            announce: Boolean,
                            origin: WorkflowRunOrigin,
                            originRef: String?
                        ): String = support.start(workflowId, input, inputImages, originRef ?: user.conversationId)
                    },
                    imageStore, support.assets
                )
            } else emptyList<Tool>()
            DesktopAgentRunner(config, notes, imageStore = imageStore).runConversation(
                question = textOnly(user.content), history = prior, inputImages = imageUris(user.content),
                prompts = prompts, extraTools = tools,
                includeWorkflows = support != null,
                authorize = { tool, args -> authorize(tool, args, token) },
                callbacks = AgentCallbacks(
                    onToken = { delta -> if (generation == token) mutableState.update { it.copy(stream = it.stream + delta) } },
                    onReasoning = { delta -> if (generation == token) mutableState.update { it.copy(reasoning = it.reasoning + delta) } },
                    onToolCall = { name, args, result ->
                        val screenshots = runCatching {
                            val json = com.google.gson.JsonParser.parseString(result).asJsonObject
                            val numbers = json.getAsJsonArray("image_numbers")?.map { it.asInt }
                                ?: listOfNotNull(json.get("image_number")?.asInt)
                            numbers.mapNotNull(imageStore::getImage)
                        }.getOrDefault(emptyList())
                        val display = "${if (result.startsWith("Error:")) "调用失败" else "工具调用"} · $name\n\n参数：$args\n\n$result" +
                            screenshots.joinToString("") { "\n\n![工具截图]($it)" }
                        visible += "tool" to display
                        if (generation == token) mutableState.update { it.copy(progress = visible.toList()) }
                    },
                    onInterimText = { text ->
                        visible += "note" to text
                        if (generation == token) mutableState.update { it.copy(progress = visible.toList(), stream = "") }
                    },
                    onThinkingElapsed = { millis ->
                        // 流式途中就在刷，被打断时留下的就是最后一次实测值
                        if (generation == token) mutableState.update { it.copy(streamThinkingMs = millis) }
                    },
                    onTurnSummary = { value -> summary = value },
                    onComplete = { answer = it },
                    // 停止按钮、网络断开、异常都会走到这里：把已经流出来的半截按中断形态落库，
                    // 别让它在下一次发消息时凭空消失。
                    onInterrupted = { preserveInterruption(it) },
                    onError = { failure = it },
                    onAssessment = { decision, reason, extra ->
                        visible += "system" to "监督者：$decision · $reason · 追加 $extra 轮"
                        if (generation == token) mutableState.update { it.copy(progress = visible.toList()) }
                    },
                ),
            )
        }
        if (generation != token) return
        failure?.let { throw IllegalStateException(it) }
        val completed = answer ?: error("模型未返回完整回答，请重试")
        withContext(Dispatchers.IO) {
            repository.appendTurn(
                user.conversationId, turnParent(user), visible + ("assistant" to completed),
                assistantCitationsJson = summary?.citationsJson,
                assistantThinkingMs = summary?.thinkingMillis ?: 0L
            )
        }
        if (generation == token) {
            mutableState.update { it.copy(stream = "", streamThinkingMs = 0L, progress = emptyList()) }
            loadNow(user.conversationId)
        }
    }

    private suspend fun authorize(tool: Tool, args: JsonObject, token: Long): Boolean {
        if (generation != token) return false
        if (tool.name !in computerTools && !tool.name.startsWith("mcp__") && !tool.name.startsWith("delete_")) return true
        val pending = CompletableDeferred<Boolean>()
        approval = pending
        if (generation != token) return false
        mutableState.update { it.copy(permission = Permission(tool.name, args.toString())) }
        return try { pending.await() }
        finally {
            if (generation == token) mutableState.update { it.copy(permission = null) }
            if (approval === pending) approval = null
        }
    }

    fun rename(id: String, title: String) = mutate { repository.rename(id, title.trim()) }
    fun deleteConversation(id: String) {
        if (mutableState.value.conversationId == id) newConversation()
        mutate { repository.deleteConversation(id) }
    }
    fun deleteMessage(id: String) {
        if (mutableState.value.running) return
        val conversationId = mutableState.value.conversationId ?: return
        mutate { repository.deleteSubtree(conversationId, id) }
    }
    fun switchVersion(id: String, delta: Int) {
        if (mutableState.value.running) return
        val conversationId = mutableState.value.conversationId ?: return
        mutate { repository.switchVersion(conversationId, id, delta) }
    }
    fun export(file: File) {
        val current = mutableState.value
        mutate {
            val title = current.conversations.find { it.id == current.conversationId }?.title ?: "Lingent"
            file.writeText(exportMarkdown(title, current.messages))
        }
    }
    private fun mutate(action: () -> Unit) {
        scope.launch {
            try { withContext(Dispatchers.IO) { action() }; refresh() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { reportError(e.message ?: "操作失败") }
        }
    }

    companion object {
        internal fun modelHistory(path: List<DesktopMessage>): List<ChatMessage> = path.mapNotNull { message ->
            ChatContextPolicy.modelRole(
                message.role, message.proactiveSource,
                WorkflowCompletionReport.isContextMessage(message.role, message.content),
                message.eventKey
            )?.let { role -> ChatMessage(role, historyContent(message)) }
        }

        internal fun exportMarkdown(title: String, messages: List<DesktopMessage>): String =
            "# $title\n\n" + messages.filter { ConversationRepository.isVisibleMessage(it) }
                .joinToString("\n\n---\n\n") { "## ${it.role}\n\n${it.content}" }

        private val imageRegex = Regex("""!\[[^\]]*]\((data:image/[^;)]+;base64,[^)]+)\)""")
        fun imageUris(content: String) = imageRegex.findAll(content).map { it.groupValues[1] }.toList()
        fun textOnly(content: String) = imageRegex.replace(content, "").trim()
        private fun displayContent(text: String, images: List<String>) =
            (listOf(text).filter { it.isNotBlank() } + images.map { "![图片]($it)" }).joinToString("\n\n")
        private fun historyContent(message: DesktopMessage): Any {
            val attached = if (message.role == "user") imageUris(message.content) else emptyList()
            return if (attached.isEmpty()) message.content else
                listOf(TextContentPart(text = textOnly(message.content))) + attached.map { ImageContentPart(imageUrl = ImageUrl(it)) }
        }
        private val computerTools = setOf("open_app", "dial", "open_settings", "get_screen", "click", "pre_click",
            "type_text", "swipe", "global_action", "screenshot", "share_text")
    }
}
