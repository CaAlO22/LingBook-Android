package com.lingji.app.data.phone

import android.content.Context
import android.content.SharedPreferences

/**
 * 「读屏（屏幕共享）」的设备级总开关（SharedPreferences）。
 *
 * 为什么要有这个开关：3.4.3 之前**根本没有一处能表达「用户不想要读屏了」**——用户从通知栏
 * 停止共享、或在授权弹窗里点取消，状态机都只会落回「曾授权已失效 / 从没开过」，于是下一次
 * 工具调用又照常弹窗。取消与关闭必须是一种**有记忆的意图**，而不是一帧状态，
 * [CaptureAvailabilityPolicy] 才有地方依据它停止自动打扰。
 *
 * 与 [ScreenRecordSettings] 同样的做法：静态对象 + 不落 Room。读取方是设置页 Composable 与
 * [ScreenCaptureService]（未走 Hilt），做成注入反而要牵动正在被其他改动占用的文件。
 *
 * **默认开启**：读屏是助理既有的默认能力，这里只是补一个能表达「关掉」的入口，
 * 不能因为加了开关就把已有用户的用法改掉。录屏那个开关默认关是另一回事——它会往本机写整屏内容。
 */
object ScreenReadSettings {

    private const val PREFS_NAME = "screen_read_prefs"
    private const val KEY_ENABLED = "enabled"

    /**
     * 上一次**手动打开**的时刻。
     *
     * 它是「用户明确再次发起」的凭据：重新打开开关后，更早的取消／主动停止记录一律作废，
     * 否则用户关一下再开，助理要等静默期自己过完才肯问，等于开关不管用。
     * 从没打开过（一直用默认值）时是 0，此时取消记录照常生效。
     */
    private const val KEY_ENABLED_AT_MS = "enabled_at_ms"

    /** 总开关；默认 true（保持 3.4.3 以前的行为）。 */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    /** 上一次打开开关的时刻；0 表示用户从没亲手打开过。 */
    fun enabledAtMs(context: Context): Long = prefs(context).getLong(KEY_ENABLED_AT_MS, 0L)

    /**
     * 切换总开关，并把「关掉」的后果当场落地：停掉正在跑的采集会话、留下一句转达给 agent 的话。
     *
     * 刻意做成静态方法而不是走 [ScreenCaptureManager]：设置页 Composable 拿不到那个 Hilt 单例
     * （仓库里没有从 Composable 取实例的先例），而这两步只需要 context 与同包的静态对象。
     * 弹窗预算与取消记录也不用在这里清——[isEnabled] 每次都现读偏好值，判据只有一个真源。
     */
    fun setEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        prefs(app).edit().apply {
            putBoolean(KEY_ENABLED, enabled)
            if (enabled) putLong(KEY_ENABLED_AT_MS, System.currentTimeMillis())
        }.apply()
        if (enabled) return
        CaptureNoticeRelay.offer(
            key = CaptureAvailabilityPolicy.noticeKey(
                CaptureAvailabilityPolicy.CaptureCloseSource.SETTINGS_OFF,
                ScreenCaptureService.displayGeneration
            ),
            text = CaptureAvailabilityPolicy.noticeFor(
                source = CaptureAvailabilityPolicy.CaptureCloseSource.SETTINGS_OFF,
                detail = "用户在设置里关闭了读屏"
            )
        )
        // 会话正在跑就立刻拆掉：只改偏好值会留下「用户以为关了、助理还在读屏」的窗口。
        ScreenCaptureService.stop(app, CaptureAvailabilityPolicy.SWITCH_OFF_REASON)
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
