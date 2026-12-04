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

/** M4 云同步页：服务器 / 令牌 / 三类开关 / 手动同步与合并恢复 / 游标状态。 */
@Composable
fun SyncScreen(
    sync: SyncController,
    syncState: SyncController.UiState,
    ownerWindow: Window,
    onClose: () -> Unit,
) {
    val config = syncState.config
    var confirmModels by remember { mutableStateOf(false) }
    if (confirmModels) AlertDialog(onDismissRequest = { confirmModels = false },
        title = { Text("开启模型配置同步？") },
        text = { Text("会把全部模型配置及 API Key／环境变量名传给已配置的同步服务器和其他设备。环境变量的值不会上传，其他设备需自行设置该变量。请只使用可信的同步服务器。") },
        confirmButton = { TextButton(onClick = { sync.setModels(true); confirmModels = false }) { Text("开启") } },
        dismissButton = { TextButton(onClick = { confirmModels = false }) { Text("取消") } })
    Column(
        Modifier.fillMaxSize().background(Paper).padding(horizontal = 28.dp, vertical = 22.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "← 返回",
                fontSize = 13.sp,
                color = InkSoft,
                modifier = Modifier.clickable { onClose() }.padding(4.dp),
            )
            Spacer(Modifier.width(14.dp))
            Text("云同步", fontSize = 22.sp, fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold, color = Ink)
            Spacer(Modifier.weight(1f))
            Text("设备 ${syncState.deviceId}", fontSize = 11.sp, color = InkSoft)
        }

        Spacer(Modifier.height(16.dp))
        if (syncState.serverStatus != null) {
            Text(
                syncState.serverStatus,
                fontSize = 12.sp,
                color = if (syncState.serverStatus.contains("失败")) Color(0xFFB45309) else Color(0xFF047857),
            )
            Spacer(Modifier.height(12.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(1f)) {
                SyncFieldLabel("服务器地址（内嵌 v6 服务默认 127.0.0.1，可改为外部服务）")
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
                SyncFieldLabel("访问令牌（可留空）")
                OutlinedTextField(value = config.token, onValueChange = sync::setToken,
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    enabled = !syncState.syncing, modifier = Modifier.fillMaxWidth())
            }
        }

        Spacer(Modifier.height(14.dp))
        SyncFieldLabel("同步内容")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SyncChip("笔记数据", config.syncNotes) { sync.setNotes(!config.syncNotes) }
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
            SyncButton("从云端合并恢复") { if (!syncState.syncing) sync.restoreMerge() }
            Spacer(Modifier.weight(1f))
            Text(
                "lastRev ${syncState.lastRev} · " +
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
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(PaperDeep)
                .padding(14.dp)
        ) {
            Text("合并策略", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Ink)
            Spacer(Modifier.height(6.dp))
            Text(
                "Last-Write-Wins：同一条记录按 updatedAt 比较，较新者胜出；" +
                    "删除墓碑的 deletedAt ≥ 记录 updatedAt 时删除胜出。\n" +
                    "工作流图片走 v6 分片通道（4 MB/片，整张 sha256 校验）；" +
                    "同步前先比对服务端协议版本，低于本端（v6）时拒绝上传任何数据。",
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
private fun SyncChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val background = if (selected) Ink else CardWhite
    val foreground = if (selected) Color.White else Ink
    Row(
        Modifier.clip(RoundedCornerShape(8.dp)).background(background)
            .border(1.dp, if (selected) Ink else Outline, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text("$text ${if (selected) "开启" else "关闭"}", fontSize = 12.5.sp, color = foreground)
    }
}

@Composable
private fun SyncButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(8.dp))
            .background(if (primary) Ink else CardWhite)
            .border(1.dp, if (primary) Ink else Outline, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text(text, fontSize = 12.5.sp, color = if (primary) Color.White else Ink)
    }
}
