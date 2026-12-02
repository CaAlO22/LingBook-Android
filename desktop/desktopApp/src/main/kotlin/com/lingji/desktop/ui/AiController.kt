package com.lingji.desktop.ui

import com.lingji.core.llm.LLMService
import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import com.lingji.core.model.ThinkingLevel
import com.lingji.core.provider.ProviderRegistry
import com.lingji.core.provider.thinkingLevelsFor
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

    private val _state = MutableStateFlow(UiState(settings = settingsRepo.load()))
    val state: StateFlow<UiState> = _state.asStateFlow()

    val settings: AISettings get() = _state.value.settings

    // ───────────────────────── 设置 ─────────────────────────

    fun openSettings() = _state.update { it.copy(settingsOpen = true, testResult = null) }

    fun closeSettings() = _state.update { it.copy(settingsOpen = false) }

    fun applySettings(settings: AISettings) = _state.update { it.copy(settings = settings) }

    fun setProvider(provider: APIProvider) {
        val config = ProviderRegistry.config(provider)
        _state.update {
            it.copy(
                settings = it.settings.copy(
                    provider = provider,
                    baseUrl = config.defaultBaseUrl,
                    modelName = config.defaultModelId,
                    thinkingLevel = config.defaultThinkingLevel,
                ),
            )
        }
    }

    fun setBaseUrl(value: String) = _state.update { it.copy(settings = it.settings.copy(baseUrl = value)) }

    fun setApiKey(value: String) = _state.update { it.copy(settings = it.settings.copy(apiKey = value)) }

    fun setModelName(value: String) = _state.update { it.copy(settings = it.settings.copy(modelName = value)) }

    fun setThinkingLevel(level: ThinkingLevel) =
        _state.update { it.copy(settings = it.settings.copy(thinkingLevel = level)) }

    fun thinkingLevels(): List<ThinkingLevel> {
        val current = _state.value.settings
        return ProviderRegistry.config(current.provider).thinkingLevelsFor(current.modelName)
    }

    fun saveSettings() {
        val settings = _state.value.settings
        runCatching { settingsRepo.save(settings) }
            .onSuccess { _state.update { it.copy(savedAt = System.currentTimeMillis(), testResult = "设置已保存到本地 SQLite") } }
            .onFailure { error -> _state.update { it.copy(testResult = "保存失败：${error.message}") } }
    }

    /** 重新从 SQLite 读取设置（用于重启持久化校验）。 */
    fun reloadSettings(): AISettings = settingsRepo.load()

    fun testConnection() {
        if (_state.value.testing) return
        _state.update { it.copy(testing = true, testResult = "正在请求 …") }
        scope.launch {
            val (ok, message) = llm.testConnection(_state.value.settings)
            _state.update {
                it.copy(testing = false, testResult = "${if (ok) "成功" else "失败"}：$message")
            }
        }
    }

    // ───────────────────────── 对话 / 整理 ─────────────────────────

    fun openPanel(panel: Panel) = _state.update {
        it.copy(panel = panel, error = null, streamOutput = "", streamReasoning = "")
    }

    fun closePanel() = _state.update { it.copy(panel = Panel.NONE, running = false) }

    fun clearError() = _state.update { it.copy(error = null) }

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
        scope.launch {
            runCatching {
                llm.chatWithPage(
                    pageContent = noteContent,
                    question = question.trim(),
                    settings = _state.value.settings,
                    onToken = { token -> appendTurn(index, answerDelta = token) },
                    onReasoning = { reasoning -> appendTurn(index, reasoningDelta = reasoning) },
                    pageTitle = noteTitle,
                )
            }.onFailure { e ->
                _state.update { it.copy(error = "对话失败：${e.message ?: e.javaClass.simpleName}") }
            }
            _state.update { it.copy(running = false) }
        }
    }

    fun organize(noteContent: String, noteTitle: String) {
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
            "用 Markdown 输出。不要添加来源编号，不要输出任何解释或客套话。"
        val prompt = "笔记标题：$noteTitle\n\n笔记内容：\n$noteContent\n\n请输出整理后的完整 Markdown 笔记。"
        scope.launch {
            runCatching {
                llm.streamGenerate(
                    prompt = prompt,
                    settings = _state.value.settings,
                    systemPrompt = systemPrompt,
                    onToken = { token -> _state.update { it.copy(streamOutput = it.streamOutput + token) } },
                    onReasoning = { reasoning ->
                        _state.update { it.copy(streamReasoning = it.streamReasoning + reasoning) }
                    },
                )
            }.onFailure { e ->
                _state.update { it.copy(error = "整理失败：${e.message ?: e.javaClass.simpleName}") }
            }
            _state.update { it.copy(running = false) }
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
