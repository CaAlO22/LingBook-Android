package com.lingji.app.data.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 助理定时通知闹钟触发入口。 */
@AndroidEntryPoint
class NoticeReceiver : BroadcastReceiver() {

    @Inject lateinit var scheduler: NoticeScheduler

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(NoticeScheduler.EXTRA_ID) ?: return
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                scheduler.handleAlarm(id)
            } catch (t: Throwable) {
                Log.w("AgentNotice", "handle alarm failed", t)
            } finally {
                pendingResult.finish()
            }
        }
    }
}