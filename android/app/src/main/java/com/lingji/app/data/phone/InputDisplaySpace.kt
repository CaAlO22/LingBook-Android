package com.lingji.app.data.phone

import android.content.Context
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import kotlin.math.min

/**
 * 实际输入空间：dispatchGesture / input tap / 无障碍 bounds 共用的屏幕坐标系。
 *
 * 权威来源是当前旋转下的 [Display.getRealMetrics]，它等价于 `adb shell wm size`
 * 显示的 Physical size 或生效的 Override size，包含状态栏和导航栏。
 * `resources.displayMetrics` 可能扣除系统栏，只在真实尺寸取不到时兜底，
 * 绝不能用它给 VirtualDisplay / ImageReader 定尺寸。
 */
internal data class InputDisplaySpace(
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val rotation: Int,
    val source: String,
    /** 仅用于调试对账：`wm size` / `wm density` 的 override 原值。 */
    val wmSizeOverride: String? = null,
    val wmDensityOverride: String? = null
) {
    val shortEdge: Int get() = min(width, height)

    fun logText(action: String): String =
        "$action input=${width}x${height}@${densityDpi}dpi rotation=$rotation " +
            "source=$source wmSize=${wmSizeOverride ?: "-"} wmDensity=${wmDensityOverride ?: "-"}"
}

internal object InputDisplaySpaceReader {

    /**
     * `wm size` 的 override 存在 Settings.Global 里，读取失败不影响主流程；
     * 这里只把它作为日志对账与真实 metrics 失败时的兜底。
     */
    private const val KEY_DISPLAY_SIZE_FORCED = "display_size_forced"
    private const val KEY_DISPLAY_DENSITY_FORCED = "display_density_forced"

    fun read(context: Context): InputDisplaySpace {
        val display = (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        val wmSize = global(context, KEY_DISPLAY_SIZE_FORCED)
        val wmDensity = global(context, KEY_DISPLAY_DENSITY_FORCED)
        val rotation = runCatching { display?.rotation ?: Surface.ROTATION_0 }
            .getOrDefault(Surface.ROTATION_0)

        val real = DisplayMetrics()
        val hasReal = display != null && runCatching {
            @Suppress("DEPRECATION")
            display.getRealMetrics(real)
            real.widthPixels > 0 && real.heightPixels > 0
        }.getOrDefault(false)

        if (hasReal) {
            return InputDisplaySpace(
                width = real.widthPixels,
                height = real.heightPixels,
                densityDpi = real.densityDpi,
                rotation = rotation,
                source = "Display.getRealMetrics (wm size effective)",
                wmSizeOverride = wmSize,
                wmDensityOverride = wmDensity
            )
        }

        // 真实尺寸取不到时才退回 wm size override；仍取不到才用 resources（可能不含系统栏）。
        val forced = parseSize(wmSize)
        if (forced != null) {
            return InputDisplaySpace(
                width = forced.first,
                height = forced.second,
                densityDpi = parseDensity(wmDensity) ?: context.resources.displayMetrics.densityDpi,
                rotation = rotation,
                source = "wm size override (fallback)",
                wmSizeOverride = wmSize,
                wmDensityOverride = wmDensity
            )
        }

        val fallback = context.resources.displayMetrics
        return InputDisplaySpace(
            width = fallback.widthPixels,
            height = fallback.heightPixels,
            densityDpi = fallback.densityDpi,
            rotation = rotation,
            source = "resources.displayMetrics (fallback)",
            wmSizeOverride = wmSize,
            wmDensityOverride = wmDensity
        )
    }

    private fun global(context: Context, key: String): String? =
        runCatching { Settings.Global.getString(context.contentResolver, key) }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun parseSize(value: String?): Pair<Int, Int>? {
        val match = Regex("""^\s*(\d+)\s*x\s*(\d+)\s*$""").find(value ?: return null)
            ?: return null
        val width = match.groupValues[1].toIntOrNull() ?: return null
        val height = match.groupValues[2].toIntOrNull() ?: return null
        return if (width > 0 && height > 0) width to height else null
    }

    private fun parseDensity(value: String?): Int? =
        value?.trim()?.toIntOrNull()?.takeIf { it > 0 }
}
