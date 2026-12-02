package com.lingji.app.data.permissions

import android.Manifest
import android.app.AlarmManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lingji.app.R
import com.lingji.app.data.phone.LingjiAccessibilityService
import com.lingji.app.data.reminder.NoticePermissionHelper

/**
 * 信息岛：3.0 更新后的权限体检。
 * 每次版本更新（含首次安装）在启动时检查一次核心权限，缺失项交给引导弹窗逐项开启；
 * 同一版本只自动检查一次，避免每次冷启动都打扰用户。
 */
object StartupPermissionGuide {

    private const val PREFS = "startup_permission_guide"
    private const val KEY_CHECKED_VERSION = "checked_version_code"
    private const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"

    enum class Kind { NOTIFICATIONS, EXACT_ALARM, ACCESSIBILITY, BATTERY }

    data class Item(val kind: Kind, val titleRes: Int, val descRes: Int, val howToRes: Int)

    /** 版本号变化（含首次安装）才需要体检。 */
    fun shouldCheckOnLaunch(context: Context): Boolean =
        prefs(context).getInt(KEY_CHECKED_VERSION, 0) != currentVersionCode(context)

    fun markChecked(context: Context) {
        prefs(context).edit().putInt(KEY_CHECKED_VERSION, currentVersionCode(context)).apply()
    }

    fun missingItems(context: Context): List<Item> = buildList {
        if (!notificationsGranted(context)) {
            add(
                Item(
                    Kind.NOTIFICATIONS,
                    R.string.permission_guide_notification_title,
                    R.string.permission_guide_notification_desc,
                    R.string.permission_guide_notification_howto
                )
            )
        }
        if (!exactAlarmGranted(context)) {
            add(
                Item(
                    Kind.EXACT_ALARM,
                    R.string.permission_guide_exact_alarm_title,
                    R.string.permission_guide_exact_alarm_desc,
                    R.string.permission_guide_exact_alarm_howto
                )
            )
        }
        if (!accessibilityEnabled(context)) {
            add(
                Item(
                    Kind.ACCESSIBILITY,
                    R.string.permission_guide_accessibility_title,
                    R.string.permission_guide_accessibility_desc,
                    R.string.permission_guide_accessibility_howto
                )
            )
        }
        if (!NoticePermissionHelper.isIgnoringBatteryOptimizations(context)) {
            add(
                Item(
                    Kind.BATTERY,
                    R.string.permission_guide_battery_title,
                    R.string.permission_guide_battery_desc,
                    R.string.permission_guide_battery_howto
                )
            )
        }
    }

    fun notificationsGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** 是否已经弹过系统通知权限请求，用于区分「还能再请求」与「只能去设置页」。 */
    fun notificationPermissionAsked(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NOTIFICATION_ASKED, false)

    fun markNotificationPermissionAsked(context: Context) {
        prefs(context).edit().putBoolean(KEY_NOTIFICATION_ASKED, true).apply()
    }

    fun exactAlarmGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return true
        return alarmManager.canScheduleExactAlarms()
    }

    fun accessibilityEnabled(context: Context): Boolean {
        val expected = ComponentName(context, LingjiAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val full = expected.flattenToString()
        val short = expected.flattenToShortString()
        return enabled.split(':').any { it == full || it == short }
    }

    fun notificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    fun exactAlarmSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))

    fun accessibilitySettingsIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    fun batteryOptimizationSettingsIntent(context: Context): Intent =
        NoticePermissionHelper.batteryOptimizationIntent(context)

    fun appDetailsSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Suppress("DEPRECATION")
    private fun currentVersionCode(context: Context): Int =
        context.packageManager.getPackageInfo(context.packageName, 0).versionCode
}
