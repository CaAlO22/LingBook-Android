package com.lingji.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.core.llm.ApiKeyEnv
import com.lingji.core.model.APIProvider
import com.lingji.core.model.ModelConfig
import com.lingji.core.model.displayName
import com.lingji.core.provider.ProviderRegistry
import com.lingji.core.provider.thinkingLevelsFor
import com.lingji.core.provider.defaultThinkingLevelFor
import com.lingji.desktop.data.repository.ChangelogRepository
import java.awt.Window
import java.text.SimpleDateFormat
import java.util.Date

@Composable
fun SettingsScreen(
    ai: AiController,
    aiState: AiController.UiState,
    syncState: SyncController.UiState,
    ownerWindow: Window,
    onSync: () -> Unit,
    onMemory: () -> Unit,
    onMcp: () -> Unit,
    onClose: () -> Unit,
) {
    var page by remember { mutableStateOf("root") }
    var deleting by remember { mutableStateOf<ModelConfig?>(null) }
    var discard by remember { mutableStateOf(false) }
    val draft = aiState.modelDraft
    val settings = aiState.settings
    val primary = aiState.models.find { it.id == settings.primaryModelId }?.displayName ?: "未选择主模型"
    val assistant = aiState.models.find { it.id == settings.assistantModelId }?.displayName ?: "不使用辅助模型"
    val logs = remember { ChangelogRepository.load() }

    Column(Modifier.fillMaxSize().background(Paper).wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = 980.dp).fillMaxWidth().padding(28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DeskButton("返回", Mark.Back) {
                if (draft != null) discard = true
                else if (page != "root") { ai.cancelSettingsRequest(); page = "root" }
                else onClose()
            }
            Text(when { draft != null -> if (aiState.editingExisting) "编辑模型" else "添加模型"
                page == "models" -> "模型配置"; page == "changelog" -> "更新日志"; else -> "设置中心" },
                color = Ink, fontSize = 22.sp, fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            if (draft != null) ToolButton("保存", primary = true, onClick = ai::saveModelDraft)
            else if (page == "models") ToolButton("添加模型", primary = true) { ai.editModel() }
        }
        aiState.testResult?.let { message ->
            SelectionContainer {
                Text(message, color = if (message.contains("失败")) MaterialTheme.colorScheme.error else InkSoft,
                    fontSize = 12.sp, modifier = Modifier.fillMaxWidth().heightIn(max = 95.dp))
            }
        }
        if (aiState.testing || aiState.balanceLoadingId != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("请求中…", color = InkSoft, fontSize = 12.sp)
                TextButton(onClick = ai::cancelSettingsRequest) { Text("取消请求") }
            }
        }
        if (draft != null) {
            key(draft.id) { ModelEditor(ai, draft, ownerWindow) }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = remember(page) { androidx.compose.foundation.lazy.LazyListState() },
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (page) {
                    "root" -> {
                        item { Section("智能助手") }
                        item { SettingsLink(Mark.Spark, "模型配置", "主模型 · $primary      辅助模型 · $assistant") { page = "models" } }
                        item { SettingsLink(Mark.Book, "长期记忆", "查看和管理保存在本机的助手记忆", onMemory) }
                        item { SettingsLink(Mark.Flow, "MCP 服务器", "配置助手可以调用的外部工具", onMcp) }
                        item { Section("数据与应用") }
                        item {
                            val last = if (syncState.lastSyncAt > 0)
                                "上次同步 " + SimpleDateFormat("MM-dd HH:mm").format(Date(syncState.lastSyncAt)) else "尚未同步"
                            SettingsLink(Mark.Sync, "云同步", syncState.result ?: "$last    ·    选择同步内容和服务器", onSync)
                        }
                        item { SettingsLink(Mark.List, "更新日志", "查看 Android 版本历史") { page = "changelog" } }
                        item { SettingsCard {
                            Text("键盘快捷键", fontWeight = FontWeight.SemiBold, color = Ink)
                            Text("Ctrl + N    新建笔记本或页面       Ctrl + F    搜索笔记       Ctrl + S    保存", color = InkSoft, fontSize = 13.sp)
                            Text("Ctrl + B    加粗       F11    专注模式       Esc    返回或退出专注", color = InkSoft, fontSize = 13.sp)
                        } }
                    }
                    "models" -> {
                        item { SettingsCard {
                            Text("主／辅助模型", color = Ink, fontWeight = FontWeight.SemiBold)
                            ModelPicker("主模型", aiState.models, settings.primaryModelId, ai::selectPrimary)
                            ModelPicker("辅助模型", aiState.models, settings.assistantModelId, ai::selectAssistant)
                            Text("主模型处理对话与工作流；辅助模型供助理委派子任务，未选择时不启用。", color = InkSoft, fontSize = 12.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                ToolButton("测试主模型", enabled = settings.primaryModelId.isNotBlank()) { ai.testConnection() }
                                ToolButton("测试辅助模型", enabled = settings.assistantModel != null) { ai.testConnection(assistant = true) }
                            }
                        } }
                        item { Text("Key 在本机 SQLite 中为明文，仅遮盖显示。开启模型同步会上传 Key／环境变量引用；主辅选择仅保存在本机。",
                            color = InkSoft, fontSize = 12.sp) }
                        if (aiState.models.isEmpty()) item { Text("还没有模型配置，请先添加。", color = InkSoft) }
                        items(aiState.models, key = { it.id }) { config -> SettingsCard {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(config.displayName, color = Ink, fontWeight = FontWeight.SemiBold)
                                    Text("${AiController.providerLabel(config.provider)} · ${config.modelName}", color = InkSoft, fontSize = 12.sp)
                                    Text("Key：${ApiKeyEnv.mask(config.apiKey)}", color = InkSoft, fontSize = 11.sp)
                                }
                                if (config.id == settings.primaryModelId) Text("主", color = MaterialTheme.colorScheme.primary)
                                if (config.id == settings.assistantModelId) Text("辅", color = MaterialTheme.colorScheme.primary)
                                ToolButton("编辑") { ai.editModel(config) }
                                ToolButton("删除") { deleting = config }
                            }
                            if (ProviderRegistry.config(config.provider).balancePath != null) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    ToolButton("查询余额", enabled = aiState.balanceLoadingId == null) { ai.queryBalance(config) }
                                    SelectionContainer { Text(aiState.balanceTexts[config.id] ?: "尚未查询", color = InkSoft, fontSize = 12.sp) }
                                }
                            }
                        } }
                    }
                    "changelog" -> {
                        item { Text("内置安卓版本历史 · 离线可用。以下不是桌面端功能完成清单。", color = InkSoft, fontSize = 12.sp) }
                        if (logs.isEmpty()) item { Text("暂无内置更新日志。", color = InkSoft) }
                        items(logs) { entry -> SettingsCard {
                            Text("v${entry.version} · ${entry.date}", color = Ink, fontWeight = FontWeight.SemiBold)
                            entry.sections.forEach { section ->
                                if (section.title.isNotBlank()) Text(section.title, color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                                section.items.forEach { Text("• $it", color = InkSoft, fontSize = 12.sp, lineHeight = 19.sp) }
                            }
                        } }
                    }
                }
            }
        }
    }
    deleting?.let { config -> AlertDialog(onDismissRequest = { deleting = null },
        title = { Text("删除模型配置？") }, text = { Text("将删除「${config.displayName}」，并清除对应主／辅助模型选择。开启模型同步时，删除会传播到其他设备；已经开始的运行保留原配置。") },
        confirmButton = { TextButton(onClick = { ai.deleteModel(config.id); deleting = null }) { Text("删除") } },
        dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } }) }
    if (discard) AlertDialog(onDismissRequest = { discard = false }, title = { Text("放弃尚未保存的模型编辑？") },
        confirmButton = { TextButton(onClick = { ai.cancelModelEdit(); discard = false }) { Text("放弃") } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("继续编辑") } })
}

