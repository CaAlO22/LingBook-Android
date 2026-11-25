package com.lingji.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import com.lingji.app.ui.components.UpdateDialog
import com.lingji.app.ui.navigation.LingjiNavigation
import com.lingji.app.ui.theme.LingjiTheme
import com.lingji.app.ui.components.ObserveImeHeight
import com.lingji.app.ui.viewmodel.NoticePermissionViewModel
import com.lingji.app.ui.viewmodel.UpdateViewModel
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.agent.AgentRunStatusStore
import com.lingji.app.data.mcp.McpManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var screenCaptureManager: ScreenCaptureManager
    @Inject lateinit var mcpManager: McpManager
    @Inject lateinit var agentRunStatusStore: AgentRunStatusStore

    // 信息岛：点助理提醒通知直达首页助理动态
    private val openNoticeInbox = kotlinx.coroutines.flow.MutableStateFlow(false)

    override fun onStart() {
        super.onStart()
        // 前台时由应用内运行岛展示，悬浮岛自动隐藏
        agentRunStatusStore.setAppForeground(true)
    }

    override fun onStop() {
        agentRunStatusStore.setAppForeground(false)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        // 信息岛：底部导航栏使用完全透明样式，让手势小白条悬浮在页面内容之上。
        enableEdgeToEdge(
            navigationBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            )
        )
        setContent {
            LingjiTheme(darkTheme = false) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    ObserveImeHeight()
                    val updateViewModel: UpdateViewModel = hiltViewModel()
                    val updateInfo by updateViewModel.updateInfo.collectAsState()
                    val downloadProgress by updateViewModel.downloadProgress.collectAsState()
                    val updateSource by updateViewModel.updateSource.collectAsState()

                    // Check for update on first composition
                    androidx.compose.runtime.LaunchedEffect(Unit) {
                        updateViewModel.checkForUpdate()
                    }

                    val noticePermissionViewModel: NoticePermissionViewModel = hiltViewModel()
                    val showNoticeGuidance by noticePermissionViewModel.showGuidance.collectAsState()
                    androidx.compose.runtime.LaunchedEffect(Unit) {
                        noticePermissionViewModel.onAppOpened()
                    }
                    androidx.compose.runtime.LaunchedEffect(Unit) {
                        mcpManager.refreshEnabled()
                    }
                    if (showNoticeGuidance) {
                        AlertDialog(
                            onDismissRequest = { noticePermissionViewModel.dismissGuidance() },
                            title = { Text(stringResource(R.string.notice_permission_title)) },
                            text = { Text(stringResource(R.string.notice_permission_text)) },
                            confirmButton = {
                                TextButton(onClick = {
                                    runCatching {
                                        startActivity(noticePermissionViewModel.guidanceIntent())
                                    }
                                    noticePermissionViewModel.dismissGuidance()
                                }) {
                                    Text(stringResource(R.string.notice_permission_go))
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { noticePermissionViewModel.dismissGuidance() }) {
                                    Text(stringResource(R.string.notice_permission_later))
                                }
                            }
                        )
                    }

                    val capturePending by screenCaptureManager.requestPending.collectAsState()
                    val captureLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.StartActivityForResult()
                    ) { result ->
                        val data = result.data
                        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
                            screenCaptureManager.startCapture(result.resultCode, data)
                        } else {
                            screenCaptureManager.dismissRequest()
                        }
                    }
                    if (capturePending) {
                        AlertDialog(
                            onDismissRequest = { screenCaptureManager.dismissRequest() },
                            title = { Text(stringResource(R.string.screen_capture_dialog_title)) },
                            text = { Text(stringResource(R.string.screen_capture_dialog_text)) },
                            confirmButton = {
                                TextButton(onClick = {
                                    captureLauncher.launch(screenCaptureManager.consentIntent())
                                }) {
                                    Text(stringResource(R.string.screen_capture_start))
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { screenCaptureManager.dismissRequest() }) {
                                    Text(stringResource(android.R.string.cancel))
                                }
                            }
                        )
                    }

                    LingjiNavigation(
                        updateViewModel = updateViewModel,
                        openNoticeInbox = openNoticeInbox.collectAsState().value,
                        onNoticeInboxConsumed = { openNoticeInbox.value = false }
                    )

                    // Show update dialog if update available
                    updateInfo?.let { info ->
                        UpdateDialog(
                            updateInfo = info,
                            downloadProgress = downloadProgress,
                            updateSource = updateSource,
                            onUpdate = { updateViewModel.downloadAndInstallApk() },
                            onDismiss = { updateViewModel.dismissUpdate() }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: android.content.Intent?) {
        if (intent?.getBooleanExtra(com.lingji.app.data.reminder.NoticeScheduler.EXTRA_OPEN_INBOX, false) == true) {
            openNoticeInbox.value = true
            intent.removeExtra(com.lingji.app.data.reminder.NoticeScheduler.EXTRA_OPEN_INBOX)
        }
    }
}
