package com.lingji.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.core.model.APIProvider
import com.lingji.desktop.markdown.MarkdownView
import java.awt.Window

/** M3 模型配置页：供应商 / Base URL / API Key / 模型名 / 思考档位 + 连接测试。 */
@Composable
fun SettingsScreen(
    ai: AiController,
    aiState: AiController.UiState,
    ownerWindow: Window,
    onClose: () -> Unit,
) {
    val settings = aiState.settings
    Column(Modifier.fillMaxSize().background(Paper).padding(horizontal = 28.dp, vertical = 22.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "← 返回",
                fontSize = 13.sp,
                color = InkSoft,
                modifier = Modifier.clickable { onClose() }.padding(4.dp),
            )
            Spacer(Modifier.width(14.dp))
            Text("模型设置", fontSize = 22.sp, fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold, color = Ink)
            Spacer(Modifier.weight(1f))
            Text("保存到本地 SQLite · 不经过任何服务端", fontSize = 11.sp, color = InkSoft)
            Spacer(Modifier.width(12.dp))
            AiButton("保存", primary = true) { ai.saveSettings() }
        }

        Spacer(Modifier.height(16.dp))
        Text("供应商", fontSize = 12.sp, color = InkSoft)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            APIProvider.entries.forEach { provider ->
                AiChip(
                    text = AiController.providerLabel(provider),
                    selected = settings.provider == provider,
                ) { ai.setProvider(provider) }
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(1f)) {
                FieldLabel("Base URL")
                NativeImeTextField(
                    value = settings.baseUrl,
                    onValueChange = ai::setBaseUrl,
                    ownerWindow = ownerWindow,
                    singleLine = true,
                    placeholder = "https://api.openai.com/v1",
                    height = 42.dp,
                )
            }
            Column(Modifier.weight(1f)) {
                FieldLabel("模型名（Model ID）")
                NativeImeTextField(
                    value = settings.modelName,
                    onValueChange = ai::setModelName,
                    ownerWindow = ownerWindow,
                    singleLine = true,
                    placeholder = "gpt-6-astra",
                    height = 42.dp,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        FieldLabel("API Key")
        NativeImeTextField(
            value = settings.apiKey,
            onValueChange = ai::setApiKey,
            ownerWindow = ownerWindow,
            singleLine = true,
            placeholder = "sk-…、env:NAME 或 \${NAME}",
            height = 42.dp,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "可填字面 Key，也可填环境变量引用：env:NAME 或 \${NAME}（不区分大小写，请求时解析，修改后重启应用生效）。",
            fontSize = 11.sp,
            lineHeight = 16.sp,
            color = InkSoft,
        )

        Spacer(Modifier.height(12.dp))
        FieldLabel("思考档位")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val levels = ai.thinkingLevels()
            levels.forEach { level ->
                AiChip(
                    text = AiController.thinkingLabel(level),
                    selected = settings.thinkingLevel == level,
                ) { ai.setThinkingLevel(level) }
            }
        }

        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            AiButton("测试连接", primary = false) { ai.testConnection() }
            Spacer(Modifier.width(10.dp))
            if (aiState.testing) Text("请求中…", fontSize = 12.sp, color = InkSoft)
            if (aiState.savedAt > 0) {
                Text(
                    "已保存 ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(aiState.savedAt))}",
                    fontSize = 11.sp,
                    color = InkSoft,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier.fillMaxWidth().heightIn(min = 52.dp, max = 150.dp)
                .clip(RoundedCornerShape(10.dp)).background(CardWhite)
                .border(1.dp, Outline, RoundedCornerShape(10.dp))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            SelectionContainer {
                Text(
                    aiState.testResult ?: "测试连接会发送 PING，要求模型回复 OK（完整结果显示在这里）。",
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = if (aiState.testResult?.startsWith("失败") == true) Color(0xFFB91C1C) else Ink,
                )
            }
        }
        Spacer(Modifier.weight(1f))
        Text(
            "提示：桌面端与 Android 共用 core 的 LLMService，端点规则为 /vN → /chat/completions。" +
                " API Key 仅保存在本机数据库。",
            fontSize = 11.sp,
            color = InkSoft,
        )
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, fontSize = 12.sp, color = InkSoft)
    Spacer(Modifier.height(6.dp))
}

/** M3 对话面板：基于当前页内容问答，完整展示 reasoning 与流式回答。 */
@Composable
fun AiChatPanel(
    ai: AiController,
    aiState: AiController.UiState,
    ownerWindow: Window,
    noteContent: String,
    noteTitle: String,
    modifier: Modifier,
    onClose: () -> Unit,
) {
    var question by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(aiState.turns.size, aiState.running) {
        if (aiState.turns.isNotEmpty()) {
            runCatching { listState.animateScrollToItem(aiState.turns.lastIndex) }
        }
    }

    fun submit() {
        val text = question.trim()
        if (text.isEmpty()) return
        ai.ask(noteContent, noteTitle, text)
        question = ""
    }

    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("AI 对话", fontSize = 16.sp, fontFamily = FontFamily.Serif, color = Ink)
            Spacer(Modifier.width(10.dp))
            Text("基于当前页内容 · ${aiState.settings.modelName.ifBlank { "未设置模型" }}", fontSize = 11.sp, color = InkSoft)
            Spacer(Modifier.weight(1f))
            AiChip("关闭") { onClose() }
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (aiState.turns.isEmpty()) {
                item {
                    Text(
                        "在下方输入问题，将连同本页正文一起发送给模型。回答与思考过程会完整显示。",
                        fontSize = 12.sp,
                        color = InkSoft,
                    )
                }
            }
            items(aiState.turns) { turn ->
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Text(
                            turn.question,
                            fontSize = 13.sp,
                            color = Color.White,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(Ink)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                    if (turn.reasoning.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        ReasoningBox(turn.reasoning, maxHeight = 130.dp)
                    }
                    if (turn.answer.isNotBlank() || aiState.running) {
                        Spacer(Modifier.height(6.dp))
                        Box(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(CardWhite)
                                .border(1.dp, Outline, RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                        ) {
                            SelectionContainer {
                                Text(
                                    turn.answer.ifBlank { "…" },
                                    fontSize = 13.sp,
                                    lineHeight = 21.sp,
                                    color = Ink,
                                )
                            }
                        }
                    }
                }
            }
        }
        aiState.error?.let { message ->
            Spacer(Modifier.height(6.dp))
            Text(message, fontSize = 12.sp, color = Color(0xFFB91C1C))
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            NativeImeTextField(
                value = question,
                onValueChange = { question = it },
                ownerWindow = ownerWindow,
                singleLine = true,
                placeholder = "问点什么，Enter 发送",
                height = 44.dp,
                modifier = Modifier.weight(1f),
                onSubmit = { submit() },
            )
            Spacer(Modifier.width(10.dp))
            AiButton(if (aiState.running) "生成中…" else "发送", primary = true) { submit() }
        }
    }
}