@Composable
private fun ModelEditor(ai: AiController, draft: ModelConfig, owner: Window) {
    var showKey by remember { mutableStateOf(false) }
    var presetsOpen by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { SettingsCard {
            Text("名称（用于在列表中识别，可留空）", color = InkSoft, fontSize = 12.sp)
            NativeImeTextField(draft.alias, { ai.updateModelDraft(draft.copy(alias = it)) }, ownerWindow = owner, placeholder = "模型名称", height = 42.dp)
            Text("供应商", color = InkSoft, fontSize = 12.sp)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                APIProvider.entries.forEach { provider -> ToolButton(AiController.providerLabel(provider), primary = provider == draft.provider) {
                    val config = ProviderRegistry.config(provider)
                    ai.updateModelDraft(draft.copy(provider = provider, baseUrl = config.defaultBaseUrl,
                        modelName = config.defaultModelId, thinkingLevel = config.defaultThinkingLevel))
                } }
            }
            Text("Base URL", color = InkSoft, fontSize = 12.sp)
            NativeImeTextField(draft.baseUrl, { ai.updateModelDraft(draft.copy(baseUrl = it)) }, ownerWindow = owner, placeholder = "供应商 API 地址", height = 42.dp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("模型名（请求中的 Model ID）", color = InkSoft, fontSize = 12.sp)
                Box {
                    TextButton(onClick = { presetsOpen = true }) { Text("选择预设") }
                    DropdownMenu(presetsOpen, onDismissRequest = { presetsOpen = false }) {
                        val config = ProviderRegistry.config(draft.provider)
                        config.models.forEach { model -> DropdownMenuItem(text = { Text("${model.name} · ${model.id}") }, onClick = {
                            ai.updateModelDraft(draft.copy(modelName = model.id, thinkingLevel = config.defaultThinkingLevelFor(model.id)))
                            presetsOpen = false
                        }) }
                    }
                }
            }
            NativeImeTextField(draft.modelName, { name ->
                val config = ProviderRegistry.config(draft.provider)
                ai.updateModelDraft(draft.copy(modelName = name, thinkingLevel =
                    draft.thinkingLevel.takeIf { it in config.thinkingLevelsFor(name) } ?: config.defaultThinkingLevelFor(name)))
            }, ownerWindow = owner, placeholder = "Model ID", height = 42.dp)
            OutlinedTextField(value = draft.apiKey, onValueChange = { ai.updateModelDraft(draft.copy(apiKey = it)) },
                modifier = Modifier.fillMaxWidth(), label = { Text("API Key 或环境变量引用") }, singleLine = true,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "隐藏" else "显示") } })
            Text("支持 env:NAME 或 \${NAME}。只保存引用，在请求时解析；更改系统环境变量后需重启应用。", color = InkSoft, fontSize = 12.sp)
            Text("思考档位", color = InkSoft, fontSize = 12.sp)
            val levels = ProviderRegistry.config(draft.provider).thinkingLevelsFor(draft.modelName)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                levels.forEach { level -> ToolButton(AiController.thinkingLabel(level), primary = level == draft.thinkingLevel) {
                    ai.updateModelDraft(draft.copy(thinkingLevel = level))
                } }
            }
            if (levels.isEmpty()) Text("该模型不提供思考档位。", color = InkSoft, fontSize = 12.sp)
            ToolButton("测试此配置（不保存）") { ai.testConnection(draft = true) }
        } }
    }
}

