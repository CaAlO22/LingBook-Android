package com.lingji.app.data.phone

import kotlin.math.roundToInt

/**
 * 图片像素 ↔ 屏幕像素换算。
 *
 * 截图是输入空间按短边压缩后的结果；两轴分别用 screen/image 比例并 round。
 * MediaProjection 全屏镜像、dispatchGesture 与无障碍 bounds 都以屏幕原点 (0,0)
 * 为基准，且都包含状态栏/导航栏，因此这里不做任何 inset 扣减。
 */
internal data class FrameCoordinateMapper(
    val imageWidth: Int,
    val imageHeight: Int,
    val screenWidth: Int,
    val screenHeight: Int
) {
    init {
        require(imageWidth > 0 && imageHeight > 0) { "image size must be positive" }
        require(screenWidth > 0 && screenHeight > 0) { "screen size must be positive" }
    }

    fun toScreenX(imageX: Int): Int =
        (imageX.toDouble() * screenWidth / imageWidth).roundToInt()

    fun toScreenY(imageY: Int): Int =
        (imageY.toDouble() * screenHeight / imageHeight).roundToInt()

    fun toImageX(screenX: Int): Int =
        (screenX.toDouble() * imageWidth / screenWidth).roundToInt()

    fun toImageY(screenY: Int): Int =
        (screenY.toDouble() * imageHeight / screenHeight).roundToInt()

    fun logText(): String =
        "image=${imageWidth}x$imageHeight screen=${screenWidth}x$screenHeight"
}
