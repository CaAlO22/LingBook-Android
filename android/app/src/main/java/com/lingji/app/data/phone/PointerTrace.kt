package com.lingji.app.data.phone

import android.util.Log

/**
 * 点击坐标现场对账日志。
 *
 * 默认关闭：Debug 包也只在显式打开时输出，避免刷屏。
 * 开启/关闭（无需重启 App，下一次取帧/换算生效）：
 *   adb shell setprop log.tag.LingjiPointer DEBUG
 *   adb shell setprop log.tag.LingjiPointer INFO
 *
 * 日志包含：图片尺寸、真实输入空间、wm size override、displayMetrics 兜底值、
 * 最终屏幕/tap 坐标，便于现场一眼判断偏上偏左来自哪一层。
 */
internal object PointerTrace {

    const val TAG = "LingjiPointer"

    fun enabled(): Boolean = Log.isLoggable(TAG, Log.DEBUG)

    inline fun log(message: () -> String) {
        if (enabled()) Log.d(TAG, message())
    }
}
