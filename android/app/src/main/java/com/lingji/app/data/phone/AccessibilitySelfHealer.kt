package com.lingji.app.data.phone

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.lingji.app.data.permissions.StartupPermissionGuide

/**
 * 信息岛：无障碍自愈。
 *
 * Android 在应用被「强行停止」时会清空 enabled_accessibility_services，
 * 导致每次工作流都要重新去系统设置打开无障碍。用户通过桌面脚本执行一次
 * `pm grant WRITE_SECURE_SETTINGS` 后，这里可以在启动与工作流开始前把灵记服务写回，
 * 并保留系统中其他已启用的无障碍服务。
 */
object AccessibilitySelfHealer {

    fun canSelfHeal(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /** 返回 true 表示服务已开启（原本已开，或本次写回成功）。 */
    fun ensureEnabled(context: Context): Boolean {
        if (StartupPermissionGuide.accessibilityEnabled(context)) return true
        if (!canSelfHeal(context)) return false

        val component = ComponentName(context, LingjiAccessibilityService::class.java)
        val full = component.flattenToString()
        val short = component.flattenToShortString()
        val current = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val services = current.split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "null" }
            .toMutableList()
        if (services.none { it == full || it == short }) services += full

        return runCatching {
            Settings.Secure.putString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                services.joinToString(":")
            )
            Settings.Secure.putInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                1
            )
            // 写完回读一次，避免个别 ROM 静默拒绝写入时误报成功
            StartupPermissionGuide.accessibilityEnabled(context)
        }.getOrDefault(false)
    }
}
