package com.lingji.desktop.ui

import com.google.gson.Gson
import com.lingji.core.llm.ApiKeyEnv
import com.lingji.core.provider.mimo.MimoConfig
import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import kotlinx.coroutines.delay
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Window
import java.io.File
import javax.imageio.ImageIO

/**
 * MiMo 真实端点配置取证。
 *
 * - `--mimo-verify DIR`：在应用内写入 MiMo 设置（按量计费端点 + env:MIMO_API_KEY），
 *   保存后用应用自身的「测试连接」向真实端点发 PING。
 * - `--mimo-check DIR`：重启后读回 SQLite 设置，确认配置仍在。
 *
 * 只输出 Key 的引用写法（`env:MIMO_API_KEY`）与打码结果；环境变量的值绝不打印。
 */
private const val MIMO_ENV_REFERENCE = "env:MIMO_API_KEY"
private const val MIMO_ENV_NAME = "MIMO_API_KEY"
private const val MIMO_MODEL_ID = "mimo-v2.6-flash"

suspend fun runMimoVerify(ai: AiController, window: Window, dir: File) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    var status = mapOf<String, Any?>("result" to "FAIL")
    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        logln("MiMo 真实端点配置 ${java.time.LocalDateTime.now()}")
        delay(1200)
        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        delay(600)

        // 环境变量只报告存在性与长度量级，不输出内容
        val envValue = ApiKeyEnv.systemLookup(MIMO_ENV_NAME)
        val envPresent = !envValue.isNullOrBlank()
        val envLength = envValue?.length ?: 0
        logln("env $MIMO_ENV_NAME present=$envPresent length=$envLength")
        if (!envPresent) {
            logln("RESULT: FAIL — 环境变量缺失")
            status = mapOf("result" to "FAIL", "reason" to "env missing", "envLength" to 0)
            return@runCatching
        }

        val settings = AISettings(
            provider = APIProvider.XIAOMI,
            baseUrl = MimoConfig.PAY_AS_YOU_GO_URL,
            apiKey = MIMO_ENV_REFERENCE,
            modelName = MIMO_MODEL_ID,
            thinkingLevel = MimoConfig.defaultThinkingLevel,
        )
        ai.applySettings(settings)
        ai.saveSettings()
        ai.openSettings()
        delay(900)
        capture(window, File(shots, "01-settings.png"))
        val stored = ai.reloadSettings()
        logln("saved provider=${stored.provider} baseUrl=${stored.baseUrl} model=${stored.modelName} thinking=${stored.thinkingLevel} apiKey=${ApiKeyEnv.mask(stored.apiKey)}")

        ai.testConnection()
        val done = awaitMimo { !ai.state.value.testing }
        delay(500)
        capture(window, File(shots, "02-ping.png"))
        val testResult = ai.state.value.testResult.orEmpty()
        val pass = done && testResult.startsWith("成功")
        logln("ping done=$done result=$testResult")
        logln("RESULT: ${if (pass) "PASS" else "FAIL"}")
        status = mapOf(
            "result" to if (pass) "PASS" else "FAIL",
            "provider" to stored.provider.name,
            "baseUrl" to stored.baseUrl,
            "model" to stored.modelName,
            "thinking" to stored.thinkingLevel.name,
            "apiKeyReference" to stored.apiKey,
            "apiKeyMasked" to ApiKeyEnv.mask(stored.apiKey),
            "envPresent" to envPresent,
            "envLength" to envLength,
            "ping" to testResult,
        )
    }.onFailure { e ->
        logln("RESULT: FAIL")
        logln(e.stackTraceToString())
        runCatching { capture(window, File(dir, "screens/failure.png")) }
    }
    File(dir, "run.txt").writeText(log.toString(), Charsets.UTF_8)
    File(dir, "status.json").writeText(Gson().toJson(status), Charsets.UTF_8)
}

suspend fun runMimoCheck(ai: AiController, window: Window, dir: File) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        delay(1200)
        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        val settings = ai.reloadSettings()
        ai.applySettings(settings)
        ai.openSettings()
        delay(900)
        capture(window, File(shots, "01-settings-relaunch.png"))

        val checks = listOf(
            "provider = mimo" to (settings.provider == APIProvider.XIAOMI),
            "baseUrl = 按量计费端点" to (settings.baseUrl == MimoConfig.PAY_AS_YOU_GO_URL),
            "model = 指定模型 mimo-v2.6-flash" to (settings.modelName == MIMO_MODEL_ID),
            "apiKey = env 引用" to (settings.apiKey == MIMO_ENV_REFERENCE),
        )
        logln("MiMo 重启持久化校验 ${java.time.LocalDateTime.now()}")
        logln("settings: provider=${settings.provider} baseUrl=${settings.baseUrl} model=${settings.modelName} apiKey=${ApiKeyEnv.mask(settings.apiKey)}")
        checks.forEach { (name, ok) -> logln("${if (ok) "PASS" else "FAIL"}  $name") }
        logln("RESULT: ${if (checks.all { it.second }) "PASS" else "FAIL"}")
    }.onFailure { e ->
        logln("RESULT: FAIL")
        logln(e.stackTraceToString())
    }
    File(dir, "check.txt").writeText(log.toString(), Charsets.UTF_8)
}

private suspend fun awaitMimo(timeoutMs: Long = 60_000, condition: () -> Boolean): Boolean {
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
