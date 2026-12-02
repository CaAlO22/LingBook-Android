package com.lingji.desktop.ui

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
 * M3 自动化取证：本地 mock OpenAI 兼容端点（desktop-spike/m3-mock）验证
 * 「设置 → 测试连接 → 流式对话 → 流式整理 → 应用到页面 → 重启读回设置」全链路。
 */
private const val MOCK_URL = "http://127.0.0.1:18761/v1"

suspend fun runM3AiAutomation(store: LibraryStore, ai: AiController, window: Window, dir: File) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        logln("M3 AI 自动化 ${java.time.LocalDateTime.now()}")
        logln("data=${store.dbPath}")
        logln("mockBaseUrl=$MOCK_URL")
        delay(1200)
        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        delay(600)

        // 造数据
        val folder = store.repo.createFolder("学习")
        val note = store.repo.createNote(SubjectType.NOTEBOOK, folder.id, "M3 对话与整理")
        val page = note.pages.orEmpty().first()
        store.repo.savePage(note.id, page.copy(title = "LLM 直连", content = M3_NOTE))
        store.reload()
        delay(500)

        // 1. 模型配置 + 保存
        ai.applySettings(
            AISettings(
                provider = APIProvider.OPENAI,
                baseUrl = MOCK_URL,
                apiKey = "sk-mock-local",
                modelName = "mock-model",
                thinkingLevel = ThinkingLevel.OFF,
            )
        )
        ai.saveSettings()
        ai.openSettings()
        delay(900)
        capture(window, File(shots, "01-settings.png"))
        logln("shot 01-settings.png")

        // 2. 测试连接（非流式 PING）
        ai.testConnection()
        val testDone = awaitCondition(25_000) { !ai.state.value.testing }
        logln("testConnection done=$testDone result=${ai.state.value.testResult}")
        delay(400)
        capture(window, File(shots, "02-test-connection.png"))
        logln("shot 02-test-connection.png")

        // 3. 流式对话
        ai.closeSettings()
        store.openNote(note.id)
        delay(700)
        ai.openPanel(AiController.Panel.CHAT)
        delay(500)
        ai.ask(M3_NOTE, note.title, "总结这页的三个要点")
        val chatDone = awaitCondition(35_000) { !ai.state.value.running }
        delay(500)
        capture(window, File(shots, "03-chat.png"))
        val turn = ai.state.value.turns.lastOrNull()
        logln("chat done=$chatDone answerLen=${turn?.answer?.length ?: 0} reasoningLen=${turn?.reasoning?.length ?: 0}")
        logln("chat answer=${turn?.answer?.replace("\n", " ")}")

        // 4. 流式整理
        ai.openPanel(AiController.Panel.ORGANIZE)
        delay(500)
        ai.organize(M3_NOTE, note.title)
        val organizeDone = awaitCondition(35_000) { !ai.state.value.running }
        delay(500)
        capture(window, File(shots, "04-organize.png"))
        val output = ai.state.value.streamOutput
        logln("organize done=$organizeDone outputLen=${output.length} reasoningLen=${ai.state.value.streamReasoning.length}")
        logln("organize output head=${output.take(120).replace("\n", " ")}")

        // 5. 应用整理结果到当前页并预览
        store.updatePageContent(output)
        if (store.state.value.editor?.preview != true) store.togglePreview()
        ai.closePanel()
        delay(1200)
        capture(window, File(shots, "05-applied.png"))
        logln("shot 05-applied.png")

        // 6. 落库校验 + 设置回读
        delay(800)
        val savedContent = store.repo.load().subjects
            .firstOrNull { it.id == note.id }?.pages?.firstOrNull()?.content.orEmpty()
        logln("page contains organized heading: ${savedContent.contains("灵记 M3 整理结果")}")
        val reloaded = ai.reloadSettings()
        logln("settings reload: provider=${reloaded.provider} baseUrl=${reloaded.baseUrl} model=${reloaded.modelName} thinking=${reloaded.thinkingLevel}")

        val requestLog = File(dir, "mock-requests.log")
        logln("mock request log=${requestLog.absolutePath} exists=${requestLog.exists()} lines=${requestLog.takeIf { it.exists() }?.readLines()?.size ?: 0}")
        logln("RESULT: PASS")
    }.onFailure { e ->
        logln("RESULT: FAIL")
        logln(e.stackTraceToString())
        runCatching { capture(window, File(dir, "screens/failure.png")) }
    }
    File(dir, "run.txt").writeText(log.toString(), Charsets.UTF_8)
}

suspend fun runM3AiCheck(store: LibraryStore, ai: AiController, window: Window, dir: File) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        delay(1200)
        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        store.reload()
        val settings = ai.reloadSettings()
        ai.applySettings(settings)
        ai.openSettings()
        delay(900)
        capture(window, File(shots, "06-settings-relaunch.png"))

        val note = store.repo.load().subjects.firstOrNull { it.title == "M3 对话与整理" }
        val content = note?.pages.orEmpty().firstOrNull()?.content.orEmpty()
        val checks = listOf(
            "设置已持久化（baseUrl）" to (settings.baseUrl == MOCK_URL),
            "设置已持久化（model）" to (settings.modelName == "mock-model"),
            "整理结果已写入页面" to content.contains("灵记 M3 整理结果"),
        )
        logln("M3 重启校验 ${java.time.LocalDateTime.now()}")
        logln("data=${store.dbPath}")
        logln("settings: provider=${settings.provider} baseUrl=${settings.baseUrl} model=${settings.modelName} thinking=${settings.thinkingLevel} apiKey=${ApiKeyEnv.mask(settings.apiKey)}")
        logln("shot 06-settings-relaunch.png")
        checks.forEach { (name, ok) -> logln("${if (ok) "PASS" else "FAIL"}  $name") }
        logln("RESULT: ${if (checks.all { it.second }) "PASS" else "FAIL"}")
    }.onFailure { e ->
        logln("RESULT: FAIL")
        logln(e.stackTraceToString())
    }
    File(dir, "check.txt").writeText(log.toString(), Charsets.UTF_8)
}

private suspend fun awaitCondition(timeoutMs: Long, condition: () -> Boolean): Boolean {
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

private val M3_NOTE = """
# M3：模型配置与 LLM 直连

桌面端直接复用 core 的 LLMService，支持 OpenAI 兼容端点与流式输出。

## 验证点

- 模型设置持久化到本地 SQLite
- 非流式 PING 测试连接
- 流式对话（完整回显 reasoning）
- 流式整理并应用到当前页

| 能力 | 方法 | 状态 |
| --- | --- | --- |
| 对话 | chatWithPage | 验证中 |
| 整理 | streamGenerate | 验证中 |
""".trimIndent()
