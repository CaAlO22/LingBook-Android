package com.lingji.app.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.app.R
import com.lingji.app.data.file.SubjectImportResult
import com.lingji.app.data.permissions.StartupPermissionGuide
import com.lingji.app.data.phone.AccessibilitySelfHealer
import com.lingji.app.data.phone.ScreenReadSettings
import com.lingji.app.data.phone.ScreenRecordSettings
import com.lingji.app.data.phone.ScreenRecorder
import com.lingji.app.data.remote.UpdateSource
import com.lingji.app.data.repository.ChangelogRepository
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.DndMode
import com.lingji.app.domain.model.HomePageMode
import com.lingji.app.domain.model.ModelConfig
import com.lingji.app.domain.model.displayName
import com.lingji.app.domain.provider.ProviderRegistry
import com.lingji.app.ui.components.DeleteConfirmDialog
import com.lingji.app.ui.screens.changelog.ChangelogDialog
import com.lingji.app.ui.settings.ModelConfigEditorDialog
import com.lingji.app.ui.settings.WebSearchSettingsContent
import com.lingji.app.ui.settings.components.ModelBalanceRow
import com.lingji.app.ui.settings.components.ModelConfigPicker
import com.lingji.app.ui.settings.components.ModelConfigRow
import com.lingji.app.ui.settings.sync.SyncSettingsContent
import com.lingji.app.ui.settings.update.UpdateTokenSettingsContent
import com.lingji.app.ui.theme.NotoSerifCJKsc
import com.lingji.app.ui.viewmodel.CheckMessage
import com.lingji.app.ui.viewmodel.SubjectViewModel
import com.lingji.app.ui.viewmodel.UpdateViewModel
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * 设置页层级：根索引 + 四个二级页。
 *
 * 每一页都是有独立路由的导航页，转场直接复用全站的进入/退出与返回预测动画，
 * 不在设置内部另做一套局部动效。
 */
enum class SettingsPage(val route: String) {
    ROOT("settings"),
    MODELS("settings/models"),
    SYNC("settings/sync"),
    ASSISTANT("settings/assistant"),
    APP("settings/app")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SubjectViewModel,
    updateViewModel: UpdateViewModel,
    page: SettingsPage,
    onBack: () -> Unit,
    onOpenPage: (SettingsPage) -> Unit = {},
    onOpenWorkflows: () -> Unit = {},
    onOpenMemories: () -> Unit = {},
    onOpenMcp: () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsState()
    val settings = uiState.settings
    // 信息岛：内容绘制到导航栏之下，用底部留白让末尾设置项不被小白条遮挡。
    val density = LocalDensity.current
    val navBarBottom = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
    var testResult by remember { mutableStateOf("") }
    var assistantTestResult by remember { mutableStateOf("") }
    var showModelEditor by remember { mutableStateOf(false) }
    var editingModelConfig by remember { mutableStateOf<ModelConfig?>(null) }
    var deletingModelConfig by remember { mutableStateOf<ModelConfig?>(null) }
    // 余额查询：按模型配置 id 记录进行中 / 结果 / 错误，切页返回后保留上次结果
    var balanceLoadingId by remember { mutableStateOf<String?>(null) }
    var balanceTexts by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var balanceErrorIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showChangelog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    // 历代更新日志随包内置（res/raw/changelog.json），进入设置页读一次即可
    val changelogEntries = remember(context) { ChangelogRepository.load(context) }
    val scope = rememberCoroutineScope()
    val isCheckingUpdate by updateViewModel.isChecking.collectAsState()
    val updateCheckMessage by updateViewModel.checkMessage.collectAsState()

    val scrollState = rememberScrollState()

