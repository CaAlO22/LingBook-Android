package com.lingji.app.data.dream

import android.app.NotificationManager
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

/** 系统勿扰关闭后，把仍 BLOCKED 的闲聊候选转为随机延迟重试。 */
@AndroidEntryPoint
class DndStateReceiver : BroadcastReceiver() {
    @Inject lateinit var delivery: SayDeliveryCoordinator

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED) return
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                delivery.onDndMayHaveChanged()
            } catch (t: Throwable) {
                Log.w("DreamDnd", "handle interruption filter change failed", t)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
