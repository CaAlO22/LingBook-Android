package com.lingji.app.data.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.lingji.app.data.dream.DreamScheduler
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 信息岛：系统重启、应用更新、时间/时区变化后 AlarmManager 中的闹钟会失效或偏移，
 * 这里统一重排全部待办提醒。
 */
@AndroidEntryPoint
class ReminderRestoreReceiver : BroadcastReceiver() {

    @Inject lateinit var scheduler: TodoReminderScheduler
    @Inject lateinit var noticeScheduler: NoticeScheduler
    @Inject lateinit var dreamScheduler: DreamScheduler

    override fun onReceive(context: Context, intent: Intent) {
        // 显式广播不受 intent-filter 限制，必须校验 action，避免任意应用触发重排
        if (intent.action !in ALLOWED_ACTIONS) return
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                scheduler.refreshAll()
                noticeScheduler.restoreAll()
                dreamScheduler.restore()
            } catch (t: Throwable) {
                Log.w("TodoReminder", "restore reminders failed", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private companion object {
        val ALLOWED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED
        )
    }
}