    androidx.compose.runtime.LaunchedEffect(updateCheckMessage) {
        val msg = updateCheckMessage ?: return@LaunchedEffect
        val text = when (msg) {
            CheckMessage.AlreadyLatest -> context.getString(R.string.update_already_latest)
            is CheckMessage.Failed -> context.getString(R.string.update_check_failed, msg.reason)
        }
        val length = if (msg is CheckMessage.Failed) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        Toast.makeText(context, text, length).show()
        updateViewModel.clearCheckMessage()
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            when (val result = viewModel.importSubject(uri)) {
                is SubjectImportResult.Success -> {
                    val message = if (result.pageCount > 0) {
                        context.getString(R.string.pdf_import_success, result.pageCount)
                    } else {
                        context.getString(R.string.import_success)
                    }
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
                is SubjectImportResult.Failure -> {
                    Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                modifier = Modifier.statusBarsPadding(),
                title = {
                    val titleRes = when (page) {
                        SettingsPage.ROOT -> R.string.settings_title
                        SettingsPage.MODELS -> R.string.settings_group_models
                        SettingsPage.SYNC -> R.string.sync_settings
                        SettingsPage.ASSISTANT -> R.string.settings_group_assistant
                        SettingsPage.APP -> R.string.settings_group_app
                    }
                    Text(
                        text = stringResource(titleRes),
                        style = if (page == SettingsPage.ROOT) {
                            MaterialTheme.typography.headlineLarge.copy(
                                fontFamily = NotoSerifCJKsc,
                                fontSize = 40.sp,
                                letterSpacing = (-0.03).sp
                            )
                        } else {
                            MaterialTheme.typography.headlineSmall.copy(
                                fontFamily = NotoSerifCJKsc,
                                fontSize = 26.sp,
                                letterSpacing = (-0.02).sp
                            )
                        }
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    // 模型配置多为即时保存，保存按钮仅作兜底，放在根页与模型页
                    if (page == SettingsPage.ROOT || page == SettingsPage.MODELS) {
                        TextButton(
                            onClick = {
                                viewModel.saveSettings(settings)
                                Toast.makeText(
                                    context,
                                    R.string.settings_saved,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        ) {
                            Text(stringResource(R.string.save))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = 16.dp,
                    bottom = 16.dp + navBarBottom
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
                when (page) {
                    SettingsPage.ROOT -> {
                        val primaryName = uiState.modelConfigs
                            .firstOrNull { it.id == settings.primaryModelId }?.displayName
                            ?: stringResource(R.string.model_not_selected)
                        val assistantName = uiState.modelConfigs
                            .firstOrNull { it.id == settings.assistantModelId }?.displayName
                            ?: stringResource(R.string.assistant_model_none)
                        SettingsNavCard(
                            title = stringResource(R.string.settings_group_models),
                            subtitle = "$primaryName · $assistantName",
                            onClick = { onOpenPage(SettingsPage.MODELS) }
                        )
                        SettingsNavCard(
                            title = stringResource(R.string.settings_group_assistant),
                            subtitle = stringResource(R.string.settings_group_assistant_desc),
                            onClick = { onOpenPage(SettingsPage.ASSISTANT) }
                        )
                        SettingsNavCard(
                            title = stringResource(R.string.sync_settings),
                            subtitle = stringResource(R.string.settings_group_sync_desc),
                            onClick = { onOpenPage(SettingsPage.SYNC) }
                        )

                        // 首页设置：默认落地页（Lingent / 卡片列表 / 聚合），只有三个选项，留在索引页
                        SettingsCard(title = stringResource(R.string.home_settings_title)) {
                            Text(
                                text = stringResource(R.string.home_settings_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = settings.homePageMode == HomePageMode.LINGENT,
                                    onClick = { viewModel.saveSettings(settings.copy(homePageMode = HomePageMode.LINGENT)) },
                                    label = { Text(stringResource(R.string.home_mode_lingent)) }
                                )
                                FilterChip(
                                    selected = settings.homePageMode == HomePageMode.CARD_LIST,
                                    onClick = { viewModel.saveSettings(settings.copy(homePageMode = HomePageMode.CARD_LIST)) },
                                    label = { Text(stringResource(R.string.home_mode_card_list)) }
                                )
                                FilterChip(
                                    selected = settings.homePageMode == HomePageMode.AGGREGATION,
                                    onClick = { viewModel.saveSettings(settings.copy(homePageMode = HomePageMode.AGGREGATION)) },
                                    label = { Text(stringResource(R.string.home_mode_aggregation)) }
                                )
                            }
                        }

                        SettingsNavCard(
                            title = stringResource(R.string.settings_group_app),
                            subtitle = stringResource(R.string.settings_group_app_desc),
                            onClick = { onOpenPage(SettingsPage.APP) }
                        )
                    }

                    SettingsPage.MODELS -> {
                        // 主模型配置
                        SettingsCard(title = stringResource(R.string.primary_model_config)) {
                            if (uiState.modelConfigs.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.primary_model_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                ModelConfigPicker(
                                    label = stringResource(R.string.primary_model),
                                    configs = uiState.modelConfigs,
                                    selectedId = settings.primaryModelId,
                                    onSelect = { viewModel.selectPrimaryModel(it) }
                                )
                                AgentTemperatureSetting(
                                    value = settings.agentTemperature,
                                    onChange = { viewModel.saveSettings(settings.copy(agentTemperature = it)) }
                                )
                                Button(
                                    onClick = {
                                        testResult = ""
                                        viewModel.testConnection { testResult = it.second }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp)
                                ) {
                                    Text(stringResource(R.string.test_connection))
                                }
                                Button(
                                    onClick = {
                                        val base64 = context.getEmbeddedTestImageBase64()
                                        if (base64 != null) {
                                            testResult = context.getString(R.string.multimodal_test_pending)
                                            viewModel.testMultimodalConnection(base64) { testResult = it.second }
                                        } else {
                                            testResult = "无法加载测试图片"
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp)
                                ) {
                                    Text(stringResource(R.string.test_multimodal_connection))
                                }
                                if (testResult.isNotBlank()) {
                                    Text(
                                        text = testResult,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (testResult.contains("成功") || testResult.contains("ok", ignoreCase = true)) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        },
                                        modifier = Modifier.padding(top = 8.dp)
                                    )
                                }
                            }
                        }

                        // 辅助模型配置
                        SettingsCard(title = stringResource(R.string.assistant_model_config)) {
                            Text(
                                text = stringResource(R.string.assistant_model_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            if (uiState.modelConfigs.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.primary_model_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                ModelConfigPicker(
                                    label = stringResource(R.string.assistant_model),
                                    configs = uiState.modelConfigs,
                                    selectedId = settings.assistantModelId,
                                    noneLabel = stringResource(R.string.assistant_model_none),
                                    onSelect = { viewModel.selectAssistantModel(it) }
                                )
                                Button(
                                    onClick = {
                                        assistantTestResult = ""
                                        viewModel.testAssistantModelConnection { assistantTestResult = it.second }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp)
                                ) {
                                    Text(stringResource(R.string.test_connection))
                                }
                                Button(
                                    onClick = {
                                        val base64 = context.getEmbeddedTestImageBase64()
                                        if (base64 != null) {
                                            assistantTestResult = context.getString(R.string.multimodal_test_pending)
                                            viewModel.testAssistantMultimodalConnection(base64) { assistantTestResult = it.second }
                                        } else {
                                            assistantTestResult = "无法加载测试图片"
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp)
                                ) {
                                    Text(stringResource(R.string.test_multimodal_connection))
                                }
                                if (assistantTestResult.isNotBlank()) {
                                    Text(
                                        text = assistantTestResult,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (assistantTestResult.contains("成功") || assistantTestResult.contains("ok", ignoreCase = true)) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        },
                                        modifier = Modifier.padding(top = 8.dp)
                                    )
                                }
                            }
                        }

                        // 模型配置：用户添加的模型列表
                        SettingsCard(title = stringResource(R.string.model_configs_title)) {
                            Text(
                                text = stringResource(R.string.model_configs_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            if (uiState.modelConfigs.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.model_configs_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                )
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    uiState.modelConfigs.forEach { config ->
                                        Column {
                                            ModelConfigRow(
                                                config = config,
                                                isPrimary = config.id == settings.primaryModelId,
                                                isAssistant = config.id == settings.assistantModelId,
                                                onEdit = {
                                                    editingModelConfig = config
                                                    showModelEditor = true
                                                },
                                                onDelete = { deletingModelConfig = config }
                                            )
                                            // 余额查询入口：只有供应商提供余额接口时才出现
                                            if (ProviderRegistry.config(config.provider).balancePath != null) {
                                                ModelBalanceRow(
                                                    loading = balanceLoadingId == config.id,
                                                    text = balanceTexts[config.id],
                                                    isError = config.id in balanceErrorIds,
                                                    onQuery = {
                                                        if (balanceLoadingId == null) {
                                                            balanceLoadingId = config.id
                                                            viewModel.queryModelBalance(config) { ok, text ->
                                                                balanceLoadingId = null
                                                                balanceTexts = balanceTexts + (config.id to text)
                                                                balanceErrorIds = if (ok) {
                                                                    balanceErrorIds - config.id
                                                                } else {
                                                                    balanceErrorIds + config.id
                                                                }
                                                            }
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            Button(
                                onClick = {
                                    editingModelConfig = null
                                    showModelEditor = true
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp)
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null)
                                Text(
                                    text = stringResource(R.string.add_model),
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                        }
                    }

                    SettingsPage.SYNC -> {
                        SettingsCard(title = stringResource(R.string.sync_settings)) {
                            SyncSettingsContent()
                        }
                    }

                    SettingsPage.ASSISTANT -> {
                        // 3.0 助理能力：工作流 / 记忆 / MCP 三个管理入口
                        SettingsCard(title = stringResource(R.string.settings_group_assistant)) {
                            OutlinedButton(
                                onClick = onOpenWorkflows,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.workflow_title),
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                            OutlinedButton(
                                onClick = onOpenMemories,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Psychology,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.memory_title),
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                            OutlinedButton(
                                onClick = onOpenMcp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Extension,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.mcp_title),
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                        }

                        DreamSettingsCard(
                            settings = settings,
                            onSave = { viewModel.saveSettings(it) }
                        )
                        // 信息岛：Android 16 灵动岛开关，关闭后重要通知统一走普通通知
                        SettingsCard(title = stringResource(R.string.notification_settings_title)) {
                            DreamSwitchRow(
                                title = stringResource(R.string.notification_live_update_enabled),
                                subtitle = stringResource(R.string.notification_live_update_desc),
                                checked = settings.liveUpdateEnabled,
                                onCheckedChange = { viewModel.saveSettings(settings.copy(liveUpdateEnabled = it)) }
                            )
                        }
                        // 搜索工具：开启前必须校验 DeepSeek Key 并测试连接通过
                        SettingsCard(title = stringResource(R.string.web_search_settings_title)) {
                            WebSearchSettingsContent(
                                settings = settings,
                                modelConfigs = uiState.modelConfigs,
                                enabled = settings.webSearchEnabled,
                                onSetEnabled = { enabled, keyInput, onResult ->
                                    viewModel.setWebSearchEnabled(enabled, keyInput, onResult)
                                },
                                onTest = { keyInput, onResult ->
                                    viewModel.testWebSearchConnection(keyInput, onResult)
                                }
                            )
                        }

                        // 信息岛：无障碍自愈——adb 授权后可一键写回被系统强停清空的开关
                        SettingsCard(title = stringResource(R.string.settings_accessibility_card)) {
                            var accessibilityEnabled by remember {
                                mutableStateOf(StartupPermissionGuide.accessibilityEnabled(context))
                            }
                            Text(
                                text = stringResource(
                                    if (accessibilityEnabled) R.string.settings_accessibility_on
                                    else R.string.settings_accessibility_off
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (accessibilityEnabled) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.error
                                }
                            )
                            OutlinedButton(
                                onClick = {
                                    accessibilityEnabled = AccessibilitySelfHealer.ensureEnabled(context)
                                    val message = when {
                                        accessibilityEnabled -> R.string.settings_accessibility_fixed
                                        AccessibilitySelfHealer.canSelfHeal(context) ->
                                            R.string.settings_accessibility_failed
                                        else -> R.string.settings_accessibility_need_adb
                                    }
                                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                    if (!accessibilityEnabled &&
                                        !AccessibilitySelfHealer.canSelfHeal(context)
                                    ) {
                                        context.startActivity(
                                            StartupPermissionGuide.accessibilitySettingsIntent()
                                        )
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Info,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.settings_accessibility_fix),
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                            Text(
                                text = stringResource(R.string.settings_accessibility_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }

                        // 读屏总开关：关掉 = 「不要看我的屏幕」。关后不再弹授权窗、正在跑的
                        // 采集会话当场收尾，助理也会在下一次工具结果里收到「画面已不可用」。
                        SettingsCard(title = stringResource(R.string.screen_read_settings_title)) {
                            var readEnabled by remember {
                                mutableStateOf(ScreenReadSettings.isEnabled(context))
                            }
                            DreamSwitchRow(
                                title = stringResource(R.string.screen_read_switch_title),
                                subtitle = stringResource(R.string.screen_read_switch_desc),
                                checked = readEnabled,
                                onCheckedChange = {
                                    readEnabled = it
                                    // 只写偏好值不够：旧会话必须此刻拆掉，否则用户以为关了、
                                    // 助理其实还在读屏（见 ScreenReadSettings.setEnabled）。
                                    ScreenReadSettings.setEnabled(context, it)
                                }
                            )
                            Text(
                                text = stringResource(R.string.screen_read_settings_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }

                        // 设备操作录制：设备级总开关，默认关；起停只跟采集会话，不与工作流绑定
                        SettingsCard(title = stringResource(R.string.screen_record_settings_title)) {
                            var recordEnabled by remember {
                                mutableStateOf(ScreenRecordSettings.isEnabled(context))
                            }
                            DreamSwitchRow(
                                title = stringResource(R.string.screen_record_switch_title),
                                subtitle = stringResource(R.string.screen_record_switch_desc),
                                checked = recordEnabled,
                                onCheckedChange = {
                                    recordEnabled = it
                                    // 关掉要立刻收尾当前这一段，开着且已有可用采集会话要马上起录，
                                    // 否则会出现「拨了开关却整场没录/没停」。
                                    ScreenRecorder.applyMasterSwitch(context, it)
                                }
                            )
                            Text(
                                text = stringResource(R.string.screen_record_settings_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }

                        // 信息岛：Agent 能力说明（首页 / 笔记内两处 Agent 的工具与任务）
                        SettingsCard(title = stringResource(R.string.agent_guide_title)) {
                            Text(
                                text = stringResource(R.string.agent_guide_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                            AgentGuideSection(
                                title = stringResource(R.string.agent_guide_home_title),
                                lines = listOf(
                                    stringResource(R.string.agent_guide_home_entry),
                                    stringResource(R.string.agent_guide_home_tools),
                                    stringResource(R.string.agent_guide_home_tasks)
                                )
                            )
                            AgentGuideSection(
                                title = stringResource(R.string.agent_guide_note_title),
                                lines = listOf(
                                    stringResource(R.string.agent_guide_note_entry),
                                    stringResource(R.string.agent_guide_note_tools),
                                    stringResource(R.string.agent_guide_note_tasks)
                                )
                            )
                            Text(
                                text = stringResource(R.string.agent_guide_subagent),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                    }

                    SettingsPage.APP -> {
                        SettingsCard(title = stringResource(R.string.app_settings)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        importLauncher.launch(arrayOf("*/*"))
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.FileUpload,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.import_ling_json),
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        modifier = Modifier.padding(start = 4.dp)
                                    )
                                }
                                Button(
                                    onClick = {
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                                        scope.launch {
                                            val ok = if (text.isNullOrBlank()) {
                                                false
                                            } else {
                                                viewModel.importSubject(text)
                                            }
                                            Toast.makeText(
                                                context,
                                                when {
                                                    text.isNullOrBlank() -> context.getString(R.string.clipboard_empty)
                                                    ok -> context.getString(R.string.import_success)
                                                    else -> context.getString(R.string.import_failed)
                                                },
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ContentPaste,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.import_from_clipboard),
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        modifier = Modifier.padding(start = 4.dp)
                                    )
                                }
                            }
                            Button(
                                onClick = { updateViewModel.checkForUpdate() },
                                enabled = !isCheckingUpdate,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp)
                            ) {
                                if (isCheckingUpdate) {
                                    Text(stringResource(R.string.checking_update))
                                } else {
                                    Icon(Icons.Default.SystemUpdate, contentDescription = null)
                                    Text(stringResource(R.string.check_update), modifier = Modifier.padding(start = 8.dp))
                                }
                            }
                            // 历代更新日志：每个版本改了什么，全部内置在安装包里，离线可查
                            OutlinedButton(
                                onClick = { showChangelog = true },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.History,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.changelog_button),
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                            // 更新检查源切换
                            val updateSource by updateViewModel.updateSource.collectAsState()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.update_source_label),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                FilterChip(
                                    selected = updateSource == UpdateSource.GITEE,
                                    onClick = { updateViewModel.setUpdateSource(UpdateSource.GITEE) },
                                    label = { Text("Gitee", style = MaterialTheme.typography.labelSmall) }
                                )
                                FilterChip(
                                    selected = updateSource == UpdateSource.GITHUB,
                                    onClick = { updateViewModel.setUpdateSource(UpdateSource.GITHUB) },
                                    label = { Text("GitHub", style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                            // 访问令牌：匿名调用接口会被限流，填入自己的令牌可提高额度
                            UpdateTokenSettingsContent(viewModel = updateViewModel)

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(R.string.app_info),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                    modifier = Modifier.padding(start = 6.dp)
                                )
                            }
                        }
                    }
                }

            if (showChangelog) {
                ChangelogDialog(
                    entries = changelogEntries,
                    onDismiss = { showChangelog = false }
                )
            }

            if (showModelEditor) {
                ModelConfigEditorDialog(
                    initial = editingModelConfig,
                    onDismiss = { showModelEditor = false },
                    onSave = { config ->
                        viewModel.saveModelConfig(config)
                        showModelEditor = false
                    }
                )
            }

            deletingModelConfig?.let { config ->
                val isSelected = config.id == settings.primaryModelId || config.id == settings.assistantModelId
                DeleteConfirmDialog(
                    title = stringResource(R.string.delete_model),
                    text = stringResource(
                        if (isSelected) R.string.model_config_delete_confirm_selected
                        else R.string.model_config_delete_confirm,
                        config.modelName
                    ),
                    onConfirm = {
                        viewModel.deleteModelConfig(config.id)
                        deletingModelConfig = null
                    },
                    onDismiss = { deletingModelConfig = null }
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

/** 索引页的分组入口卡：标题 + 摘要，点击进入二级页。 */
@Composable
private fun SettingsNavCard(
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = 1.dp,
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DreamSettingsCard(
    settings: AISettings,
    onSave: (AISettings) -> Unit
) {
    var showStartPicker by remember { mutableStateOf(false) }
    var showEndPicker by remember { mutableStateOf(false) }
    var debounce by remember(settings.dreamDebounceMinutes) {
        mutableStateOf(settings.dreamDebounceMinutes.coerceIn(5, 180).toFloat())
    }
    SettingsCard(title = stringResource(R.string.say_settings_title)) {
        DreamSwitchRow(
            title = stringResource(R.string.say_dream_enabled),
            subtitle = stringResource(R.string.say_dream_enabled_desc),
            checked = settings.dreamEnabled,
            onCheckedChange = { onSave(settings.copy(dreamEnabled = it)) }
        )
        if (settings.dreamEnabled) {
            Text(
                text = stringResource(R.string.say_debounce, debounce.roundToInt()),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 12.dp)
            )
            Slider(
                value = debounce,
                onValueChange = { debounce = (it / 5f).roundToInt() * 5f },
                onValueChangeFinished = { onSave(settings.copy(dreamDebounceMinutes = debounce.roundToInt())) },
                valueRange = 5f..180f,
                steps = 34
            )
        }
        DreamSwitchRow(
            title = stringResource(R.string.say_chat_enabled),
            subtitle = stringResource(R.string.say_chat_enabled_desc),
            checked = settings.chatSayEnabled,
            onCheckedChange = { onSave(settings.copy(chatSayEnabled = it)) }
        )
        DreamSwitchRow(
            title = stringResource(R.string.say_urgent_enabled),
            subtitle = stringResource(R.string.say_urgent_enabled_desc),
            checked = settings.urgentSayEnabled,
            onCheckedChange = { onSave(settings.copy(urgentSayEnabled = it)) }
        )
        DreamSwitchRow(
            title = stringResource(R.string.say_dnd_enabled),
            subtitle = stringResource(R.string.say_dnd_enabled_desc),
            checked = settings.dndEnabled,
            onCheckedChange = { onSave(settings.copy(dndEnabled = it)) }
        )
        if (settings.dndEnabled) {
            // 免打扰两种模式：定时只在时间段内生效，不定时一直生效到用户手动关闭
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = settings.dndMode == DndMode.SCHEDULED,
                    onClick = { onSave(settings.copy(dndMode = DndMode.SCHEDULED)) },
                    label = { Text(stringResource(R.string.say_dnd_mode_scheduled)) }
                )
                FilterChip(
                    selected = settings.dndMode == DndMode.INDEFINITE,
                    onClick = { onSave(settings.copy(dndMode = DndMode.INDEFINITE)) },
                    label = { Text(stringResource(R.string.say_dnd_mode_indefinite)) }
                )
            }
            if (settings.dndMode == DndMode.SCHEDULED) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = { showStartPicker = true }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.say_dnd_start, formatMinutes(settings.dndStartMinutes)))
                    }
                    OutlinedButton(onClick = { showEndPicker = true }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.say_dnd_end, formatMinutes(settings.dndEndMinutes)))
                    }
                }
            } else {
                Text(
                    text = stringResource(R.string.say_dnd_indefinite_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }

    if (showStartPicker || showEndPicker) {
        val startPicker = showStartPicker
        val initial = if (startPicker) settings.dndStartMinutes else settings.dndEndMinutes
        val state = rememberTimePickerState(initialHour = initial / 60, initialMinute = initial % 60, is24Hour = true)
        AlertDialog(
            onDismissRequest = { showStartPicker = false; showEndPicker = false },
            title = { Text(stringResource(if (startPicker) R.string.say_dnd_start_title else R.string.say_dnd_end_title)) },
            text = { TimePicker(state = state) },
            confirmButton = {
                TextButton(onClick = {
                    val minutes = state.hour * 60 + state.minute
                    onSave(if (startPicker) settings.copy(dndStartMinutes = minutes) else settings.copy(dndEndMinutes = minutes))
                    showStartPicker = false
                    showEndPicker = false
                }) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { showStartPicker = false; showEndPicker = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun DreamSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun formatMinutes(minutes: Int): String = "%02d:%02d".format(minutes / 60, minutes % 60)

@Composable
private fun SettingsCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = 1.dp,
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun AgentGuideSection(
    title: String,
    lines: List<String>
) {
    Column(modifier = Modifier.padding(top = 12.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary
        )
        lines.forEach { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}

@Composable
private fun AgentTemperatureSetting(
    value: Double,
    onChange: (Double) -> Unit
) {
    // 拖动过程中只更新本地值，松手后再落库，避免每次移动都写设置表。
    var local by remember(value) { mutableStateOf(value.toFloat()) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.agent_temperature),
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                text = String.format(java.util.Locale.US, "%.1f", local),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = local,
            onValueChange = { local = it },
            onValueChangeFinished = { onChange((local * 10).roundToInt() / 10.0) },
            valueRange = 0f..1.5f,
            steps = 14,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = stringResource(R.string.agent_temperature_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
    }
}

private fun Context.getEmbeddedTestImageBase64(): String? {
    val bitmap = BitmapFactory.decodeResource(resources, R.drawable.multimodal_test_image) ?: return null
    val scaled = scaleBitmap(bitmap, 1200)
    val output = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, 85, output)
    val bytes = output.toByteArray()
    return "data:image/jpeg;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
}

private fun scaleBitmap(bitmap: Bitmap, maxDimension: Int): Bitmap {
    val width = bitmap.width
    val height = bitmap.height
    if (width <= maxDimension && height <= maxDimension) return bitmap
    val ratio = width.toFloat() / height.toFloat()
    val newWidth: Int
    val newHeight: Int
    if (width > height) {
        newWidth = maxDimension
        newHeight = (maxDimension / ratio).toInt()
    } else {
        newHeight = maxDimension
        newWidth = (maxDimension * ratio).toInt()
    }
    return Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
}
