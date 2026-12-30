package com.lingji.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowDecoration
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.repository.LibraryRepository
import com.lingji.desktop.data.repository.SettingsRepository
import com.lingji.desktop.data.sync.DesktopServerConfigStore
import com.lingji.desktop.data.sync.DesktopSyncConfigStore
import com.lingji.desktop.data.sync.DesktopSyncLocalStore
import com.lingji.core.sync.SyncApi
import com.lingji.core.sync.SyncRepository
import com.lingji.core.sync.WorkflowAssetFiles
import com.lingji.desktop.ui.AiController
import com.lingji.desktop.ui.EmbeddedServerController
import com.lingji.desktop.ui.LibraryApp
import com.lingji.desktop.ui.LibraryStore
import com.lingji.desktop.ui.LingjiTheme
import com.lingji.desktop.ui.runAgentTaskAutomation
import com.lingji.desktop.ui.runAgentToolsSmoke
import com.lingji.desktop.ui.SyncController
import java.io.File
import kotlinx.coroutines.launch

/**
 * 入口：
 * - 默认：M2 本地库应用（SQLite + 笔记/待办/文件夹编辑 + Markdown 预览）。
 * - `--data DIR`：指定数据目录（默认 ~/.lingji）。
 * - `--ui DIR` / `--check DIR`：M2 自动化取证（建库截图导出 / 重启校验）。
 * - `--api-key-env DIR --api-key-env-phase 1..4`：API Key 环境变量引用取证。
 * - M1 的 `--verify` / `--probe` / `--hidden` / `--helper` 仍保留，用于原生 IME 回归。
 */
