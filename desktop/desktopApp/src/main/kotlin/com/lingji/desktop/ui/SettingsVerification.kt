package com.lingji.desktop.ui

import com.lingji.core.model.APIProvider
import com.lingji.core.model.ModelConfig
import com.lingji.core.model.ThinkingLevel
import com.lingji.desktop.data.repository.ChangelogRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Window
import java.io.File
import javax.imageio.ImageIO
import javax.swing.RootPaneContainer

suspend fun runSettingsVerification(ai: AiController, sync: SyncController, window: Window, dir: File, checkOnly: Boolean) {
    dir.mkdirs()
    val log = StringBuilder("真实 Compose 窗口与 SQLite；模型及余额均来自本地 HTTP 模拟服务，不代表供应商账户验证。\n")
    fun verify(label: String, result: Boolean) {
        log.appendLine("${if (result) "PASS" else "FAIL"} $label")
        check(result) { label }
    }
    suspend fun waitFor(label: String, condition: () -> Boolean) {
        try { withTimeout(30_000) { while (!condition()) delay(60) } }
        catch (error: Exception) { throw IllegalStateException("等待 $label 失败：${ai.state.value.testResult}", error) }
    }
    suspend fun shot(name: String) {
        delay(650)
        val pane = (window as RootPaneContainer).contentPane
        val p = pane.locationOnScreen
        ImageIO.write(Robot().createScreenCapture(Rectangle(p.x, p.y, pane.width, pane.height)), "png", File(dir, name))
        log.appendLine("SCREEN $name")
    }
    fun add(alias: String, provider: APIProvider, model: String): ModelConfig {
        ai.editModel()
        val draft = ai.state.value.modelDraft!!.copy(alias = alias, provider = provider,
            modelName = model, baseUrl = "http://127.0.0.1:18882/v1", apiKey = "env:LINGJI_SETTINGS_FIXTURE_KEY", thinkingLevel = ThinkingLevel.OFF)
        ai.updateModelDraft(draft)
        ai.saveModelDraft()
        check(ai.state.value.modelDraft == null) { ai.state.value.testResult.orEmpty() }
        return ai.state.value.models.first { it.id == draft.id }
    }
    try {
        delay(1000)
        window.isAlwaysOnTop = true
        window.toFront()
        ai.openSettings()
        if (checkOnly) {
            verify("重启模型列表无重复", ai.state.value.models.size == 3)
            verify("重启主辅引用保留", ai.settings.primaryModelId.isNotEmpty() && ai.settings.assistantModel != null)
            verify("重启保存的是环境变量引用", ai.settings.apiKey == "env:LINGJI_SETTINGS_FIXTURE_KEY")
            verify("重启同步模型开关保留", sync.state.value.config.syncModels)
            ai.testConnection(assistant = true)
            waitFor("重启辅助模型连接") { !ai.state.value.testing }
            verify("重启后辅助模型可调用", ai.state.value.testResult?.startsWith("成功") == true)
            shot("10-restart.png")
        } else {
            verify("旧单套配置迁移一次并选中", ai.state.value.models.size == 1 && ai.settings.primaryModelId.isNotBlank())
            val primary = ai.state.value.models.single()
            verify("旧环境变量原样保留", primary.apiKey == "env:LINGJI_SETTINGS_FIXTURE_KEY")
            repeat(3) { ai.refreshModels() }
            verify("反复读取不重复迁移", ai.state.value.models.single().id == primary.id)
            shot("01-migrated-root.png")
            ai.editModel(primary)
            ai.updateModelDraft(primary.copy(modelName = ""))
            ai.saveModelDraft()
            verify("空模型名拒绝且原配置不变", ai.state.value.modelDraft != null && ai.reloadSettings().modelName == primary.modelName)
            shot("02-invalid-model.png")
            ai.cancelModelEdit()
            val assistant = add("辅助模型测试", APIProvider.DEEPSEEK, "settings-assistant")
            val mimo = add("MiMo 余额测试", APIProvider.XIAOMI, "mimo-v2.5")
            ai.selectAssistant(assistant.id)
            verify("主辅独立选择", ai.settings.primaryModelId == primary.id && ai.settings.assistantModel?.id == assistant.id)
            ai.testConnection()
            waitFor("主模型连接") { !ai.state.value.testing }
            verify("主模型请求使用迁移后的配置", ai.state.value.testResult?.startsWith("成功") == true)
            ai.testConnection(assistant = true)
            waitFor("辅助模型连接") { !ai.state.value.testing }
            verify("辅助模型单独请求成功", ai.state.value.testResult?.startsWith("成功") == true)
            ai.queryBalance(assistant)
            waitFor("DeepSeek余额") { ai.state.value.balanceLoadingId == null }
            verify("DeepSeek余额复用格式", ai.state.value.balanceTexts[assistant.id]?.contains("12.50") == true)
            ai.queryBalance(mimo)
            waitFor("MiMo余额") { ai.state.value.balanceLoadingId == null }
            verify("MiMo现金赠金授信冻结", ai.state.value.balanceTexts[mimo.id]?.let { it.contains("15.00") && it.contains("冻结") && it.contains("授信") } == true)
            ai.queryBalance(assistant.copy(baseUrl = "http://127.0.0.1:18882/denied"))
            waitFor("余额失败") { ai.state.value.balanceLoadingId == null }
            verify("余额失败不冒充数字", ai.state.value.balanceTexts[assistant.id]?.startsWith("查询失败") == true)
            ai.editModel(primary.copy(apiKey = "env:LINGJI_SETTINGS_MISSING_VARIABLE"))
            ai.testConnection(draft = true)
            waitFor("缺失环境变量") { !ai.state.value.testing }
            verify("环境变量错误不泄露key", ai.state.value.testResult?.let { it.contains("不存在") && !it.contains("settings-fixture-only") } == true)
            shot("03-missing-env.png")
            ai.cancelModelEdit()
            ai.queryBalance(assistant.copy(baseUrl = "http://127.0.0.1:18882/slow"))
            delay(100)
            ai.cancelSettingsRequest()
            val before = ai.state.value.balanceTexts
            delay(3300)
            verify("取消后的迟到响应不回写", ai.state.value.balanceLoadingId == null && ai.state.value.balanceTexts == before)
            val deleted = add("删除引用测试", APIProvider.OPENAI, "delete-test")
            ai.selectPrimary(deleted.id)
            ai.selectAssistant(deleted.id)
            ai.deleteModel(deleted.id)
            verify("删除清主辅选择和运行配置", ai.settings.primaryModelId.isEmpty() && ai.settings.assistantModelId.isEmpty() && ai.settings.apiKey.isEmpty())
            ai.selectPrimary(primary.id)
            ai.selectAssistant(assistant.id)
            sync.setModels(true)
            sync.openSettings()
            sync.syncNow()
            waitFor("既有内嵌v6同步") { !sync.state.value.syncing }
            verify("模型经现有v6上传", sync.state.value.result?.startsWith("同步成功") == true)
            shot("04-sync.png")
            sync.closeSettings()
            verify("离线日志已随包加载", ChangelogRepository.load().isNotEmpty())
            window.setSize(860, 700)
            shot("05-narrow-root.png")
            window.setSize(1140, 800)
        }
        log.appendLine("RESULT PASS")
    } catch (error: Throwable) {
        log.appendLine("RESULT FAIL ${error.stackTraceToString()}")
        throw error
    } finally { File(dir, if (checkOnly) "restart.log" else "ui-verification.log").writeText(log.toString(), Charsets.UTF_8) }
}
