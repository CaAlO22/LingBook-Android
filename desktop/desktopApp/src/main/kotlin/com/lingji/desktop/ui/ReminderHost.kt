package com.lingji.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.awt.Frame
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.Window
import javax.imageio.ImageIO

@Composable
internal fun BoxScope.ReminderHost(store: LibraryStore, window: Window, syncing: Boolean) {
    val syncInProgress by rememberUpdatedState(syncing)
    var alerts by remember { mutableStateOf(emptyList<TodoAlert>()) }
    var tray by remember { mutableStateOf<TrayIcon?>(null) }
    fun foreground() {
        if (window is Frame) window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
        window.toFront()
        window.requestFocus()
    }
    DisposableEffect(window) {
        val icon = runCatching {
            if (!SystemTray.isSupported()) return@runCatching null
            val image = ImageIO.read(checkNotNull(LibraryStore::class.java.getResource("/lingji.png")))
            TrayIcon(image, "灵记 · 打开窗口").apply {
                isImageAutoSize = true
                addActionListener { foreground() }
                SystemTray.getSystemTray().add(this)
            }
        }.getOrNull()
        tray = icon
        onDispose { icon?.let { SystemTray.getSystemTray().remove(it) } }
    }
    LaunchedEffect(store) {
        var since = System.currentTimeMillis()
        while (true) {
            if (!store.state.value.loading && !store.state.value.busy && !syncInProgress) {
                val now = System.currentTimeMillis()
                try {
                    val due = store.checkTimers(since, now)
                    since = now
                    if (due.isNotEmpty()) {
                        alerts = alerts + due
                        val title = if (due.size == 1) due.first().title else "灵记 · ${due.size} 条待办提醒"
                        tray?.displayMessage(title.take(55), due.joinToString("\n") { it.message }.take(200), TrayIcon.MessageType.INFO)
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { store.toast("检查待办提醒失败：" + e.message); delay(30_000) }
            }
            delay(5_000)
        }
    }
    alerts.firstOrNull()?.let { alert ->
        Surface(Modifier.align(Alignment.BottomEnd).padding(20.dp).width(340.dp), color = CardWhite,
            shape = RoundedCornerShape(16.dp), shadowElevation = 10.dp) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Glyph(Mark.Bell, Accent)
                    Text(alert.title, Modifier.weight(1f).padding(horizontal = 9.dp), color = Ink,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    DeskButton("", Mark.Close, title = "关闭提醒") { alerts = alerts.drop(1) }
                }
                Text(alert.message, color = Ink, fontSize = 14.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (alerts.size > 1) DeskButton("全部关闭（${alerts.size}）") { alerts = emptyList() }
                    Spacer(Modifier.weight(1f))
                    DeskButton("知道了", selected = true) { alerts = alerts.drop(1) }
                }
            }
        }
    }
}