@OptIn(ExperimentalComposeUiApi::class)
fun main(args: Array<String>) {
    // 打包后的 app-image 运行时没有 bin/java.exe：主程序用自身启动器再起一个
    // helper 进程（Lingji.exe --ime-helper），保证原生 IME 输入在安装包里同样可用。
    if (args.contains("--ime-helper")) {
        com.lingji.desktop.ui.runNativeImeHelper()
        return
    }

    fun arg(name: String): String? =
        args.indexOf(name).let { index -> if (index >= 0) args.getOrNull(index + 1) else null }

    val verifyDir = arg("--verify")
    val probeDir = arg("--probe")
    val hiddenDir = arg("--hidden")
    val helperDir = arg("--helper")

    if (verifyDir != null || probeDir != null || hiddenDir != null || helperDir != null) {
        runImeDemo(verifyDir, probeDir, hiddenDir, helperDir)
        return
    }

    val settingsVerifyDir = arg("--settings-verify")?.let(::File)
    val settingsCheckDir = arg("--settings-check")?.let(::File)
    val workflowVerifyDir = arg("--workflow-verify")?.let(::File)
    val workflowCheckDir = arg("--workflow-check")?.let(::File)
    val lingentVerifyDir = arg("--lingent-verify")?.let(::File)
    val lingentCheckDir = arg("--lingent-check")?.let(::File)
    val uiDir = arg("--ui")?.let(::File)
    val checkDir = arg("--check")?.let(::File)
    val aiDir = arg("--ai")?.let(::File)
    val aiCheckDir = arg("--ai-check")?.let(::File)
    val syncDir = arg("--m4")?.let(::File)
    val syncCheckDir = arg("--m4-check")?.let(::File)
    val glassDir = arg("--m5")?.let(::File)
    val glassCheckDir = arg("--m5-check")?.let(::File)
    val apiKeyEnvDir = arg("--api-key-env")?.let(::File)
    val apiKeyEnvPhase = arg("--api-key-env-phase")?.toIntOrNull() ?: 1
    val mimoVerifyDir = arg("--mimo-verify")?.let(::File)
    val mimoCheckDir = arg("--mimo-check")?.let(::File)
    val agentTaskDir = arg("--agent-task")?.let(::File)
    val agentTaskQuestion = arg("--agent-task-question")
        ?: arg("--agent-task-question-file")?.let { path -> File(path).takeIf { it.isFile }?.readText(Charsets.UTF_8) }
    val agentSmokeDir = arg("--agent-tools-smoke")?.let(::File)
    val dataDir = arg("--data")?.let(::File)
        ?: File(System.getProperty("user.home"), ".lingji")
    val dbFile = File(dataDir, "lingji.db")
    val db = LingjiDesktopDb(dbFile)
    val repo = LibraryRepository(db)
    val settingsRepo = SettingsRepository(db)
    val syncConfigStore = DesktopSyncConfigStore(db)
    val syncRepository = SyncRepository(
        configStore = syncConfigStore,
        api = SyncApi(),
        store = DesktopSyncLocalStore(db),
        // 工作流图片与 Android 端目录约定一致：<root>/<workflowId>/assets/<name>
        assetFiles = WorkflowAssetFiles(File(dataDir, "workflow_assets")),
    )

    if (agentTaskDir != null) {
        runAgentTaskAutomation(settingsRepo, repo, agentTaskDir, agentTaskQuestion.orEmpty())
        db.close()
        return
    }

    if (agentSmokeDir != null) {
        runAgentToolsSmoke(agentSmokeDir, arg("--agent-smoke-url").orEmpty())
        db.close()
        return
    }

    // 进程内 v7 同步服务：默认只绑回环地址，监听范围 / 端口 / 令牌在云同步页里改。
    // 端口被占用 / 启动失败时只提示并回退为连接外部服务，绝不影响客户端启动。
    // `--sync-port` 仅用于 8765 被系统占用时的调试 / 取证场景，只影响本次运行，不写入设置。
    val serverConfigStore = DesktopServerConfigStore(db)
    val embeddedServer = EmbeddedServerController(
        dataDir = dataDir,
        configStore = serverConfigStore,
        syncConfigStore = syncConfigStore,
        initial = serverConfigStore.load().let { config ->
            arg("--sync-port")?.toIntOrNull()?.takeIf { it in 1..65535 }
                ?.let { config.copy(port = it) } ?: config
        },
    )
    embeddedServer.start()

    application {
        val scope = rememberCoroutineScope()
        val store = remember { LibraryStore(repo, scope, dbFile.absolutePath) }
        val ai = remember { AiController(settingsRepo, scope = scope) }
        val extras = remember {
            com.lingji.desktop.data.agent.DesktopAgentExtras(
                com.lingji.desktop.data.repository.AgentExtrasRepository(db)
            )
        }
        val workflows = remember {
            val root = File(dataDir, "workflow_assets")
            com.lingji.desktop.ui.WorkflowController(
                com.lingji.desktop.data.repository.WorkflowRepository(db),
                com.lingji.desktop.data.repository.DesktopWorkflowRunStore(db),
                com.lingji.desktop.data.repository.DesktopWorkflowNotebookStore(db),
                com.lingji.desktop.data.workflow.DesktopWorkflowAssets(root),
                com.lingji.desktop.data.workflow.WorkflowPackageFiles(root),
                settings = { ai.settings }, scope = scope,
            )
        }
        val lingent = remember {
            com.lingji.desktop.ui.LingentController(
                com.lingji.desktop.data.repository.ConversationRepository(db),
                com.lingji.desktop.data.repository.LibraryNoteStore(repo),
                settings = { ai.settings }, scope = scope, memories = extras::memoryContext,
                extraTools = { images ->
                    extras.refreshEnabled()
                    extras.memoryTools() + extras.tools(images)
                },
                workflowSupport = com.lingji.desktop.ui.LingentWorkflowSupport(
                    workflows.repository, workflows.runs, workflows.assets,
                    start = { workflowId, input, images, conversationId ->
                        workflows.startFromAgent(workflowId, input, images, conversationId)
                    },
                ),
            )
        }
        val sync = remember {
            SyncController(
                syncConfigStore, syncRepository, store, scope,
                afterSync = {
                    ai.refreshModels()
                    extras.repository.reload()
                },
                autoSync = syncDir == null && syncCheckDir == null,
            )
        }
        LaunchedEffect(sync) { sync.startAutoSync() }
        // agent 发起的工作流结束后，把回执写回 Lingent 会话（共享层已按 origin 过滤与去重）。
        LaunchedEffect(workflows, lingent) {
            workflows.onAgentRunFinished = { report -> lingent.appendWorkflowReport(report) }
        }
        val exitStarted = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
        val closeApp: () -> Unit = {
            if (exitStarted.compareAndSet(false, true)) scope.launch {
                if (!store.finish()) {
                    exitStarted.set(false)
                    return@launch
                }
                ai.closePanel()
                ai.cancelSettingsRequest()
                lingent.stop()
                workflows.shutdown()
                extras.close()
                runCatching { embeddedServer.stop() }
                runCatching { db.close() }
                exitApplication()
            }
        }
        val windowState = rememberWindowState(
            position = WindowPosition(Alignment.Center),
            width = 1200.dp,
            height = 790.dp,
        )
        Window(
            onCloseRequest = closeApp,
            title = "灵记 Desktop",
            state = windowState,
            // 信息岛：去掉系统标题栏，窗口控制按钮改由 App 内自绘顶栏提供
            decoration = WindowDecoration.Undecorated(),
        ) {
            LaunchedEffect(window) {
                window.minimumSize = java.awt.Dimension(820, 560)
                window.iconImages = listOfNotNull(javaClass.getResource("/lingji.png")?.let { javax.imageio.ImageIO.read(it) })
            }
            LingjiTheme {
                LibraryApp(
                    store = store,
                    ai = ai,
                    sync = sync,
                    server = embeddedServer,
                    lingent = lingent,
                    workflows = workflows,
                    extras = extras,
                    ownerWindow = window,
                    windowState = windowState,
                    automationLingentDir = lingentVerifyDir ?: lingentCheckDir,
                    automationLingentCheck = lingentCheckDir != null,
                    automationWorkflowDir = workflowVerifyDir ?: workflowCheckDir,
                    automationWorkflowCheck = workflowCheckDir != null,
                    automationSettingsDir = settingsVerifyDir ?: settingsCheckDir,
                    automationSettingsCheck = settingsCheckDir != null,
                    automationUiDir = uiDir,
                    automationCheckDir = checkDir,
                    automationAiDir = aiDir,
                    automationAiCheckDir = aiCheckDir,
                    automationSyncDir = syncDir,
                    automationSyncCheckDir = syncCheckDir,
                    automationGlassDir = glassDir,
                    automationGlassCheckDir = glassCheckDir,
                    automationApiKeyEnvDir = apiKeyEnvDir,
                    automationApiKeyEnvPhase = apiKeyEnvPhase,
                    automationMimoVerifyDir = mimoVerifyDir,
                    automationMimoCheckDir = mimoCheckDir,
                    onExit = closeApp,
                )
            }
        }
    }
}

/** M1 原生 IME 回归入口（代码与证据保留，不在 M2 主流程中）。 */
private fun runImeDemo(verifyDir: String?, probeDir: String?, hiddenDir: String?, helperDir: String?) {
    application {
        Window(
            onCloseRequest = { exitApplication() },
            title = "Lingji Native IME Prototype",
            state = rememberWindowState(
                position = WindowPosition(Alignment.TopStart),
                width = 900.dp,
                height = 720.dp,
            ),
        ) {
            MaterialTheme {
                com.lingji.desktop.NativeImeDemo(
                    window = window,
                    verifyDir = verifyDir,
                    probeDir = probeDir,
                    hiddenDir = hiddenDir,
                    helperDir = helperDir,
                    onExit = { exitApplication() },
                )
            }
        }
    }
}
