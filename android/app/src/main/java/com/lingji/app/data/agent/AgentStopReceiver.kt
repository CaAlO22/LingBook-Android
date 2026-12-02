package com.lingji.app.data.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** 通知栏「停止」入口：把停止请求交给全局状态仓库，由正在运行的 ViewModel 执行取消。 */
@AndroidEntryPoint
class AgentStopReceiver : BroadcastReceiver() {

    @Inject lateinit var statusStore: AgentRunStatusStore

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_STOP_AGENT) {
            statusStore.requestStop()
        }
    }

    companion object {
        const val ACTION_STOP_AGENT = "com.lingji.app.action.STOP_AGENT"
    }
}
