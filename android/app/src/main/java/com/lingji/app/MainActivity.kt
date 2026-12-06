package com.lingji.app

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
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
import androidx.lifecycle.lifecycleScope
import com.lingji.app.data.file.FileManager
import com.lingji.app.data.file.PdfImportResult
import com.lingji.app.data.reminder.TodoReminderLanding
import com.lingji.app.data.reminder.TodoReminderScheduler
import com.lingji.app.data.share.SharedContentReader
import com.lingji.app.data.share.SharedPayload
import com.lingji.app.ui.components.UpdateDialog
import com.lingji.app.ui.components.StartupPermissionDialog
import com.lingji.app.ui.navigation.LingjiNavigation
import com.lingji.app.ui.theme.LingjiTheme
import com.lingji.app.ui.components.ObserveImeHeight
import com.lingji.app.ui.viewmodel.NoticePermissionViewModel
import com.lingji.app.ui.viewmodel.StartupPermissionViewModel
import com.lingji.app.ui.viewmodel.UpdateViewModel
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.agent.AgentRunStatusStore
import com.lingji.app.data.mcp.McpManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var screenCaptureManager: ScreenCaptureManager
    @Inject lateinit var mcpManager: McpManager
    @Inject lateinit var agentRunStatusStore: AgentRunStatusStore
    @Inject lateinit var sharedContentReader: SharedContentReader
    @Inject lateinit var fileManager: FileManager

    // 信息岛：点助理通知直达对应的主动会话
    private val openNoticeConversation = MutableStateFlow<String?>(null)

    // 信息岛：点待办提醒通知直达聚合页分区
    private val openTodoReminder = MutableStateFlow<TodoReminderLanding?>(null)

    // 信息岛：系统分享——暂存待处理的分享内容，交给 Compose 层消费后清空
    private val sharedPayload = MutableStateFlow<SharedPayload?>(null)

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
        // 配置变更重建时 savedInstanceState 非空，原分享已消费过，避免重复触发
        if (savedInstanceState == null) handleShareIntent(intent)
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
                    val pendingShare by sharedPayload.collectAsState()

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

                    // 信息岛：3.0 更新后的一次性权限体检——版本号变化时检查核心权限，缺失则引导开启。
                    val startupPermissionViewModel: StartupPermissionViewModel = hiltViewModel()
                    val permissionGuideVisible by startupPermissionViewModel.visible.collectAsState()
                    val permissionGuideItems by startupPermissionViewModel.items.collectAsState()
                    androidx.compose.runtime.LaunchedEffect(Unit) {
                        startupPermissionViewModel.onAppOpened()
                    }
                    if (permissionGuideVisible) {
                        StartupPermissionDialog(
                            items = permissionGuideItems,
                            onDismiss = { startupPermissionViewModel.dismiss() },
                            onRefresh = { startupPermissionViewModel.refresh() }
                        )
                    }

                    val captureRequest by screenCaptureManager.consentRequest.collectAsState()
                    val captureLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.StartActivityForResult()
                    ) { result ->
                        val data = result.data
                        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
                            // 成功带回授权：先记「用户已回答」，再交给服务建会话。
                            // 这里不能再走 dismissRequest()——那会被当成「用户取消」，
                            // 让等待中的工具误以为还要问用户一次。
                            screenCaptureManager.startCapture(result.resultCode, data)
                        } else {
                            screenCaptureManager.dismissRequest()
                        }
                    }
                    captureRequest?.let { request ->
                        // 三种情形分开说：首次开启、曾授权已失效、刚授权就被系统中断。
                        // 用户看到「未开启」会困惑（明明刚点过同意），看到「已失效」也解释不了
                        // 为什么通知栏的共享提示一秒就没了；中断版要给出去设置里放行后台的线索。
                        val titleRes = when {
                            request.interrupted -> R.string.screen_capture_interrupted_title
                            request.expired -> R.string.screen_capture_expired_title
                            else -> R.string.screen_capture_dialog_title
                        }
                        val textRes = when {
                            request.interrupted -> R.string.screen_capture_interrupted_text
                            request.expired -> R.string.screen_capture_expired_text
                            else -> R.string.screen_capture_dialog_text
                        }
                        AlertDialog(
                            onDismissRequest = { screenCaptureManager.dismissRequest() },
                            title = { Text(stringResource(titleRes)) },
                            text = { Text(stringResource(textRes)) },
                            confirmButton = {
                                TextButton(onClick = {
                                    // 用户主动点「开始捕获」= 明确再次发起：把取消/停止留下的
                                    // 「先别问」静默和弹窗预算一起清掉，这一次一定要问到他。
                                    screenCaptureManager.noteUserInitiated()
                                    // 每次点确认都重新取一份授权结果：授权 token 只能用一次，
                                    // 复用上一次那份会让已经建好的投影当场失效。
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
                        openNoticeConversation = openNoticeConversation.collectAsState().value,
                        onNoticeConversationConsumed = { openNoticeConversation.value = null },
                        sharedPayload = pendingShare,
                        onSharedPayloadConsumed = { sharedPayload.value = null },
                        openTodoReminder = openTodoReminder.collectAsState().value,
                        onTodoReminderConsumed = { openTodoReminder.value = null }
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
        handleShareIntent(intent)
    }

    private fun handleIntent(intent: android.content.Intent?) {
        val target = intent ?: return
        // 信息岛：点开灵动岛通知即撤销常驻通知，避免状态栏胶囊残留
        val dismissKey = com.lingji.app.data.reminder.ImportantNotification.EXTRA_DISMISS_NOTIFICATION_ID
        if (target.hasExtra(dismissKey)) {
            com.lingji.app.data.reminder.ImportantNotification.dismiss(
                this,
                target.getIntExtra(dismissKey, 0)
            )
            target.removeExtra(dismissKey)
        }
        // 信息岛：点待办提醒通知落到聚合页分区；旧通知不带这个 extra，落点保持原样。
        val reminderSection = target.getStringExtra(TodoReminderScheduler.EXTRA_TARGET_SECTION)
        if (!reminderSection.isNullOrBlank()) {
            openTodoReminder.value = TodoReminderLanding(
                section = reminderSection,
                itemId = target.getStringExtra(TodoReminderScheduler.EXTRA_TARGET_ITEM_ID)
            )
            target.removeExtra(TodoReminderScheduler.EXTRA_TARGET_SECTION)
            target.removeExtra(TodoReminderScheduler.EXTRA_TARGET_ITEM_ID)
        }
        val conversationId = target.getStringExtra(
            com.lingji.app.data.reminder.NoticeScheduler.EXTRA_OPEN_CONVERSATION
        ) ?: return
        openNoticeConversation.value = conversationId
        target.removeExtra(com.lingji.app.data.reminder.NoticeScheduler.EXTRA_OPEN_CONVERSATION)
    }

    /** 信息岛：系统分享——PDF 导入为笔记本，其余内容继续交给 Agent。 */
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        // URI 读取权限只随本次 Intent 授予，拿到后立刻处理
        lifecycleScope.launch {
            try {
                val pdfUris = sharedContentReader.getStreamUris(intent)
                    .filter { fileManager.isPdf(it) }
                    .distinct()
                var importedPdfCount = 0
                var failedPdfCount = 0
                var firstFailureMessage: String? = null
                for (uri in pdfUris) {
                    when (val result = fileManager.importPdfSubject(uri)) {
                        is PdfImportResult.Success -> importedPdfCount++
                        is PdfImportResult.Failure -> {
                            failedPdfCount++
                            if (firstFailureMessage == null) firstFailureMessage = result.message
                        }
                    }
                }

                // PDF 已单独落库，不再重复渲染给 Agent；同一分享中的文本/其他附件仍按原流程处理。
                val payload = sharedContentReader.read(intent, excludedUris = pdfUris.toSet())
                if (payload != null) {
                    sharedPayload.value = payload
                } else if (pdfUris.isNotEmpty()) {
                    // 空 payload 仅用于触发导航回到首页，让导入结果可见。
                    sharedPayload.value = SharedPayload()
                }

                when {
                    importedPdfCount > 0 && failedPdfCount > 0 -> {
                        val message = getString(
                            R.string.pdf_import_partial_success,
                            importedPdfCount,
                            failedPdfCount,
                            firstFailureMessage ?: getString(R.string.pdf_import_failed)
                        )
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                    }
                    importedPdfCount > 0 -> Toast.makeText(
                        this@MainActivity,
                        getString(R.string.pdf_import_share_success, importedPdfCount),
                        Toast.LENGTH_LONG
                    ).show()
                    failedPdfCount > 0 -> Toast.makeText(
                        this@MainActivity,
                        firstFailureMessage ?: getString(R.string.pdf_import_failed),
                        Toast.LENGTH_LONG
                    ).show()
                    payload == null -> Toast.makeText(
                        this@MainActivity,
                        R.string.share_read_failed,
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SharedContent", "处理分享 Intent 失败", e)
                Toast.makeText(this@MainActivity, R.string.share_read_failed, Toast.LENGTH_LONG).show()
            }
        }
    }
}
