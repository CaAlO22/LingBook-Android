package com.lingji.app.data.phone

import android.content.Context
import android.content.SharedPreferences

/**
 * 「设备操作录制」的设备级总开关（SharedPreferences）。
 *
 * 刻意做成静态对象而不是注入的单例：读取方是 [ScreenCaptureService]（未走 Hilt）与设置页
 * Composable，两处都要同步拿到开关，做成注入反而要在服务里加 `@AndroidEntryPoint` 并牵动
 * 正在被其他改动占用的文件。仓库里已有同样理由的先例（`DeviceOperationTracker`、
 * `StartupPermissionGuide`）。
 *
 * 也刻意**不进 Room**：`settings` 表加一列就得 bump 数据库版本、写迁移、还要考虑云同步，
 * 而这只是一个不落库、不参与同步的本机开关（`WebSearchConfigStore` 是同种做法）。
 *
 * 默认关闭：录屏会把屏幕上的全部内容写进 `Movies/灵记/`，包括聊天、验证码、支付页，
 * 这种能力必须由用户主动打开，不能因为「助理能用」就默认开着。
 */
object ScreenRecordSettings {

    private const val PREFS_NAME = "screen_record_prefs"
    private const val KEY_ENABLED = "enabled"

    /** 总开关；默认 false。 */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
