package com.lingji.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.Window
import java.io.File

@Composable
fun LibraryApp(
    store: LibraryStore,
    ai: AiController,
    sync: SyncController,
    server: EmbeddedServerController,
    lingent: LingentController,
    workflows: WorkflowController,
    extras: com.lingji.desktop.data.agent.DesktopAgentExtras,
    ownerWindow: Window,
    windowState: WindowState,
    automationUiDir: File?,
    automationCheckDir: File?,
    automationAiDir: File?,
    automationAiCheckDir: File?,
    automationSyncDir: File?,
    automationSyncCheckDir: File?,
    automationGlassDir: File?,
    automationGlassCheckDir: File?,
    automationApiKeyEnvDir: File? = null,
    automationApiKeyEnvPhase: Int = 1,
    automationMimoVerifyDir: File? = null,
    automationMimoCheckDir: File? = null,
    automationLingentDir: File? = null,
    automationLingentCheck: Boolean = false,
    automationWorkflowDir: File? = null,
    automationWorkflowCheck: Boolean = false,
    automationSettingsDir: File? = null,
    automationSettingsCheck: Boolean = false,
    onExit: () -> Unit,
) {
    val state by store.state.collectAsState()
    val aiState by ai.state.collectAsState()
    val syncState by sync.state.collectAsState()
    val lingentState by lingent.state.collectAsState()
    val workflowState by workflows.state.collectAsState()
    val scope = rememberCoroutineScope()
    val library = remember { LibraryView() }
    LaunchedEffect(state.toast) {
        if (state.toast != null) { delay(3600); store.dismissToast() }
    }
    var extrasTab by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        when {
            automationSettingsDir != null -> {
                try { runSettingsVerification(ai, sync, ownerWindow, automationSettingsDir, automationSettingsCheck) }
                finally { onExit() }
            }
            automationWorkflowDir != null -> {
                try {
                    runWorkflowVerification(workflows, ai, ownerWindow, automationWorkflowDir, automationWorkflowCheck)
                } finally { onExit() }
            }
            automationLingentDir != null -> {
                try {
                    runLingentVerification(lingent, ai, ownerWindow, automationLingentDir, automationLingentCheck)
                } finally { onExit() }
            }

            automationUiDir != null -> {
                runM2UiAutomation(store, ownerWindow, automationUiDir)
                onExit()
            }

            automationCheckDir != null -> {
                runM2Check(store, ownerWindow, automationCheckDir)
                onExit()
            }

            automationAiDir != null -> {
                runM3AiAutomation(store, ai, ownerWindow, automationAiDir)
                onExit()
            }

            automationAiCheckDir != null -> {
                runM3AiCheck(store, ai, ownerWindow, automationAiCheckDir)
                onExit()
            }

            automationSyncDir != null -> {
                runM4SyncAutomation(store, sync, ownerWindow, automationSyncDir)
                onExit()
            }

            automationSyncCheckDir != null -> {
                runM4SyncCheck(store, sync, ownerWindow, automationSyncCheckDir)
                onExit()
            }

            automationGlassDir != null -> {
                runM5GlassAutomation(store, ownerWindow, automationGlassDir)
                onExit()
            }

            automationGlassCheckDir != null -> {
                runM5GlassCheck(store, ownerWindow, automationGlassCheckDir)
                onExit()
            }

            automationApiKeyEnvDir != null -> {
                runApiKeyEnvAutomation(store, ai, ownerWindow, automationApiKeyEnvDir, automationApiKeyEnvPhase)
                onExit()
            }

            automationMimoVerifyDir != null -> {
                runMimoVerify(ai, ownerWindow, automationMimoVerifyDir)
                onExit()
            }

            automationMimoCheckDir != null -> {
                runMimoCheck(ai, ownerWindow, automationMimoCheckDir)
                onExit()
            }
        }
    }

    // 信息岛：无边框窗口没有系统标题栏，顶栏和窗口描边都在应用内绘制
    val framed = windowState.placement != WindowPlacement.Maximized
    Column(Modifier.fillMaxSize().background(Paper).then(if (framed) Modifier.border(1.dp, Outline) else Modifier)) {
        AppTitleBar(ownerWindow, windowState, onExit)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val editor = state.editor
            when {
                syncState.open -> SyncScreen(sync, server, syncState, ownerWindow) { sync.closeSettings() }
                extrasTab != null -> AgentExtrasScreen(extras, ownerWindow, extrasTab!!) { extrasTab = null }
                aiState.settingsOpen -> SettingsScreen(ai, aiState, syncState, ownerWindow,
                    onSync = sync::openSettings, onMemory = { extrasTab = "memory" },
                    onMcp = { extrasTab = "mcp" }, onClose = ai::closeSettings)
                lingentState.open -> LingentScreen(lingent, ownerWindow,
                    onMemory = { extrasTab = "memory" }, onMcp = { extrasTab = "mcp" },
                    onSettings = ai::openSettings, onBack = { lingent.close(); scope.launch { store.reload() } })
                workflowState.open -> WorkflowScreen(workflows, ownerWindow, onBack = { workflows.close(); store.refresh() }, onSettings = ai::openSettings)
                editor == null -> LibraryScreen(store, library, state, ownerWindow, ai::openSettings, sync::openSettings, lingent::open, workflows::open)
                else -> EditorScreen(store, ai, aiState, state, editor, ownerWindow)
            }
            lingentState.permission?.let { permission ->
                AlertDialog(onDismissRequest = { lingent.approve(false) }, title = { Text("Lingent 请求工具授权") },
                    text = { Column {
                        Text("${permission.name}\n${permission.arguments}")
                        Spacer(Modifier.height(12.dp))
                        Text("屏幕内容和工具结果可能发送给当前模型；请确认没有隐私信息，且理解本次操作的影响。")
                    } },
                    confirmButton = { TextButton(onClick = { lingent.approve(true) }) { Text("允许这一次") } },
                    dismissButton = { TextButton(onClick = { lingent.approve(false) }) { Text("拒绝") } })
            }
            ReminderHost(store, ownerWindow, syncState.syncing)
            state.toast?.let { message ->
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 104.dp)
                        .clip(RoundedCornerShape(10.dp)).background(Ink)
                        .clickable { store.dismissToast() }
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                ) {
                    Text(message, color = Color.White, fontSize = 12.5.sp)
                }
            }
        }
    }
}