@Composable
private fun ModelPicker(label: String, models: List<ModelConfig>, selectedId: String, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) {
            Text("$label：${models.find { it.id == selectedId }?.displayName ?: if (label == "辅助模型") "不使用" else "未选择"}")
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            if (label == "辅助模型") DropdownMenuItem(text = { Text("不使用辅助模型") }, onClick = { onSelect(""); expanded = false })
            models.forEach { config -> DropdownMenuItem(text = { Text(config.displayName) }, onClick = { onSelect(config.id); expanded = false }) }
        }
    }
}

@Composable
private fun ToolButton(text: String, primary: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(10.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, if (primary) Accent else Outline),
        colors = ButtonDefaults.buttonColors(containerColor = if (primary) Accent else CardWhite,
            contentColor = if (primary) androidx.compose.ui.graphics.Color.White else Ink)) {
        Text(text, fontSize = 12.sp)
    }
}

@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(CardWhite, RoundedCornerShape(12.dp))
        .border(1.dp, Outline, RoundedCornerShape(12.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
}

@Composable
private fun Section(title: String) {
    Text(title, Modifier.padding(top = 8.dp, start = 4.dp), color = InkSoft, fontSize = 13.sp, fontWeight = FontWeight.Medium)
}

@Composable
private fun SettingsLink(icon: Mark, label: String, info: String, open: () -> Unit) {
    Surface(onClick = open, shape = RoundedCornerShape(14.dp), border = androidx.compose.foundation.BorderStroke(1.dp, Outline), color = CardWhite) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(15.dp)) {
            Box(Modifier.size(38.dp).background(AccentSoft, RoundedCornerShape(11.dp)), Alignment.Center) { Glyph(icon, Accent, 21) }
            Column(Modifier.weight(1f)) {
                Text(label, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(info, color = InkSoft, fontSize = 13.sp, maxLines = 2)
            }
            Glyph(Mark.Next)
        }
    }
}
