package com.lingji.app.ui.components

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

internal const val INLINE_IMAGE_VIEWPORT_FRACTION = 0.85f

/**
 * 计算笔记本内联图片的显示尺寸。
 *
 * 大窗口和紧凑窗口的横图都按宽高完整适配；紧凑窗口的竖图保持 fit-width，
 * 避免手机横屏下为了看全而把字缩得过小。
 */
fun computeInlineImageSize(
    imageWidthPx: Int,
    imageHeightPx: Int,
    maxWidth: Dp,
    viewportHeight: Dp,
    windowClass: NotebookWindowClass,
    isWindowLandscape: Boolean
): DpSize {
    val availableWidth = maxWidth.value.coerceAtLeast(0f)
    val availableHeight = viewportHeight.value.coerceAtLeast(0f)
    if (imageWidthPx <= 0 || imageHeightPx <= 0 || availableWidth <= 0f) {
        return DpSize(0.dp, 0.dp)
    }

    val aspectRatio = imageWidthPx.toFloat() / imageHeightPx.toFloat()
    val useFitWidth = windowClass == NotebookWindowClass.COMPACT &&
        (!isWindowLandscape || aspectRatio < 1f)

    if (useFitWidth) {
        return DpSize(
            width = availableWidth.dp,
            height = (availableWidth / aspectRatio).dp
        )
    }

    val maxContainHeight = availableHeight * INLINE_IMAGE_VIEWPORT_FRACTION
    if (maxContainHeight <= 0f) {
        return DpSize(availableWidth.dp, (availableWidth / aspectRatio).dp)
    }

    val targetWidth = minOf(availableWidth, maxContainHeight * aspectRatio)
    return DpSize(
        width = targetWidth.dp,
        height = (targetWidth / aspectRatio).dp
    )
}
