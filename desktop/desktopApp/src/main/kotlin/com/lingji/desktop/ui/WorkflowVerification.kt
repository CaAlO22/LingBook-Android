package com.lingji.desktop.ui

import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.core.model.AISettings
import com.lingji.core.model.APIProvider
import com.lingji.core.model.ThinkingLevel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.awt.Color
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Window
import java.awt.image.BufferedImage
import java.io.File
import java.util.UUID
import javax.imageio.ImageIO
import javax.swing.RootPaneContainer

suspend fun runWorkflowVerification(controller: WorkflowController, ai: AiController, window: Window, dir: File, checkOnly: Boolean) {
    dir.mkdirs()
    val log = StringBuilder("真实 Compose Desktop 窗口与 SQLite；模型使用本地 HTTP/SSE 模拟服务，不代表真实供应商或电脑操作效果。\n")
    fun verify(label: String, condition: Boolean) {
        log.appendLine("${if (condition) "PASS" else "FAIL"} $label")
        check(condition) { label }
    }
    suspend fun waitFor(label: String, condition: () -> Boolean) {
        try { withTimeout(30_000) { while (!condition()) delay(80) } }
        catch (e: Exception) { throw IllegalStateException("等待失败：$label；${controller.state.value.error}", e) }
    }
    suspend fun idle() {
        waitFor("操作结束") { !controller.state.value.busy }
        check(controller.state.value.error == null) { controller.state.value.error.orEmpty() }
    }
    suspend fun shot(name: String) {
        delay(650)
        val pane = (window as RootPaneContainer).contentPane
        val point = pane.locationOnScreen
        ImageIO.write(Robot().createScreenCapture(Rectangle(point.x, point.y, pane.width, pane.height)), "png", File(dir, name))
        log.appendLine("SCREEN $name")
    }
    fun markdown(target: String = "结束", text: String = "只调用控制工具；这是本地模拟验证，不操作其他应用。") =
        "#描述\n$text\n#代理者\n手机操作\n#操作与结束条件\n$text\n#下个节点名称\n$target"
    suspend fun select(id: String) { controller.select(id); idle() }
    suspend fun runTo(status: String) {
        controller.start(); idle()
        waitFor("运行状态 $status") { controller.state.value.selectedRun?.status == status }
    }
    try {
        delay(1000)
        window.isAlwaysOnTop = true
        window.toFront()
        controller.open()
        delay(600)
        if (checkOnly) {
            waitFor("重启工作流") { controller.state.value.workflows.isNotEmpty() }
            val workflow = controller.state.value.workflows.first { it.name == "工作流闭环验证" }
            select(workflow.id)
            val nodes = controller.state.value.nodes
            val ref = WorkflowMarkdown.parse(nodes.first().markdown).images.single()
            verify("重启保留节点资产", controller.assets.read(workflow.id, ref) != null)
            val stale = controller.runs.recent(100).first { it.input == "stale-restart-fixture" }
            verify("异常中断不自动执行", stale.status == "failed")
            val paused = controller.runs.active().first { it.workflowId == workflow.id && it.status == "paused" }
            controller.selectRun(paused); idle()
            verify("重启保留提问与运行历史", controller.state.value.messages.any { it.role == "agent" } && paused.pendingQuestion != null)
            shot("11-restart-paused.png")
            controller.setAnswer("重启后回答继续"); controller.sendAnswer(); idle()
            waitFor("重启后完成") { controller.state.value.selectedRun?.status == "done" }
            verify("重启后继续同一运行", controller.state.value.selectedRun?.id == paused.id)
            val stopped = paused.copy(id = UUID.randomUUID().toString(), input = "stop-without-model-fixture")
            controller.runs.insert(stopped)
            controller.selectRun(stopped); idle()
            val config = ai.settings
            ai.applySettings(config.copy(apiKey = ""))
            controller.stop(); idle()
            verify("未配置模型也可终止已持久化暂停任务", controller.state.value.selectedRun?.status == "aborted")
            ai.applySettings(config)
            shot("12-restart-finished.png")
        } else {
            ai.applySettings(AISettings(provider = APIProvider.OPENAI, baseUrl = "http://127.0.0.1:18881/v1",
                apiKey = "local-fixture-only", modelName = "gpt-6-astra", thinkingLevel = ThinkingLevel.OFF))
            ai.saveSettings()
            shot("01-empty.png")
            controller.newWorkflow()
            controller.save()
            waitFor("空名称校验") { !controller.state.value.busy }
            verify("空名称阻止保存并保留草稿", controller.state.value.error != null && controller.state.value.editor != null)
            controller.reportError(null)
            val image = BufferedImage(320, 140, BufferedImage.TYPE_INT_RGB)
            image.createGraphics().also { g ->
                g.color = Color(247, 242, 229); g.fillRect(0, 0, 320, 140)
                g.color = Color(120, 60, 180); g.fillRect(40, 30, 90, 70)
                g.drawString("LOCAL WORKFLOW IMAGE", 40, 120); g.dispose()
            }
            val uri = ChatImages.encode(image)
            val draft = controller.state.value.editor!!.copy(name = "工作流闭环验证", description = "本地模拟：提问、答复、跳转与图片资产",
                nodes = listOf(WorkflowController.NodeDraft(name = "确认", markdown = markdown("完成") + "\n![示意]($uri)"),
                    WorkflowController.NodeDraft(name = "完成", markdown = markdown())))
            controller.editDraft(draft)
            shot("02-editor.png")
            controller.save(); idle()
            val id = draft.id
            verify("保存保留节点 ID", controller.state.value.nodes.map { it.id } == draft.nodes.map { it.id })
            val ref = WorkflowMarkdown.parse(controller.state.value.nodes.first().markdown).images.single()
            verify("内联图迁移为 lingji 资产且字节可读", WorkflowMarkdown.isAssetRef(ref) && controller.assets.read(id, ref) == uri)
            controller.beginEdit()
            controller.editDraft(controller.state.value.editor!!.copy(description = "已编辑；仍沿用安卓节点协议"))
            controller.save(); idle()
            verify("编辑不重新生成节点", controller.state.value.nodes.map { it.id } == draft.nodes.map { it.id })
            shot("03-definition.png")
            controller.setInput("启动附加说明")
            controller.attach(uri)
            runTo("paused")
            val firstRun = controller.state.value.selectedRun!!
            verify("ask_user 暂停并保存问题", firstRun.pendingQuestion?.contains("确认") == true && firstRun.visitCount == 1)
            verify("完整思考落库", controller.runs.messages(firstRun.id).any { it.role == "reasoning" && it.content.contains("第一行。\n第二行") })
            shot("04-paused.png")
            controller.setAnswer("确认，请继续"); controller.sendAnswer(); idle()
            waitFor("回答后结束") { controller.state.value.selectedRun?.status == "done" }
            verify("跳转到下一节点再正常结束", controller.state.value.selectedRun?.currentNodeName == "完成" && controller.state.value.selectedRun?.visitCount == 3)
            val visits = controller.state.value.selectedRun!!.visitCount
            controller.setAnswer("总结这次运行"); controller.sendAnswer(); idle()
            verify("终态普通聊天不隐式恢复", controller.state.value.selectedRun?.status == "done" && controller.state.value.selectedRun?.visitCount == visits &&
                controller.state.value.messages.any { it.content.contains("本地模拟运行复盘") })
            shot("05-completed-chat.png")
            controller.setAnswer("明确恢复继续"); controller.sendAnswer(resume = true); idle()
            waitFor("显式恢复完成") { controller.state.value.selectedRun?.status == "done" && controller.state.value.selectedRun?.visitCount == 1 }
            verify("显式恢复保留旧运行记录", controller.state.value.selectedRun?.id == firstRun.id && controller.state.value.messages.any { it.content.contains("确认后恢复工作流") })
            select(id)
            val zip = File(dir, "workflow-roundtrip.lingji.zip")
            controller.exportZip(zip); idle()
            verify("ZIP 导出", zip.length() > 0)
            controller.importZip(zip); idle()
            val imported = controller.state.value.selectedId!!
            verify("导入分配新 ID 且同名自动编号", imported != id && controller.state.value.workflows.first { it.id == imported }.name == "工作流闭环验证 (2)")
            val importedRef = WorkflowMarkdown.parse(controller.state.value.nodes.first().markdown).images.single()
            verify("ZIP 往返保留图示字节", controller.assets.read(imported, importedRef) == uri)
            shot("06-imported.png")
            controller.delete(imported); idle()
            verify("删除副本不影响原定义及图片", controller.repository.byId(imported) == null && controller.assets.read(id, ref) == uri)
            controller.newWorkflow()
            controller.editDraft(controller.state.value.editor!!.copy(name = "等待与取消验证",
                nodes = listOf(WorkflowController.NodeDraft(name = "等待", markdown = markdown(text = "[WAIT] 本地延迟请求")))))
            controller.save(); idle()
            runTo("running")
            delay(600)
            controller.stop(); idle()
            verify("终止落库", controller.state.value.selectedRun?.status == "aborted")
            delay(4500)
            controller.reload()
            verify("迟到响应不推进节点", controller.state.value.selectedRun?.status == "aborted" && controller.state.value.messages.none { it.content.contains("节点完成") })
            shot("07-cancelled.png")
            controller.newWorkflow()
            controller.editDraft(controller.state.value.editor!!.copy(name = "失败验证",
                nodes = listOf(WorkflowController.NodeDraft(name = "失败", markdown = markdown(text = "[FAIL] 本地服务错误")))))
            controller.save(); idle()
            runTo("failed")
            verify("服务错误明确记入运行记录", controller.state.value.messages.any { it.content.contains("503") || it.content.contains("local workflow fixture failure") })
            shot("08-failed.png")
            select(id)
            window.setSize(860, 700)
            shot("09-narrow.png")
            window.setSize(1140, 800)
            runTo("paused")
            val pending = controller.state.value.selectedRun!!
            controller.runs.insert(pending.copy(id = UUID.randomUUID().toString(), status = "running", input = "stale-restart-fixture"))
            shot("10-before-restart.png")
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
