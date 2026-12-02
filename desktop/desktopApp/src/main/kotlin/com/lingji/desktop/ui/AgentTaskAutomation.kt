package com.lingji.desktop.ui

import com.lingji.core.agent.desktop.DesktopAgentRunner
import com.lingji.core.agent.windows.WindowsExecutor
import com.lingji.desktop.data.repository.LibraryNoteStore
import com.lingji.desktop.data.repository.LibraryRepository
import com.lingji.desktop.data.repository.SettingsRepository
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.LocalDateTime
import javax.imageio.ImageIO

/**
 * M-C 桌面 agent 真实闭环取证（无界面，独立于 Compose 启动）。
 *
 * 用法：
 *   Lingji --data DIR --agent-task OUT_DIR --agent-task-question "任务原文"
 *
 * 记录：设置（Key 打码）、逐次工具调用、最终回答、SQLite 落库校验、目标窗口截图。
 * 证据写新目录，不覆盖旧目录。
 */
fun runAgentTaskAutomation(
    settingsRepo: SettingsRepository,
    repo: LibraryRepository,
    dir: File,
    question: String
) = runBlocking {
    dir.mkdirs()
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    val startedAt = System.currentTimeMillis()
    logln("M-C 桌面 agent 真实任务 ${LocalDateTime.now()}")
    logln("question=$question")
    val loaded = settingsRepo.load()
    // 成本控制：真实任务关闭思考，只保留工具调用所需的推理
    val settings = loaded.copy(thinkingLevel = com.lingji.core.model.ThinkingLevel.OFF)
    logln("settings.provider=${settings.provider}")
    logln("settings.baseUrl=${settings.baseUrl}")
    logln("settings.model=${settings.modelName}")
    logln("settings.thinking=${settings.thinkingLevel}（原为 ${loaded.thinkingLevel}，任务期间关闭以控成本）")
    logln("settings.apiKey=${maskKey(settings.apiKey)}")
    logln("settings.assistant=${settings.assistantModel?.modelName ?: "(none)"}")

    val toolLog = mutableListOf<String>()
    val runner = DesktopAgentRunner(settings = settings, notes = LibraryNoteStore(repo))
    var streamed = StringBuilder()
    var reasoning = StringBuilder()
    val result = runCatching {
        runner.run(
            question = question,
            maxIterations = 12,
            onToken = { streamed.append(it) },
            onReasoning = { reasoning.append(it) },
            onToolCall = { name, args, toolResult ->
                val line = buildString {
                    append("[").append(toolLog.size + 1).append("] ").append(name).append('\n')
                    append("args: ").append(args.take(600)).append('\n')
                    append("result: ").append(toolResult.take(1600)).append('\n')
                }
                toolLog += line
                logln(line)
            }
        )
    }.getOrElse { error ->
        logln("RUN FAILED: ${error.message}")
        null
    }

    val elapsed = System.currentTimeMillis() - startedAt
    logln("elapsed_ms=$elapsed")
    logln("reasoning_chars=${reasoning.length}")
    if (result != null) {
        logln("tool_calls=${result.toolCalls.size} names=${result.toolCalls.map { it.first }}")
        logln("final=${result.finalText.ifBlank { streamed.toString() }.take(3000)}")
        result.error?.let { logln("agent_error=$it") }
    }

    // 落库校验：直接读 SQLite，不依赖 UI 状态
    val subjects = repo.load().subjects
    val hits = subjects.filter { subject ->
        subject.title.contains("M-C") || subject.pages.orEmpty().any { it.content.contains("MC-20261202-A7") }
    }
    logln("db_subjects_total=${subjects.size}")
    hits.forEach { subject ->
        logln("db_hit subject id=${subject.id} title=${subject.title} type=${subject.type} pages=${subject.pages?.size}")
        subject.pages.orEmpty().forEach { page ->
            logln("  page id=${page.id} title=${page.title} content=${page.content.take(300).replace("\n", "\\n")}")
        }
    }
    val verified = hits.any { subject -> subject.pages.orEmpty().any { it.content.contains("MC-20261202-A7") } }
    logln("db_verified=$verified")
    logln(if (verified) "RESULT: PASS" else "RESULT: FAIL")

    // 截图只作辅助确认，且只截当前前台窗口
    runCatching {
        val frame = WindowsExecutor().captureForegroundWindow()
        if (frame != null) {
            val base64 = frame.dataUri.substringAfter("base64,")
            val bytes = java.util.Base64.getDecoder().decode(base64)
            val shots = File(dir, "screens").apply { mkdirs() }
            File(shots, "01-foreground-window.jpg").writeBytes(bytes)
            logln("screenshot=screens/01-foreground-window.jpg ${frame.width}x${frame.height} window=${frame.window.title}")
        }
    }

    File(dir, "run.txt").writeText(log.toString())
    println(log.toString())
}

/** 工具层冒烟：不调用模型，只验证 Windows 执行层（打开网页 / UIA 快照 / 截屏）。 */
fun runAgentToolsSmoke(dir: File, url: String): Unit = runBlocking {
    dir.mkdirs()
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    val exec = WindowsExecutor()
    logln("M-C 工具层冒烟 ${LocalDateTime.now()}")
    logln("url=$url")
    val window = exec.openUrl(url)
    logln("openUrl foreground=${window?.process} title=${window?.title} rect=${window?.x},${window?.y},${window?.w}x${window?.h}")
    val snap = exec.snapshot()
    logln("snapshot elements=${snap?.elements?.size} texts=${snap?.texts?.size}")
    snap?.elements?.take(40)?.forEach { logln("[${it.index}] ${it.type} \"${it.name}\" editable=${it.editable} rect=${it.x},${it.y},${it.w}x${it.h}") }
    snap?.texts?.take(20)?.forEach { logln("text: $it") }
    val frame = exec.captureForegroundWindow()
    if (frame != null) {
        val shots = File(dir, "screens").apply { mkdirs() }
        val bytes = java.util.Base64.getDecoder().decode(frame.dataUri.substringAfter("base64,"))
        File(shots, "01-smoke-foreground.jpg").writeBytes(bytes)
        logln("screenshot ${frame.width}x${frame.height} window=${frame.window.title}")
    }
    logln(if (snap != null && snap.texts.isNotEmpty()) "RESULT: PASS" else "RESULT: FAIL")
    File(dir, "smoke.txt").writeText(log.toString())
    println(log.toString())
}

private fun maskKey(key: String): String {
    if (key.isBlank()) return "(empty)"
    if (key.startsWith("env:", ignoreCase = true)) {
        val name = key.substringAfter("env:")
        val value = System.getenv(name)
        return "env:$name (present=${value != null}, length=${value?.length?.let { lengthBucket(it) } ?: "-"})"
    }
    return "plaintext(len>0, masked)"
}

private fun lengthBucket(length: Int): String = when {
    length <= 8 -> "<=8"
    length <= 32 -> "9-32"
    length <= 64 -> "33-64"
    else -> ">64"
}
