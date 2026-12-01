package com.lingji.app.ui.components

import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import kotlin.math.max

private const val MIN_VIEWER_SCALE = 1f
private const val MAX_VIEWER_SCALE = 6f

internal data class ViewerTransform(val scale: Float, val offset: Offset)

/** 图片中心相对视口中心的锚点缩放。 */
internal fun zoomAt(
    scale: Float,
    offset: Offset,
    anchorPx: Offset,
    zoomFactor: Float,
    containerSize: IntSize,
    baseSize: IntSize
): ViewerTransform {
    val safeScale = scale.coerceIn(MIN_VIEWER_SCALE, MAX_VIEWER_SCALE)
    val newScale = (safeScale * zoomFactor).coerceIn(MIN_VIEWER_SCALE, MAX_VIEWER_SCALE)
    if (newScale == MIN_VIEWER_SCALE) return ViewerTransform(newScale, Offset.Zero)

    val ratio = newScale / safeScale
    val newOffset = (offset - anchorPx) * ratio + anchorPx
    return ViewerTransform(newScale, clampOffset(newScale, newOffset, containerSize, baseSize))
}

/** 缩放后的图片任一轴大于视口时，该轴不允许露出视口外的空白。 */
internal fun clampOffset(
    scale: Float,
    offset: Offset,
    containerSize: IntSize,
    baseSize: IntSize
): Offset {
    val safeScale = scale.coerceIn(MIN_VIEWER_SCALE, MAX_VIEWER_SCALE)
    if (safeScale == MIN_VIEWER_SCALE) return Offset.Zero

    val maxX = max(0f, (baseSize.width * safeScale - containerSize.width) / 2f)
    val maxY = max(0f, (baseSize.height * safeScale - containerSize.height) / 2f)
    return Offset(
        x = offset.x.coerceIn(-maxX, maxX),
        y = offset.y.coerceIn(-maxY, maxY)
    )
}

internal fun containSize(containerSize: IntSize, imageWidth: Int, imageHeight: Int): IntSize {
    if (containerSize.width <= 0 || containerSize.height <= 0 || imageWidth <= 0 || imageHeight <= 0) {
        return IntSize(0, 0)
    }
    val ratio = minOf(
        containerSize.width.toFloat() / imageWidth,
        containerSize.height.toFloat() / imageHeight
    )
    return IntSize(
        width = (imageWidth * ratio).toInt().coerceAtLeast(1),
        height = (imageHeight * ratio).toInt().coerceAtLeast(1)
    )
}

internal val ImageViewerStateSaver = listSaver<ImageViewerState, Any>(
    save = {
        val request = it.request
        listOf(
            request?.pageId ?: "",
            request?.imageOrdinal ?: -1,
            it.scale,
            it.offset.x,
            it.offset.y
        )
    },
    restore = { saved ->
        val pageId = saved[0] as String
        val ordinal = saved[1] as Int
        ImageViewerState(
            initialRequest = pageId.takeIf { it.isNotEmpty() }?.let { ViewerRequest(it, ordinal) },
            initialScale = saved[2] as Float,
            initialOffset = Offset(saved[3] as Float, saved[4] as Float)
        )
    }
)
