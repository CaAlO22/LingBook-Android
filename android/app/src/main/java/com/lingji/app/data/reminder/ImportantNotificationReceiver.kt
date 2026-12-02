package com.lingji.app.data.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 信息岛：灵动岛通知的「知道了」按钮。
 * 只撤销通知，不打开应用；常驻通知无法滑动清除，必须留一个显式关闭入口。
 */
class ImportantNotificationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_DISMISS || !intent.hasExtra(EXTRA_ID)) return
        ImportantNotification.dismiss(context, intent.getIntExtra(EXTRA_ID, 0))
    }

    companion object {
        const val ACTION_DISMISS = "com.lingji.app.action.DISMISS_IMPORTANT_NOTIFICATION"
        const val EXTRA_ID = "important_notification_id"
    }
}
