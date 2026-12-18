package com.lingji.desktop.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.core.model.SubjectType
import com.lingji.core.model.Subject
import com.lingji.core.model.TodoRepeat
import com.lingji.core.model.TodoRepeatType
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

@Composable
internal fun ScheduleControls(note: Subject, store: LibraryStore) {
    var editing by remember { mutableStateOf(false) }
    DeskButton(note.todoRepeat.label, Mark.Sync, selected = note.todoRepeat.type != TodoRepeatType.ONCE) { editing = true }
    ReminderButton(note, null, store)
    if (!editing) return
    var kind by remember { mutableStateOf(note.todoRepeat.type) }
    var days by remember { mutableStateOf(note.todoRepeat.weekDays) }
    var interval by remember { mutableStateOf(note.todoRepeat.intervalDays.coerceAtLeast(1).toString()) }
    val valid = when (kind) {
        TodoRepeatType.CUSTOM -> days.isNotEmpty()
        TodoRepeatType.INTERVAL -> (interval.toIntOrNull() ?: 0) in 1..365
        else -> true
    }
    val clear = (kind == TodoRepeatType.ONCE) != (note.todoRepeat.type == TodoRepeatType.ONCE) &&
        (note.todoReminderEnabled || note.todoItems.any { it.reminderEnabled })
    AlertDialog(onDismissRequest = { editing = false }, title = { Text("清单重复规则") }, containerColor = CardWhite,
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("新周期开始时自动取消上个周期的勾选。", color = InkSoft)
            TodoRepeatType.entries.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { option ->
                        val label = when (option) {
                            TodoRepeatType.INTERVAL -> "间隔天数"
                            TodoRepeatType.CUSTOM -> "自定义"
                            else -> TodoRepeat(type = option).label
                        }
                        DeskButton(label, selected = option == kind) { kind = option }
                    }
                }
            }
            if (kind == TodoRepeatType.CUSTOM) {
                Row {
                    for (day in 1..7) DeskButton("一二三四五六日"[day - 1].toString(), selected = day in days) {
                        days = if (day in days) days - day else days + day
                    }
                }
                if (days.isEmpty()) Text("至少选择一天", color = InkSoft)
            }
            if (kind == TodoRepeatType.INTERVAL) OutlinedTextField(interval,
                { interval = it.filter(Char::isDigit).take(3) }, singleLine = true, isError = !valid,
                label = { Text("每隔多少天重复一次（1–365）") })
            if (clear) Text("切换后会清除已有的清单和单项提醒，请重新设置时间。", color = MaterialTheme.colorScheme.error)
        } }, dismissButton = { TextButton({ editing = false }) { Text("取消") } },
        confirmButton = { Button(enabled = valid, onClick = {
            val rule = TodoRepeat(kind, if (kind == TodoRepeatType.CUSTOM) days else emptySet(), interval.toIntOrNull() ?: 2)
            store.setRepeat(rule)
            editing = false
        }) { Text(if (clear) "切换并清除提醒" else "保存") } })
}

@Composable
internal fun ReminderButton(note: Subject, id: String?, store: LibraryStore) {
    var editing by remember { mutableStateOf(false) }
    val current = note.reminderFor(id)
    val title = if (id == null) "清单提醒" else "单项提醒"
    val label = if (current.enabled) current.label() else if (id == null) title else ""
    DeskButton(label, Mark.Bell, selected = current.enabled, title = title) { editing = true }
    if (!editing) return
    val once = note.todoRepeat.type == TodoRepeatType.ONCE
    val initial = remember { Instant.ofEpochMilli(current.at.takeIf { it > 0 } ?: (System.currentTimeMillis() + 3_600_000))
        .atZone(ZoneId.systemDefault()) }
    var date by remember { mutableStateOf(initial.toLocalDate().toString()) }
    var time by remember { mutableStateOf(if (current.minutes >= 0) current.label() else initial.format(DateTimeFormatter.ofPattern("HH:mm"))) }
    var error by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = { editing = false }, title = { Text(title) }, containerColor = CardWhite,
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (id == null) "只在清单有未完成任务时提醒。" else "完成该项后，本次提醒会跳过。", color = InkSoft)
            if (once) {
                Row {
                    listOf("今天", "明天", "后天").forEachIndexed { day, name ->
                        val value = java.time.LocalDate.now().plusDays(day.toLong()).toString()
                        DeskButton(name, selected = value == date) { date = value }
                    }
                }
                OutlinedTextField(date, { date = it }, singleLine = true, label = { Text("日期  YYYY-MM-DD") })
            } else Text("重复 · " + note.todoRepeat.label, color = Accent)
            OutlinedTextField(time, { time = it }, singleLine = true, label = { Text("本地时间  HH:mm") })
            Text("请保持灵记运行，可最小化窗口。系统通知关闭时仍有应用内提示。", color = InkSoft, fontSize = 12.sp)
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        } }, dismissButton = { Row {
            if (current.enabled) TextButton({ store.setReminder(id, ReminderTime()); editing = false }) { Text("关闭提醒") }
            TextButton({ editing = false }) { Text("取消") }
        } }, confirmButton = { Button(onClick = {
            try {
                store.setReminder(id, ReminderTime.parse(date.trim(), time.trim(), once, System.currentTimeMillis()))
                editing = false
            } catch (_: DateTimeParseException) { error = "请检查日期和时间，例如 2026-12-31 和 09:30" }
            catch (e: IllegalArgumentException) { error = e.message.orEmpty() }
        }) { Text("保存") } })
}
