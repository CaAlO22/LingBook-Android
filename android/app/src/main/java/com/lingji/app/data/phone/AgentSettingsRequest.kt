package com.lingji.app.data.phone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.lingji.app.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 信息岛：agent 请求打开系统设置时的「待用户点击」入口。
 *
 * 直接 startActivity 会在助手还没把「去设置里做什么」说完时就把用户甩到设置界面，
 * 用户既没看到说明、也不知道到了设置页要点什么。这里只登记请求，
 * 由聊天页渲染一个「前往设置」按钮，等用户读完说明自己决定何时跳转。
 */
object AgentSettingsRequest {

    data class Request(val id: Long, val page: String)

    private val _pending = MutableStateFlow<Request?>(null)
    val pending: StateFlow<Request?> = _pending

    private var seq = 0L

    fun request(page: String) {
        _pending.value = Request(++seq, page)
    }

    fun clear() {
        _pending.value = null
    }

    /** 页面 → 系统 Intent；未知页面返回 null，供工具侧做参数校验。 */
    fun intent(context: Context, page: String): Intent? = when (page) {
        "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        "battery" -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        "app_details" -> Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )
        "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
        "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
        "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
        "storage" -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
        "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        "date" -> Intent(Settings.ACTION_DATE_SETTINGS)
        "notification" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        "developer" -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        else -> null
    }

    fun labelRes(page: String): Int = when (page) {
        "accessibility" -> R.string.settings_page_accessibility
        "battery" -> R.string.settings_page_battery
        "app_details" -> R.string.settings_page_app_details
        "wifi" -> R.string.settings_page_wifi
        "bluetooth" -> R.string.settings_page_bluetooth
        "display" -> R.string.settings_page_display
        "sound" -> R.string.settings_page_sound
        "storage" -> R.string.settings_page_storage
        "location" -> R.string.settings_page_location
        "date" -> R.string.settings_page_date
        "notification" -> R.string.settings_page_notification
        "developer" -> R.string.settings_page_developer
        else -> R.string.settings_page_other
    }
}
