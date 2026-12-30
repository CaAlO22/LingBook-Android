package com.lingji.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.awt.Window
import java.text.SimpleDateFormat
import java.util.Date

/** M4 云同步页：客户端服务器 / 令牌 / 三类开关 / 手动同步与合并恢复 / 游标状态，以及本机内嵌服务的设置。 */
@Composable
fun SyncScreen(
    sync: SyncController,
    server: EmbeddedServerController,
    syncState: SyncController.UiState,
    ownerWindow: Window,
    onClose: () -> Unit,
) {
    val config = syncState.config
    val serverState by server.state.collectAsState()
    var confirmRestore by remember { mutableStateOf(false) }
    if (confirmRestore) Confirm("从云端合并恢复？", "云端更新的内容和删除记录将应用到本机。", "合并恢复", { confirmRestore = false }, sync::restoreMerge)
    var confirmModels by remember { mutableStateOf(false) }
    if (confirmModels) AlertDialog(onDismissRequest = { confirmModels = false },
        title = { Text("开启模型配置同步？") },
        text = { Text("会把全部模型配置及 API Key／环境变量名传给已配置的同步服务器和其他设备。环境变量的值不会上传，其他设备需自行设置该变量。请只使用可信的同步服务器。") },
        confirmButton = { TextButton(onClick = { sync.setModels(true); confirmModels = false }) { Text("开启") } },
        dismissButton = { TextButton(onClick = { confirmModels = false }) { Text("取消") } })
    Column(
        Modifier.fillMaxSize().background(Paper).wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = 980.dp).fillMaxWidth().padding(28.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            DeskButton("返回", Mark.Back, onClick = onClose)
            Spacer(Modifier.width(14.dp))
            Text("云同步", fontSize = 22.sp, fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold, color = Ink)
            Spacer(Modifier.weight(1f))
            Text("设备 ${syncState.deviceId}", fontSize = 11.sp, color = InkSoft)
        }

        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(1f)) {
                SyncFieldLabel("服务器地址")
                NativeImeTextField(
                    value = config.host,
                    onValueChange = sync::setHost,
                    ownerWindow = ownerWindow,
                    singleLine = true,
                    placeholder = "127.0.0.1",
                    height = 42.dp,
                )
            }
            Column(Modifier.width(120.dp)) {
                SyncFieldLabel("端口")
                NativeImeTextField(
                    value = config.port.toString(),
                    onValueChange = sync::setPort,
                    ownerWindow = ownerWindow,
                    singleLine = true,
                    placeholder = "8765",
                    height = 42.dp,
                )
            }
            Column(Modifier.weight(1f)) {
                SyncFieldLabel("访问令牌（可选）")
                OutlinedTextField(value = config.token, onValueChange = sync::setToken,
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    enabled = !syncState.syncing, modifier = Modifier.fillMaxWidth())
            }
        }

        Spacer(Modifier.height(14.dp))
        SyncFieldLabel("同步内容")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SyncChip("笔记与助理记忆", config.syncNotes) { sync.setNotes(!config.syncNotes) }
            SyncChip("工作流", config.syncWorkflows) { sync.setWorkflows(!config.syncWorkflows) }
            SyncChip("对话", config.syncChat) { sync.setChat(!config.syncChat) }
            SyncChip("模型配置", config.syncModels) {
                if (!syncState.syncing) { if (config.syncModels) sync.setModels(false) else confirmModels = true }
            }
        }

        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            SyncButton(if (syncState.syncing) "同步中 …" else "立即同步", primary = true) {
                if (!syncState.syncing) sync.syncNow()
            }
            SyncButton("从云端合并恢复") { if (!syncState.syncing) confirmRestore = true }
            Spacer(Modifier.weight(1f))
            Text(
                "同步版本 ${syncState.lastRev} · " +
                    if (syncState.lastSyncAt > 0) {
                        "上次同步 " + SimpleDateFormat("MM-dd HH:mm:ss").format(Date(syncState.lastSyncAt))
                    } else {
                        "尚未同步"
                    },
                fontSize = 11.sp,
                color = InkSoft,
            )
        }

        Spacer(Modifier.height(12.dp))
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(CardWhite)
                .border(1.dp, Outline, RoundedCornerShape(10.dp))
                .padding(14.dp)
        ) {
            Text("主动任务", fontSize = 12.sp, color = InkSoft)
            Spacer(Modifier.height(6.dp))
            val contentSync = config.syncNotes || config.syncChat || config.syncWorkflows
            val agent = syncState.agent
            if (!contentSync) {
                Text("未开启笔记、对话或工作流同步，手机各自在单机模式整理记忆。", fontSize = 12.sp, color = InkSoft)
            } else if (agent == null) {
                Text("尚未获取执行设备；完成一次同步后显示当前由哪台设备负责自动整理。", fontSize = 12.sp, color = InkSoft)
            } else {
                val owner = listOf(agent.label, agent.owner.take(6)).filter { it.isNotBlank() }.joinToString(" ")
                val minutes = ((agent.remainingMs + 59_999) / 60_000).coerceAtLeast(1)
                Text(
                    when {
                        agent.owner.isBlank() -> "当前没有设备持有主动执行权；设备下次同步时会重新确认。"
                        agent.remainingMs > 0 -> "当前由 $owner 执行，租约剩余约 $minutes 分钟。"
                        else -> "上次同步时执行设备为 $owner，租约已到期，等待下次同步确认。"
                    },
                    fontSize = 12.sp,
                    color = Ink,
                )
                if (agent.preferred.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text("已设置优先设备：${agent.preferred.take(6)}（设备 ID 片段）", fontSize = 12.sp, color = InkSoft)
                }
            }
            if (contentSync) {
                Spacer(Modifier.height(4.dp))
                Text("桌面端只同步结果，不会自动整理记忆或主动发言。", fontSize = 12.sp, color = InkSoft)
            }
            Spacer(Modifier.height(10.dp))
            Text("同步结果", fontSize = 12.sp, color = InkSoft)
            Spacer(Modifier.height(6.dp))
            val result = syncState.result ?: "尚未执行同步。"
            Text(
                result,
                fontSize = 13.sp,
                color = if (result.startsWith("同步失败") || result.startsWith("服务端协议")) Color(0xFFB91C1C) else Ink,
            )
        }

        Spacer(Modifier.height(16.dp))
        ServerPanel(sync, server, serverState, ownerWindow)
        Spacer(Modifier.height(16.dp))
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(PaperDeep)
                .padding(14.dp)
        ) {
            Text("合并策略", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Ink)
            Spacer(Modifier.height(6.dp))
            Text(
                "同一条记录在多台设备上修改时，保留最后一次修改。合并恢复会保留本地新增的笔记，也会应用云端较新的删除记录。\n" +
                    "127.0.0.1 只能在本机访问。需要跨设备同步时，请填写各设备均能访问的同步服务地址。",
                fontSize = 12.sp,
                color = InkSoft,
                lineHeight = 19.sp,
            )
        }
    }
}

