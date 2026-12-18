package com.lingji.desktop.ui

import com.lingji.core.llm.LLMService
import com.lingji.core.model.NotebookPage
import com.lingji.core.model.PageIndexEntry
import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import com.lingji.core.model.ThinkingLevel
import com.lingji.core.model.ModelConfig
import com.lingji.core.model.toAISettings
import com.lingji.core.llm.ApiKeyEnv
import com.lingji.desktop.data.remote.ProviderBalanceService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import com.lingji.core.provider.ProviderRegistry
import com.lingji.desktop.data.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * M3：模型配置 + 对话/整理。直接调用 core 的 [LLMService]（chatWithPage / streamGenerate /
 * testConnection），不经过任何 Android 层；流式 token 与完整 reasoning 都回显到 UI。
 */
class AiController(
    private val settingsRepo: SettingsRepository,
    private val llm: LLMService = LLMService(),
    private val scope: CoroutineScope,
) {

    enum class Panel { NONE, CHAT, ORGANIZE }

    data class Turn(
        val question: String,
        val answer: String = "",
        val reasoning: String = "",
    )

    data class UiState(
        val settings: AISettings = AISettings(),
        val settingsOpen: Boolean = false,
        val models: List<ModelConfig> = emptyList(),
        val modelDraft: ModelConfig? = null,
        val editingExisting: Boolean = false,
        val balanceLoadingId: String? = null,
        val balanceTexts: Map<String, String> = emptyMap(),
        val savedAt: Long = 0,
        val testing: Boolean = false,
        val testResult: String? = null,
        val panel: Panel = Panel.NONE,
        val running: Boolean = false,
        val streamOutput: String = "",
        val streamReasoning: String = "",
        val turns: List<Turn> = emptyList(),
        val error: String? = null,
    )

    private val _state = MutableStateFlow(runCatching {
        UiState(settings = settingsRepo.load(), models = settingsRepo.modelConfigs())
    }.getOrElse { UiState(testResult = "读取设置失败：${it.message}") })
    val state: StateFlow<UiState> = _state.asStateFlow()

    val settings: AISettings get() = _state.value.settings

    // ───────────────────────── 设置 ─────────────────────────

    fun openSettings() {
        _state.update { it.copy(settingsOpen = true, testResult = null) }
        refreshModels()
    }

    fun closeSettings() {
        cancelSettingsRequest()
        _state.update { it.copy(settingsOpen = false, modelDraft = null) }
    }

    fun applySettings(settings: AISettings) = _state.update { it.copy(settings = settings) }

    fun saveSettings() {
        val settings = _state.value.settings
        runCatching { settingsRepo.save(settings) }
            .onSuccess {
                refreshModels()
                _state.update { it.copy(savedAt = System.currentTimeMillis(), testResult = "设置已保存到本地 SQLite") }
            }
            .onFailure { error -> _state.update { it.copy(testResult = "保存失败：${error.message}") } }
    }

    fun reloadSettings(): AISettings = settingsRepo.load()

    fun refreshModels() {
        runCatching { settingsRepo.load() to settingsRepo.modelConfigs() }
            .onSuccess { (settings, models) ->
                val previous = _state.value
                if (previous.models != models) cancelSettingsRequest()
                val unchanged = models.filter { model -> previous.models.any { it == model } }.map { it.id }.toSet()
                _state.update { it.copy(settings = settings, models = models,
                    balanceTexts = it.balanceTexts.filterKeys { id -> id in unchanged }) }
            }
            .onFailure { error -> _state.update { it.copy(testResult = "读取设置失败：${error.message}") } }
    }

    fun editModel(config: ModelConfig? = null) {
        cancelSettingsRequest()
        val defaults = ProviderRegistry.config(APIProvider.OPENAI)
        _state.update { it.copy(modelDraft = config ?: ModelConfig(baseUrl = defaults.defaultBaseUrl,
            modelName = defaults.defaultModelId, thinkingLevel = defaults.defaultThinkingLevel),
            editingExisting = config != null, testResult = null) }
    }

    fun updateModelDraft(config: ModelConfig) = _state.update { it.copy(modelDraft = config) }

    fun cancelModelEdit() {
        cancelSettingsRequest()
        _state.update { it.copy(modelDraft = null, testResult = null) }
    }

    fun saveModelDraft() {
        val draft = _state.value.modelDraft ?: return
        cancelSettingsRequest()
        runCatching {
            require(draft.modelName.isNotBlank()) { "请填写模型名" }
            val uri = URI(draft.baseUrl.trim())
            require(uri.scheme in listOf("https", "http") && !uri.host.isNullOrBlank() &&
                uri.userInfo == null && uri.query == null && uri.fragment == null) { "Base URL 需为不含凭据、查询参数的 HTTP(S) 地址" }
            if (_state.value.editingExisting) {
                require(settingsRepo.modelConfigs().any { it.id == draft.id }) { "模型已被删除，请取消编辑并重新添加" }
            }
            settingsRepo.saveModelConfig(draft.copy(alias = draft.alias.trim(), baseUrl = draft.baseUrl.trim().trimEnd('/'),
                modelName = draft.modelName.trim(), apiKey = draft.apiKey.trim()))
        }.onSuccess {
            refreshModels()
            _state.update { it.copy(modelDraft = null, savedAt = System.currentTimeMillis(), testResult = "模型配置已保存") }
        }.onFailure { error -> _state.update { it.copy(testResult = "保存失败：${error.message}") } }
    }

    fun deleteModel(id: String) = settingsAction("模型已删除，相关主／辅助选择已清除") { settingsRepo.deleteModelConfig(id) }
    fun selectPrimary(id: String) = settingsAction("主模型已更新") { settingsRepo.selectPrimary(id) }
    fun selectAssistant(id: String) = settingsAction("辅助模型已更新") { settingsRepo.selectAssistant(id) }

    private fun settingsAction(message: String, block: () -> Unit) {
        cancelSettingsRequest()
        runCatching(block).onSuccess {
            refreshModels()
            _state.update { it.copy(testResult = message) }
        }.onFailure { error -> _state.update { it.copy(testResult = "操作失败：${error.message}") } }
    }

    private var settingsRequest: Job? = null
    private var settingsGeneration = 0L
    private val balances = ProviderBalanceService()

    fun cancelSettingsRequest() {
        settingsGeneration++
        settingsRequest?.cancel()
        settingsRequest = null
        _state.update { it.copy(testing = false, balanceLoadingId = null) }
    }

    fun testConnection(assistant: Boolean = false, draft: Boolean = false) {
        val snapshot = _state.value
        val config = when {
            draft -> snapshot.modelDraft?.toAISettings() ?: return
            assistant -> snapshot.settings.assistantModel?.toAISettings() ?: run {
                _state.update { it.copy(testResult = "未配置辅助模型") }; return
            }
            else -> snapshot.settings
        }
        cancelSettingsRequest()
        val generation = settingsGeneration
        _state.update { it.copy(testing = true, testResult = "正在测试${if (assistant) "辅助" else ""}模型连接…") }
        settingsRequest = scope.launch {
            try {
                val (ok, message) = withContext(Dispatchers.IO) { llm.testConnection(config) }
                if (generation == settingsGeneration) _state.update {
                    it.copy(testing = false, testResult = "${if (ok) "成功" else "失败"}：${redact(message, config.apiKey)}")
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (generation == settingsGeneration) _state.update { it.copy(testing = false,
                    testResult = "测试失败：${redact(error.message.orEmpty(), config.apiKey)}") }
            }
        }
    }

    fun queryBalance(config: ModelConfig) {
        cancelSettingsRequest()
        val generation = settingsGeneration
        _state.update { it.copy(balanceLoadingId = config.id) }
        settingsRequest = scope.launch {
            val result = balances.query(config.provider, config.baseUrl, config.apiKey)
            if (generation == settingsGeneration) _state.update { it.copy(balanceLoadingId = null,
                balanceTexts = it.balanceTexts + (config.id to result.getOrElse { e -> "查询失败：${e.message}" })) }
        }
    }

    private fun redact(text: String, rawKey: String): String {
        val keys = listOf(rawKey, runCatching { ApiKeyEnv.resolve(rawKey) }.getOrDefault("")).filter { it.isNotEmpty() }
        return keys.fold(text) { message, key -> message.replace(key, "***") }.take(4000)
    }

    // ───────────────────────── 对话 / 整理 ─────────────────────────

    private var generation: Job? = null
    @Volatile private var request = 0L

    fun openPanel(panel: Panel) {
        closePanel()
        _state.update { it.copy(panel = panel) }
    }

    fun closePanel() {
        request++
        generation?.cancel()
        _state.update { it.copy(panel = Panel.NONE, running = false, error = null, streamOutput = "", streamReasoning = "") }
    }

    fun leavePage() {
        closePanel()
        _state.update { it.copy(turns = emptyList()) }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    private val imagePattern = Regex("""!\[[^\]]*]\((data:image/[^)]+)\)""")
    private fun images(content: String): List<String> = imagePattern.findAll(content).map { it.groupValues[1] }.toList()

    internal suspend fun studyPlan(content: String, deadline: String, onToken: (String) -> Unit,
                                   onReasoning: (String) -> Unit): String {
        val raw = imagePattern.replace(content, "").trim()
        require(raw.isNotBlank()) { "请先填写正文或添加文字碎片" }
        require(settings.modelName.isNotBlank()) { "请先在设置中选择主模型" }
        return llm.generateStudyPlan(raw, settings, deadline, onToken, onReasoning)
    }

    internal suspend fun generateIndex(page: NotebookPage, config: AISettings,
                                       onToken: (String) -> Unit, onReasoning: (String) -> Unit): PageIndexEntry {
        require(config.modelName.isNotBlank()) { "请在设置中先选择主模型，或手动编辑索引。" }
        val attachments = images(page.content)
        require(attachments.isEmpty() || ProviderRegistry.supportsVision(config.provider, config.modelName)) {
            "本页包含图片，请选择支持图片识别的主模型或手动编辑索引。"
        }
        val output = llm.streamGenerate(
            prompt = "页面标题：${page.title}\n页面正文：\n" + LLMService.stripDataImages(page.content),
            systemPrompt = """根据笔记文字和图片生成联想搜索索引，返回严格 JSON，不要输出说明。
                summary 为不超过 100 字的中文摘要，keywords 为 10 到 20 个联想搜索词。
                保留原文的专有名词、缩写、英文、拼音、公式、符号写法和别名，并加入常见同义词。
                格式为 {"summary":"摘要","keywords":["关键词","同义词"]}。""".trimIndent(),
            settings = config, images = attachments, onToken = onToken, onReasoning = onReasoning)
        return parsePageIndex(page, output)
    }

    fun ask(noteContent: String, noteTitle: String, question: String) {
        if (question.isBlank() || _state.value.running) return
        val index = _state.value.turns.size
        _state.update {
            it.copy(
                turns = it.turns + Turn(question = question.trim()),
                running = true,
                error = null,
                panel = Panel.CHAT,
            )
        }
        val ticket = ++request
        generation = scope.launch {
            runCatching {
                llm.chatWithPage(
                    pageContent = noteContent,
                    images = images(noteContent),
                    onWarning = { message -> if (ticket == request) _state.update { it.copy(error = message) } },
                    conversationHistory = _state.value.turns.take(index).filter { it.answer.isNotBlank() }
                        .takeLast(10).map { it.question to it.answer },
                    question = question.trim(),
                    settings = _state.value.settings,
                    onToken = { token -> if (ticket == request) appendTurn(index, answerDelta = token) },
                    onReasoning = { reasoning -> if (ticket == request) appendTurn(index, reasoningDelta = reasoning) },
                    pageTitle = noteTitle,
                )
            }.onFailure { e ->
                if (ticket != request) return@launch
                _state.update { it.copy(error = "对话失败：${e.message ?: e.javaClass.simpleName}") }
            }
            if (ticket == request) _state.update { it.copy(running = false) }
        }
    }

    fun organize(noteContent: String, noteTitle: String, fragments: Boolean = false) {
        if (noteContent.isBlank() || _state.value.running) return
        _state.update {
            it.copy(
                panel = Panel.ORGANIZE,
                running = true,
                error = null,
                streamOutput = "",
                streamReasoning = "",
            )
        }
        val systemPrompt = "你是知识整理助手。请把用户提供的笔记整理得更清晰，保留全部信息，合并重复，" +
            "用 Markdown 输出，不要输出任何解释或客套话。" +
            if (fragments) "保留已有来源，为新增或修改的知识点按所给碎片编号标注【#编号】或【#编号1,#编号2】。" else "保留原文来源。"
        val prompt = "笔记标题：$noteTitle\n\n笔记内容：\n${LLMService.stripDataImages(noteContent)}" +
            "\n\n保留原文的[图片1]等图片标记。请输出整理后的完整 Markdown 笔记。"
        val ticket = ++request
        generation = scope.launch {
            runCatching {
                llm.streamGenerate(
                    prompt = prompt,
                    images = images(noteContent),
                    onWarning = { message -> if (ticket == request) _state.update { it.copy(error = message) } },
                    settings = _state.value.settings,
                    systemPrompt = systemPrompt,
                    onToken = { token -> if (ticket == request) _state.update { it.copy(streamOutput = it.streamOutput + token) } },
                    onReasoning = { reasoning ->
                        if (ticket == request) _state.update { it.copy(streamReasoning = it.streamReasoning + reasoning) }
                    },
                )
            }.onFailure { e ->
                if (ticket != request) return@launch
                _state.update { it.copy(error = "整理失败：${e.message ?: e.javaClass.simpleName}") }
            }
            if (ticket == request) _state.update { it.copy(running = false) }
        }
    }

    private fun appendTurn(index: Int, answerDelta: String = "", reasoningDelta: String = "") {
        _state.update { st ->
            st.copy(
                turns = st.turns.mapIndexed { i, turn ->
                    if (i != index) turn
                    else turn.copy(
                        answer = turn.answer + answerDelta,
                        reasoning = turn.reasoning + reasoningDelta,
                    )
                },
            )
        }
    }

    companion object {
        fun providerLabel(provider: APIProvider): String = when (provider) {
            APIProvider.OPENAI -> "OpenAI"
            APIProvider.DOUBAO -> "豆包 / 火山方舟"
            APIProvider.XIAOMI -> "小米 MiMo"
            APIProvider.BAILIAN -> "阿里百炼"
            APIProvider.ZHIPU -> "智谱"
            APIProvider.DEEPSEEK -> "DeepSeek"
            APIProvider.KIMI -> "Kimi"
            APIProvider.HUNYUAN -> "腾讯混元"
        }

        fun thinkingLabel(level: ThinkingLevel): String = when (level) {
            ThinkingLevel.OFF -> "关闭"
            ThinkingLevel.ON -> "开启"
            ThinkingLevel.LOW -> "低"
            ThinkingLevel.MEDIUM -> "中"
            ThinkingLevel.HIGH -> "高"
            ThinkingLevel.MAX -> "最高"
        }
    }
}