/** M3 整理面板：流式生成整理后的 Markdown，可应用到当前页。 */
@Composable
fun AiOrganizePanel(
    ai: AiController,
    aiState: AiController.UiState,
    noteTitle: String,
    modifier: Modifier,
    onStart: () -> Unit,
    onApply: () -> Unit,
    onClose: () -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("AI 整理", fontSize = 16.sp, fontFamily = FontFamily.Serif, color = Ink)
            Spacer(Modifier.width(10.dp))
            Text("保留信息 · 重排结构 · 输出 Markdown", fontSize = 11.sp, color = InkSoft)
            Spacer(Modifier.weight(1f))
            if (!aiState.running && aiState.streamOutput.isNotBlank()) {
                AiButton("应用到当前页", primary = true) { onApply() }
                Spacer(Modifier.width(8.dp))
            }
            AiChip("关闭") { onClose() }
        }
        Spacer(Modifier.height(8.dp))
        if (aiState.streamReasoning.isNotBlank()) {
            ReasoningBox(aiState.streamReasoning, maxHeight = 110.dp)
            Spacer(Modifier.height(8.dp))
        }
        Box(
            Modifier.weight(1f).fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(CardWhite)
                .border(1.dp, Outline, RoundedCornerShape(12.dp))
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            when {
                aiState.streamOutput.isBlank() && aiState.running ->
                    Text("正在整理「$noteTitle」…", fontSize = 12.5.sp, color = InkSoft)
                aiState.streamOutput.isBlank() ->
                    Text(
                        "点击下方「开始整理」，模型会基于当前页内容输出整理后的 Markdown；结果可覆盖当前页。",
                        fontSize = 12.5.sp,
                        color = InkSoft,
                    )
                aiState.running -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Text(aiState.streamOutput, fontSize = 13.sp, lineHeight = 21.sp, color = Ink)
                }
                else -> MarkdownView(aiState.streamOutput, Modifier.fillMaxSize())
            }
        }
        aiState.error?.let { message ->
            Spacer(Modifier.height(6.dp))
            Text(message, fontSize = 12.sp, color = Color(0xFFB91C1C))
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            AiButton(if (aiState.running) "生成中…" else "开始整理", primary = true) { onStart() }
            Spacer(Modifier.width(10.dp))
            Text("应用后会替换当前页内容，可在「编辑」中继续修改。", fontSize = 11.sp, color = InkSoft)
        }
    }
}

@Composable
private fun ReasoningBox(reasoning: String, maxHeight: androidx.compose.ui.unit.Dp) {
    Column(
        Modifier.fillMaxWidth().heightIn(max = maxHeight)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFFF7F4EE))
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        Text("思考过程（完整）", fontSize = 10.5.sp, color = Accent, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        SelectionContainer {
            Text(reasoning, fontSize = 11.sp, lineHeight = 17.sp, color = InkSoft, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun AiButton(text: String, primary: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .clip(shape)
            .background(if (primary) Ink else CardWhite)
            .border(1.dp, if (primary) Ink else Outline, shape)
            .clickable { onClick() }
            .padding(horizontal = 13.dp, vertical = 8.dp),
    ) {
        Text(text, fontSize = 12.sp, color = if (primary) Color.White else Ink)
    }
}

@Composable
private fun AiChip(text: String, selected: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(9.dp)
    Box(
        Modifier
            .clip(shape)
            .background(if (selected) Ink else CardWhite)
            .border(1.dp, if (selected) Ink else Outline, shape)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(text, fontSize = 12.sp, color = if (selected) Color.White else Ink)
    }
}
