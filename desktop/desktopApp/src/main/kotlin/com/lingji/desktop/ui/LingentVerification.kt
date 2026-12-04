package com.lingji.desktop.ui

import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import com.lingji.core.model.ThinkingLevel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.awt.Color
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Window
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

suspend fun runLingentVerification(
    chat: LingentController,
    ai: AiController,
    window: Window,
    dir: File,
    checkOnly: Boolean,
) {
    dir.mkdirs()
    val log = StringBuilder("Lingent 原生窗口验证；模型为本地 HTTP/SSE 模拟服务，不代表真实供应商效果。\n")
    fun verify(label: String, value: Boolean) {
        log.appendLine("${if (value) "PASS" else "FAIL"} $label")
        check(value) { label }
    }
    suspend fun waitFor(condition: () -> Boolean) = withTimeout(20_000) { while (!condition()) delay(80) }
    suspend fun shot(name: String) {
        delay(500)
        val component = (window as javax.swing.RootPaneContainer).contentPane
        val origin = component.locationOnScreen
        ImageIO.write(Robot().createScreenCapture(Rectangle(origin.x, origin.y, component.width, component.height)), "png", File(dir, name))
        log.appendLine("SCREEN $name")
    }
    try {
        delay(1000)
        window.isAlwaysOnTop = true
        window.toFront()
        chat.open()
        waitFor { chat.state.value.open }
        if (checkOnly) {
            waitFor { chat.state.value.conversations.isNotEmpty() }
            val conversation = chat.state.value.conversations.first { it.title == "Lingent 验证会话" }
            chat.select(conversation.id)
            waitFor { chat.state.value.messages.any { it.role == "assistant" } }
            verify("重启保留历史与图片", chat.state.value.allMessages.any { LingentController.imageUris(it.content).isNotEmpty() })
            verify("重启保留工具轨迹", chat.state.value.allMessages.any { it.role == "tool" })
            verify("重启保留分支", chat.state.value.allMessages.size > chat.state.value.messages.size)
            shot("10-restart-history.png")
        } else {
            ai.applySettings(AISettings(provider = APIProvider.OPENAI, baseUrl = "http://127.0.0.1:18879/v1",
                apiKey = "local-fixture-only", modelName = "gpt-6-astra", thinkingLevel = ThinkingLevel.OFF))
            ai.saveSettings()
            shot("01-empty.png")
            val image = BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB)
            image.createGraphics().also { g ->
                g.color = Color(245, 240, 230); g.fillRect(0, 0, 320, 180)
                g.color = Color(100, 60, 170); g.fillOval(100, 30, 100, 100)
                g.drawString("LOCAL IMAGE FIXTURE", 60, 160); g.dispose()
            }
            chat.attach(ChatImages.encode(image))
            chat.setDraft("[TOOLS] 创建验证笔记，检查附图")
            shot("02-image-draft.png")
            chat.send()
            waitFor { !chat.state.value.running }
            verify("首轮无错误", chat.state.value.error == null)
            verify("回复与工具过程可见", chat.state.value.messages.any { it.role == "assistant" } && chat.state.value.messages.any { it.role == "tool" })
            verify("草稿仅落库后清空", chat.state.value.draft.isEmpty() && chat.state.value.attachments.isEmpty())
            val id = chat.state.value.conversationId!!
            chat.rename(id, "Lingent 验证会话")
            waitFor { chat.state.value.conversations.any { it.title == "Lingent 验证会话" } }
            shot("03-tool-answer.png")
            chat.setDraft("继续检查历史")
            chat.send()
            waitFor { !chat.state.value.running }
            verify("多轮对话落库", chat.state.value.messages.count { it.role == "user" } == 2)
            val oldAnswer = chat.state.value.messages.last { it.role == "assistant" }
            chat.retry(oldAnswer)
            waitFor { !chat.state.value.running }
            verify("重试保留旧回答", chat.state.value.allMessages.any { it.id == oldAnswer.id } && chat.state.value.messages.last().id != oldAnswer.id)
            val newAnswer = chat.state.value.messages.last()
            chat.switchVersion(newAnswer.id, -1)
            waitFor { chat.state.value.messages.lastOrNull()?.id == oldAnswer.id }
            verify("旧版本可切换", chat.state.value.messages.last().id == oldAnswer.id)
            shot("04-versions.png")
            val editUser = chat.state.value.messages.last { it.role == "user" }
            chat.edit(editUser, "编辑后的新分支")
            waitFor { !chat.state.value.running }
            verify("编辑保留旧用户分支", chat.state.value.allMessages.any { it.id == editUser.id } && chat.state.value.messages.any { it.content == "编辑后的新分支" })
            chat.export(File(dir, "conversation-export.md"))
            waitFor { File(dir, "conversation-export.md").exists() }
            verify("导出当前活动分支", File(dir, "conversation-export.md").readText().contains("编辑后的新分支"))
            chat.setDraft("[SCREEN] 截图验证")
            chat.send()
            waitFor { chat.state.value.permission != null || !chat.state.value.running }
            verify("截图前请求授权", chat.state.value.permission?.name == "screenshot")
            shot("05-screen-permission.png")
            chat.approve(false)
            waitFor { !chat.state.value.running }
            verify("拒绝截图可见", chat.state.value.messages.any { it.role == "tool" && it.content.contains("未授权") })
            shot("06-denied.png")
            chat.setDraft("[FAIL] 验证错误")
            chat.send()
            waitFor { !chat.state.value.running }
            verify("服务错误显式展示", chat.state.value.error != null)
            shot("07-error.png")
            chat.setDraft("[WAIT] 验证取消")
            chat.send()
            waitFor { chat.state.value.messages.any { it.content.contains("[WAIT]") } }
            chat.newConversation()
            delay(4800)
            verify("取消后不会串写新会话", chat.state.value.conversationId == null && chat.state.value.messages.isEmpty())
            chat.select(id)
            waitFor { chat.state.value.allMessages.isNotEmpty() }
            verify("取消后没有迟到的工具行", chat.state.value.allMessages.last().role == "user")
            val cancelled = chat.state.value.messages.last()
            chat.deleteMessage(cancelled.id)
            waitFor { chat.state.value.allMessages.none { it.id == cancelled.id } }
            val failed = chat.state.value.messages.last { it.role == "user" && it.content.contains("[FAIL]") }
            chat.deleteMessage(failed.id)
            waitFor { chat.state.value.allMessages.none { it.id == failed.id } }
            window.setSize(860, 700)
            shot("08-narrow.png")
            window.setSize(1140, 800)
            shot("09-final.png")
        }
        log.appendLine("RESULT PASS")
    } catch (e: Throwable) {
        log.appendLine("RESULT FAIL\n${e.stackTraceToString()}")
        runCatching { shot("failure.png") }
        throw e
    } finally {
        File(dir, if (checkOnly) "restart.log" else "ui-verification.log").writeText(log.toString())
    }
}
