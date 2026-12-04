package com.lingji.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.desktop.data.agent.DesktopAgentExtras
import com.lingji.desktop.data.repository.AgentMemory
import com.lingji.desktop.data.repository.McpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.awt.Window
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val extrasCategories = linkedMapOf("profile" to "用户档案", "preference" to "偏好", "event" to "重要事件", "fact" to "其他事实")

/** P0 本地记忆与 MCP 入口，导航/生命周期由调用方接线。 */
@Composable
fun AgentExtrasScreen(
    extras: DesktopAgentExtras,
    ownerWindow: Window,
    initialTab: String = "memory",
    onBack: () -> Unit,
) {
    val memories by extras.memories.collectAsState()
    val servers by extras.servers.collectAsState()
    val states by extras.states.collectAsState()
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var tab by remember(extras, initialTab) { mutableStateOf(if (initialTab == "mcp") "mcp" else "memory") }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("") }
    var editingMemory by remember { mutableStateOf<AgentMemory?>(null) }
    var editingServer by remember { mutableStateOf<McpServer?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var draftContent by remember { mutableStateOf("") }
    var draftCategory by remember { mutableStateOf("fact") }
    var draftName by remember { mutableStateOf("") }
    var draftUrl by remember { mutableStateOf("") }
    var draftToken by remember { mutableStateOf("") }
    var draftEnabled by remember { mutableStateOf(true) }
    var deletingMemory by remember { mutableStateOf<AgentMemory?>(null) }
    var deletingServer by remember { mutableStateOf<McpServer?>(null) }

    fun cancelEditor() {
        showEditor = false; editingMemory = null; editingServer = null
        draftContent = ""; draftName = ""; draftUrl = ""; draftToken = ""
    }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true; error = null; notice = null
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "操作失败，请重试" }
            finally { busy = false }
        }
    }
    fun connect(id: String) {
        scope.launch {
            try { extras.connect(id) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "连接失败" }
        }
    }
    LaunchedEffect(showEditor, tab) {
        if (showEditor || listState.firstVisibleItemIndex > 0) listState.scrollToItem(0)
    }
    LaunchedEffect(extras) {
        try { extras.refreshEnabled() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "加载失败" }
    }

    Column(Modifier.fillMaxSize().background(Paper).padding(horizontal = 28.dp, vertical = 22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ToolButton("返回", enabled = !busy, onClick = onBack)
            Text("记忆与工具", fontSize = 22.sp, fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, color = Ink)
            Spacer(Modifier.weight(1f))
            ToolButton("新增", primary = true, enabled = !busy && !showEditor) {
                editingMemory = null; editingServer = null
                draftContent = ""; draftCategory = category.ifEmpty { "fact" }
                draftName = ""; draftUrl = ""; draftToken = ""; draftEnabled = true
                showEditor = true; error = null; notice = null
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ToolButton("长期记忆 · ${memories.size}", primary = tab == "memory", enabled = !busy && !showEditor) { tab = "memory" }
            ToolButton("MCP 服务器 · ${servers.size}", primary = tab == "mcp", enabled = !busy && !showEditor) { tab = "mcp" }
        }
        Text(if (tab == "memory") "仅保存在本机。档案随对话注入，其他记忆按需检索；不参与同步。"
            else "Streamable HTTP · 连接仅完成握手和工具发现，不代表工具测试成功。仅添加可信服务器。",
            color = InkSoft, fontSize = 12.sp)
        error?.let { message ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                SelectionContainer(Modifier.weight(1f)) { Text(message, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                TextButton(onClick = { error = null }) { Text("关闭") }
            }
        }
        notice?.let { Text(it, color = InkSoft, fontSize = 12.sp) }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (showEditor) item(key = "editor") {
                ExtrasCard {
                    Text(if (tab == "memory") { if (editingMemory == null) "新增记忆" else "编辑记忆" }
                        else { if (editingServer == null) "添加 MCP 服务器" else "编辑 MCP 服务器" }, color = Ink, fontWeight = FontWeight.SemiBold)
                    if (tab == "memory") {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            extrasCategories.forEach { (key, label) -> ToolButton(label, draftCategory == key, !busy) { draftCategory = key } }
                        }
                        NativeImeTextField(draftContent, { draftContent = it }, ownerWindow = ownerWindow,
                            singleLine = false, placeholder = "一条稳定的用户信息", height = 104.dp)
                        Text("档案上限 20 条；偏好/事件/事实上限 30/30/50 条，满时自动淘汰最旧条目。", fontSize = 11.sp, color = InkSoft)
                    } else {
                        Text("名称", color = InkSoft, fontSize = 12.sp)
                        NativeImeTextField(draftName, { draftName = it }, ownerWindow = ownerWindow, placeholder = "服务器名称", height = 42.dp)
                        Text("HTTP(S) 地址", color = InkSoft, fontSize = 12.sp)
                        NativeImeTextField(draftUrl, { draftUrl = it }, ownerWindow = ownerWindow, placeholder = "https://example.com/mcp", height = 42.dp)
                        // 原生 IME helper 暂不支持密码输入，不能把 Token 交给明文镜像/原生窗口。
                        OutlinedTextField(value = draftToken, onValueChange = { draftToken = it }, enabled = !busy,
                            label = { Text("Bearer Token（可选）") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                        Text("Token 仅遮盖显示，仍以明文保存在本机 SQLite；建议使用 HTTPS。留空可清除 Token。", fontSize = 11.sp, color = InkSoft)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = draftEnabled, onCheckedChange = { draftEnabled = it }, enabled = !busy)
                            Text("启用并在保存后连接", color = Ink, fontSize = 12.sp)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ToolButton(if (busy) "保存中…" else "保存", primary = true,
                            enabled = !busy && if (tab == "memory") draftContent.isNotBlank() else draftName.isNotBlank() && draftUrl.isNotBlank()) {
                            val memoryId = editingMemory?.id
                            val serverId = editingServer?.id
                            val content = draftContent; val cat = draftCategory
                            val name = draftName; val url = draftUrl; val token = draftToken; val enabled = draftEnabled
                            action {
                                if (tab == "memory") {
                                    val result = extras.saveMemory(memoryId, content, cat)
                                    notice = when {
                                        result.duplicate -> "相同内容已存在，未重复添加"
                                        result.evicted > 0 -> "已保存，自动淘汰 ${result.evicted} 条最旧记忆"
                                        else -> "记忆已保存"
                                    }
                                    cancelEditor()
                                } else {
                                    val saved = extras.saveServer(serverId, name, url, token, enabled)
                                    cancelEditor()
                                    notice = "服务器配置已保存"
                                    if (saved.enabled) connect(saved.id)
                                }
                            }
                        }
                        ToolButton("取消", enabled = !busy) { cancelEditor() }
                    }
                }
            }
            if (tab == "memory") {
                item(key = "filters") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NativeImeTextField(query, { query = it }, ownerWindow = ownerWindow, placeholder = "搜索记忆内容", height = 42.dp)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ToolButton("全部", category.isEmpty()) { category = "" }
                            extrasCategories.forEach { (key, label) -> ToolButton(label, category == key) { category = key } }
                        }
                    }
                }
                val filtered = memories.filter { (category.isEmpty() || it.category == category) && it.content.contains(query.trim(), ignoreCase = true) }.sortedByDescending { it.updatedAt }
                if (filtered.isEmpty()) item { Text("没有符合条件的记忆。", color = InkSoft, modifier = Modifier.padding(vertical = 20.dp)) }
                items(filtered, key = { it.id }) { memory ->
                    ExtrasCard {
                        Text("${extrasCategories[memory.category] ?: memory.category} · ${extrasTime(memory.updatedAt)}", color = InkSoft, fontSize = 11.sp)
                        SelectionContainer { Text(memory.content, color = Ink, fontSize = 14.sp) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ToolButton("编辑", enabled = !busy && !showEditor) {
                                editingMemory = memory; draftContent = memory.content; draftCategory = memory.category; showEditor = true
                            }
                            ToolButton("删除", enabled = !busy && !showEditor) { deletingMemory = memory }
                        }
                    }
                }
            } else {
                if (servers.isEmpty()) item { Text("尚未添加 MCP 服务器。", color = InkSoft, modifier = Modifier.padding(vertical = 20.dp)) }
                items(servers, key = { it.id }) { server ->
                    val state = states[server.id]
                    ExtrasCard {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(server.name, color = Ink, fontWeight = FontWeight.SemiBold)
                                Text(displayMcpUrl(server.url), color = InkSoft, fontSize = 12.sp)
                                Text(if (server.token.isEmpty()) "未设置 Token" else "Token：••••••••", color = InkSoft, fontSize = 11.sp)
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(if (server.enabled) "已启用" else "已停用", fontSize = 11.sp, color = InkSoft)
                                Switch(server.enabled, { enabled -> action { extras.setServerEnabled(server.id, enabled) } }, enabled = !busy && !showEditor)
                            }
                        }
                        Text(when {
                            !server.enabled -> "已停用"
                            state?.status == "connecting" -> "连接中：握手并获取工具列表…"
                            state?.status == "connected" -> "已连接 · ${state.toolCount} 个工具（未执行工具测试）"
                            state?.status == "error" -> "连接/调用失败：${state.message}"
                            else -> state?.message?.ifBlank { "尚未连接" } ?: "尚未连接"
                        }, color = if (state?.status == "error") MaterialTheme.colorScheme.error else InkSoft, fontSize = 12.sp)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (state?.status == "connecting") {
                                ToolButton("取消连接") { extras.disconnect(server.id) }
                            } else {
                                ToolButton(if (state?.status == "connected") "重新连接" else "连接", enabled = server.enabled && !busy && !showEditor) { connect(server.id) }
                            }
                            ToolButton("编辑", enabled = !busy && !showEditor) {
                                editingServer = server; draftName = server.name; draftUrl = server.url
                                draftToken = server.token; draftEnabled = server.enabled; showEditor = true
                            }
                            ToolButton("删除", enabled = !busy && !showEditor) { deletingServer = server }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(12.dp)) }
        }
    }

    if (deletingMemory != null || deletingServer != null) {
        AlertDialog(onDismissRequest = { if (!busy) { deletingMemory = null; deletingServer = null } },
            title = { Text("确认删除") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(deletingMemory?.let { "删除这条记忆？\n${it.content}" } ?: "删除服务器「${deletingServer?.name}」及其本地 Token？")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    val memory = deletingMemory; val server = deletingServer
                    action {
                        if (memory != null) extras.deleteMemory(memory.id)
                        if (server != null) extras.deleteServer(server.id)
                        deletingMemory = null; deletingServer = null
                        notice = "已删除"
                    }
                }) { Text("删除") }
            }, dismissButton = {
                TextButton(enabled = !busy, onClick = { deletingMemory = null; deletingServer = null }) { Text("取消") }
            })
    }
}

@Composable
private fun ExtrasCard(content: @Composable () -> Unit) {
    Surface(color = CardWhite, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, Outline), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

@Composable
private fun ToolButton(text: String, primary: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (primary) Ink else Outline),
        colors = ButtonDefaults.buttonColors(containerColor = if (primary) Ink else CardWhite, contentColor = if (primary) Color.White else Ink)) {
        Text(text, fontSize = 12.sp)
    }
}

private fun extrasTime(time: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(time))
private fun displayMcpUrl(url: String): String = try {
    val uri = URI(url)
    URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toString() + if (uri.rawQuery != null) "?…" else ""
} catch (_: Exception) { "MCP 地址" }