@Composable
private fun SyncFieldLabel(text: String) {
    Text(text, fontSize = 12.sp, color = InkSoft)
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun SyncChip(text: String, selected: Boolean, value: String = if (selected) "开启" else "关闭",
                     onClick: () -> Unit) {
    val background = if (selected) Accent else CardWhite
    val foreground = if (selected) Color.White else Ink
    Row(
        Modifier.clip(RoundedCornerShape(8.dp)).background(background)
            .border(1.dp, if (selected) Accent else Outline, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text("$text $value", fontSize = 12.5.sp, color = foreground)
    }
}

/** 信息岛：本机内嵌同步服务——监听范围、端口、令牌与启停；应用后立即重启服务。 */
@Composable
private fun ServerPanel(sync: SyncController, server: EmbeddedServerController,
                        state: EmbeddedServerController.UiState, ownerWindow: Window) {
    var draft by remember(state.config) { mutableStateOf(state.config) }
    val dirty = draft != state.config
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(CardWhite)
            .border(1.dp, Outline, RoundedCornerShape(10.dp))
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("本机同步服务", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Ink)
            Spacer(Modifier.weight(1f))
            SyncChip("服务", state.config.enabled) { server.setEnabled(!state.config.enabled) }
        }
        Spacer(Modifier.height(8.dp))
        Text(state.message, fontSize = 12.sp, color = if (state.running) Color(0xFF047857) else Color(0xFFB45309))
        if (state.addresses.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text("局域网设备请填写下面任一地址：", fontSize = 12.sp, color = InkSoft)
            state.addresses.forEach { address -> Text(address, fontSize = 12.sp, color = Ink) }
        }
        Spacer(Modifier.height(12.dp))
        SyncFieldLabel("监听范围")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SyncChip("仅本机", !draft.lan, value = "127.0.0.1") { draft = draft.copy(lan = false) }
            SyncChip("局域网", draft.lan, value = "0.0.0.0") { draft = draft.copy(lan = true) }
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.width(120.dp)) {
                SyncFieldLabel("服务端口")
                NativeImeTextField(
                    value = draft.port.toString(),
                    onValueChange = { raw ->
                        raw.filter(Char::isDigit).take(5).toIntOrNull()?.takeIf { it in 1..65535 }
                            ?.let { draft = draft.copy(port = it) }
                    },
                    ownerWindow = ownerWindow,
                    singleLine = true,
                    placeholder = "8765",
                    height = 42.dp,
                )
            }
            Column(Modifier.weight(1f)) {
                SyncFieldLabel("访问令牌（可选）")
                OutlinedTextField(value = draft.token, onValueChange = { draft = draft.copy(token = it) },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth())
            }
        }
        Spacer(Modifier.height(8.dp))
        if (draft.lan && draft.token.isBlank()) {
            Text("未设置访问令牌：局域网内任何设备都能读写并清空同步库，建议先填令牌再开启。",
                fontSize = 12.sp, color = Color(0xFFB45309))
        }
        if (draft.lan) {
            Text("首次监听 0.0.0.0 时 Windows 会弹出防火墙提示，请允许专用网络访问，否则局域网设备连不上。",
                fontSize = 12.sp, color = InkSoft)
        }
        Spacer(Modifier.height(10.dp))
        SyncButton(if (dirty) "应用并重启服务" else "重启服务", primary = dirty) {
            server.apply(draft)
            // 客户端仍指向本机服务时，端口与令牌会被一并对齐，这里刷新客户端配置显示
            sync.reload()
        }
    }
}

@Composable
private fun SyncButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(8.dp))
            .background(if (primary) Accent else CardWhite)
            .border(1.dp, if (primary) Accent else Outline, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text(text, fontSize = 12.5.sp, color = if (primary) Color.White else Ink)
    }
}
