package com.lingji.desktop.ui

import com.lingji.core.model.*
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class TodoAlert(val subjectId: String, val title: String, val message: String)

internal data class ReminderTime(val minutes: Int = -1, val at: Long = 0) {
    val enabled get() = minutes in 0..1439 || at > 0
    fun label(): String = when {
        minutes in 0..1439 -> "%02d:%02d".format(minutes / 60, minutes % 60)
        at > 0 -> Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
        else -> "未设置"
    }

    companion object {
        fun parse(date: String, time: String, once: Boolean, now: Long): ReminderTime {
            val clock = LocalTime.parse(time, DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(java.time.format.ResolverStyle.STRICT))
            if (!once) return ReminderTime(minutes = clock.hour * 60 + clock.minute)
            val at = LocalDate.parse(date).atTime(clock).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            require(at > now) { "请选择未来的时间" }
            return ReminderTime(at = at)
        }
    }
}

internal val TodoRepeat.label: String get() = when (type) {
    TodoRepeatType.ONCE -> "不重复"
    TodoRepeatType.DAILY -> "每天"
    TodoRepeatType.WEEKDAYS -> "工作日"
    TodoRepeatType.WEEKENDS -> "周末"
    TodoRepeatType.INTERVAL -> "每 $intervalDays 天"
    TodoRepeatType.CUSTOM -> weekDays.sorted().filter { it in 1..7 }.joinToString("、") { "周" + "一二三四五六日"[it - 1] }
}

internal fun Subject.reminderFor(id: String?): ReminderTime {
    if (id == null) return if (todoReminderEnabled) ReminderTime(todoReminderMinutes, todoReminderAt) else ReminderTime()
    val item = todoItems.find { it.id == id && it.reminderEnabled } ?: return ReminderTime()
    return ReminderTime(item.reminderMinutes, item.reminderAt)
}

internal fun Subject.withReminder(id: String?, time: ReminderTime): Subject {
    if (id == null) return copy(todoReminderEnabled = time.enabled, todoReminderMinutes = time.minutes, todoReminderAt = time.at)
    return copy(todoItems = todoItems.map {
        if (it.id != id) it else it.copy(reminderEnabled = time.enabled, reminderMinutes = time.minutes, reminderAt = time.at)
    })
}

internal fun Subject.withRepeat(rule: TodoRepeat, now: Long): Subject {
    require(rule.type != TodoRepeatType.CUSTOM || rule.weekDays.any { it in 1..7 })
    require(rule.type != TodoRepeatType.INTERVAL || rule.intervalDays in 1..365)
    val modeChanged = (todoRepeat.type == TodoRepeatType.ONCE) != (rule.type == TodoRepeatType.ONCE)
    val note = copy(todoRepeat = rule.copy(anchorAt = now), todoLastResetAt = now)
    if (!modeChanged) return note
    // 指定日期和周期内时刻含义不同，切换前由界面明确提示。
    return note.withReminder(null, ReminderTime()).copy(todoItems = todoItems.map {
        it.copy(reminderEnabled = false, reminderMinutes = -1, reminderAt = 0)
    })
}

internal fun Subject.resetPeriod(now: Long): Subject {
    val start = todoRepeat.currentPeriodStart(now) ?: return this
    if (start > now || start <= todoLastResetAt) return this
    return copy(todoLastResetAt = now, todoItems = todoItems.map {
        if (it.isDone && it.completedAt < start) it.copy(isDone = false, completedAt = 0) else it
    })
}

/** 重复提醒只处理上次检查后跨过的时刻，休眠唤醒时仅补最近一个周期。 */
internal fun Subject.advanceReminders(since: Long, now: Long, alert: (TodoAlert) -> Unit): Subject {
    val current = resetPeriod(now)
    if (!todoReminderEnabled && current.todoItems.none { it.reminderEnabled }) return current
    val period = todoRepeat.currentPeriodStart(now)
    val once = todoRepeat.type == TodoRepeatType.ONCE
    fun due(minutes: Int, at: Long): Boolean {
        if (once) return at in 1..now
        if (period == null || minutes !in 0..1439) return false
        val due = period + 60_000L * minutes
        return due > since && due <= now && due >= todoRepeat.anchorAt
    }
    val title = this.title.ifBlank { "待办清单" }
    val tasks = current.todoItems.map { item ->
        if (!item.reminderEnabled || !due(item.reminderMinutes, item.reminderAt)) return@map item
        if (!item.isDone && (!once || item.reminderAt >= now - 86_400_000L))
            alert(TodoAlert(id, title, item.content))
        if (once) item.copy(reminderEnabled = false, reminderAt = 0, reminderMinutes = -1) else item
    }
    var result = if (tasks == current.todoItems) current else current.copy(todoItems = tasks)
    if (todoReminderEnabled && due(todoReminderMinutes, todoReminderAt)) {
        val left = tasks.count { !it.isDone }
        if (left > 0 && (!once || todoReminderAt >= now - 86_400_000L)) alert(TodoAlert(id, title, "还有 $left 项待办未完成"))
        if (once) result = result.withReminder(null, ReminderTime())
    }
    return result
}
