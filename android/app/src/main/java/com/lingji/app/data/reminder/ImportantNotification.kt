package com.lingji.app.data.reminder

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationManagerCompat
import com.lingji.app.R

/**
 * 信息岛：Android 16 灵动岛（Live Update）通知构建。
 *
 * 重要通知（紧急提醒、定时助理提醒、待办提醒）在 Android 16+ 上以系统灵动岛形态展示：
 * 状态栏条状标签 + 通知抽屉/锁屏顶部的置顶卡片。低版本或用户关闭「实时动态」时
 * 返回 null，由调用方回落到普通通知。
 *
 * 系统只提升满足以下条件的通知：
 * - ongoing（常驻，不可滑动清除）
 * - 设置了 contentTitle
 * - 使用带正长度分段的 [Notification.ProgressStyle]（空样式会被判定为不可提升）
 * - 通知渠道重要级别不是 IMPORTANCE_MIN
 * - extras 中带 `android.requestPromotedOngoing` = true（Android 16 未公开该常量）
 *
 * 提升后点按通知会打开应用，由 [com.lingji.app.MainActivity] 撤销该通知；
 * 只想消掉胶囊而不进应用时用「知道了」按钮。
 */
object ImportantNotification {

    /** 信息岛：点开通知时携带该 id，主界面据此撤销常驻的灵动岛通知。 */
    const val EXTRA_DISMISS_NOTIFICATION_ID = "dismiss_notification_id"

    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    /**
     * 创建灵动岛形态的重要通知。
     *
     * @return 设备不支持提升或用户关闭了实时动态时返回 null，调用方应回落到普通通知。
     */
    fun create(
        context: Context,
        channelId: String,
        notificationId: Int,
        title: String,
        text: String,
        chipText: String,
        contentIntent: PendingIntent
    ): Notification? {
        if (Build.VERSION.SDK_INT < 36) return null
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        if (!manager.canPostPromotedNotifications()) return null

        // 空 ProgressStyle 无法通过可提升性校验，必须带一个正长度的分段
        val style = Notification.ProgressStyle()
            .addProgressSegment(Notification.ProgressStyle.Segment(100))
            .setStyledByProgress(false)
            .setProgressIndeterminate(true)

        val dismissIntent = PendingIntent.getBroadcast(
            context,
            notificationId,
            Intent(context, ImportantNotificationReceiver::class.java)
                .setAction(ImportantNotificationReceiver.ACTION_DISMISS)
                .putExtra(ImportantNotificationReceiver.EXTRA_ID, notificationId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        @Suppress("DEPRECATION")
        val dismissAction = Notification.Action.Builder(
            0,
            context.getString(R.string.notification_live_dismiss),
            dismissIntent
        ).build()

        return Notification.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification_todo)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(style)
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(contentIntent)
            .setShortCriticalText(chipText)
            .addAction(dismissAction)
            .addExtras(Bundle().apply { putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true) })
            .build()
    }

    /** 通知被点开或显式关闭时撤销常驻通知。 */
    fun dismiss(context: Context, notificationId: Int) {
        NotificationManagerCompat.from(context).cancel(notificationId)
    }
}
