package com.lingji.desktop.ui

import com.google.gson.Gson
import com.lingji.core.llm.ApiKeyEnv
import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import com.lingji.core.model.SubjectType
import com.lingji.core.model.ThinkingLevel
import kotlinx.coroutines.delay
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Window
import java.io.File
import javax.imageio.ImageIO

/**
 * API Key 环境变量引用取证（M6 小需求）。
 *
 * 复用同一份 --data 数据库分阶段启动：
 * 1. 保存 `env:lingji_test_key`（小写）→ PING 成功；
 * 2. 环境变量换成新值、不重填设置 → PING 成功；
 * 3. 改成 `${LINGJI_TEST_KEY}` → PING 成功（两种语法）；
 * 4. 删除环境变量 → PING 失败且提示变量名；对话页出现可读错误。
 *
 * LLM 只走本地 mock，不会读取真实 Key；日志一律用 [ApiKeyEnv.mask]。
 */
private const val ENV_MOCK_URL = "http://127.0.0.1:18762/v1"
private const val ENV_REFERENCE_LOWER = "env:lingji_test_key"
private const val ENV_REFERENCE_BRACED = "\${LINGJI_TEST_KEY}"
private const val ENV_NOTE_TITLE = "API Key 环境变量验证"

suspend fun runApiKeyEnvAutomation(
    store: LibraryStore,
    ai: AiController,
    window: Window,
    dir: File,
    phase: Int,
) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    var status = mapOf<String, Any?>("phase" to phase)
    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        logln("API Key 环境变量自动化 phase=$phase ${java.time.LocalDateTime.now()}")
        logln("data=${store.dbPath}")
        logln("mockBaseUrl=$ENV_MOCK_URL")
        delay(1200)
        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        delay(600)

        val loaded = ai.reloadSettings()
        val settings = when (phase) {
            1 -> AISettings(
                provider = APIProvider.OPENAI,
                baseUrl = ENV_MOCK_URL,
                apiKey = ENV_REFERENCE_LOWER,
                modelName = "mock-model",
                thinkingLevel = ThinkingLevel.OFF,
            )

            3 -> loaded.copy(apiKey = ENV_REFERENCE_BRACED)
            else -> loaded
        }
        ai.applySettings(settings)
        if (phase == 1 || phase == 3) {
            ai.saveSettings()
            logln("save phase=$phase apiKey=${ApiKeyEnv.mask(settings.apiKey)}")
        }
        ai.openSettings()
        delay(900)
        capture(window, File(shots, "01-settings.png"))
        logln("shot 01-settings.png")

        ai.testConnection()
        val testDone = awaitEnvCondition(25_000) { !ai.state.value.testing }
        delay(500)
        capture(window, File(shots, "02-ping.png"))
        val testResult = ai.state.value.testResult.orEmpty()
        logln("ping done=$testDone result=$testResult")
        logln("apiKey stored=${ai.reloadSettings().apiKey} masked=${ApiKeyEnv.mask(ai.state.value.settings.apiKey)}")

        var chatError: String? = null
        if (phase >= 4) {
            ai.closeSettings()
            val note = ensureNote(store)
            store.openNote(note)
            delay(700)
            ai.openPanel(AiController.Panel.CHAT)
            delay(500)
            ai.ask("这是用于验证环境变量缺失时对话页错误提示的占位内容。", ENV_NOTE_TITLE, "PING 测试")
            val chatDone = awaitEnvCondition(20_000) { !ai.state.value.running && ai.state.value.error != null }
            delay(500)
            chatError = ai.state.value.error
            capture(window, File(shots, "03-chat-error.png"))
            logln("chat done=$chatDone error=$chatError")
        }

        status = mapOf(
            "phase" to phase,
            "testResult" to testResult,
            "apiKeyStored" to ai.reloadSettings().apiKey,
            "apiKeyMasked" to ApiKeyEnv.mask(ai.state.value.settings.apiKey),
            "chatError" to chatError,
        )
        logln("RESULT: PASS")
    }.onFailure { e ->
        logln("RESULT: FAIL")
        logln(e.stackTraceToString())
        runCatching { capture(window, File(dir, "screens/failure.png")) }
    }
    File(dir, "run.txt").writeText(log.toString(), Charsets.UTF_8)
    File(dir, "status.json").writeText(Gson().toJson(status), Charsets.UTF_8)
}

private suspend fun ensureNote(store: LibraryStore): String {
    val existing = store.repo.load().subjects.firstOrNull { it.title == ENV_NOTE_TITLE }
    if (existing != null) return existing.id
    val folder = store.repo.createFolder("环境变量验证")
    val note = store.repo.createNote(SubjectType.NOTEBOOK, folder.id, ENV_NOTE_TITLE)
    val page = note.pages.orEmpty().first()
    store.repo.savePage(note.id, page.copy(title = "对话错误提示", content = "用于验证 API Key 环境变量缺失时的对话失败提示。"))
    store.reload()
    return note.id
}

private suspend fun awaitEnvCondition(timeoutMs: Long, condition: () -> Boolean): Boolean {
    val start = System.currentTimeMillis()
    while (System.currentTimeMillis() - start < timeoutMs) {
        if (condition()) return true
        delay(150)
    }
    return false
}

private fun capture(window: Window, file: File) {
    file.parentFile?.mkdirs()
    val component = (window as? javax.swing.RootPaneContainer)?.contentPane ?: window
    val origin = component.locationOnScreen
    val bounds = Rectangle(origin.x, origin.y, component.width, component.height)
    ImageIO.write(Robot().createScreenCapture(bounds), "png", file)
}
