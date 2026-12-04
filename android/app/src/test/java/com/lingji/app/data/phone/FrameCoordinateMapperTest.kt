package com.lingji.app.data.phone

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 坐标换算回归：图片中心必须映射到屏幕中心；系统栏包含在屏幕坐标里，
 * 不做任何 inset 扣减；两轴允许非等比缩放。
 */
class FrameCoordinateMapperTest {

    @Test
    fun imageCenter_mapsToScreenCenter_whenAxesScaleUnequally() {
        // 720x1600 图片来自短边 720 缩放；1220x2656 屏幕含状态栏/导航栏。
        val mapper = FrameCoordinateMapper(
            imageWidth = 720,
            imageHeight = 1600,
            screenWidth = 1220,
            screenHeight = 2656
        )

        assertEquals(610, mapper.toScreenX(360))
        assertEquals(1328, mapper.toScreenY(800))
        // 屏幕左上角就是图片左上角：没有硬编码减状态栏。
        assertEquals(0, mapper.toScreenX(0))
        assertEquals(0, mapper.toScreenY(0))
    }

    @Test
    fun oddImageHeight_centerStillWithinOnePixel() {
        val mapper = FrameCoordinateMapper(
            imageWidth = 720,
            imageHeight = 1567,
            screenWidth = 1220,
            screenHeight = 2656
        )

        val centerX = mapper.toScreenX(720 / 2)
        val centerY = mapper.toScreenY(1567 / 2)
        assertEquals(1220 / 2, centerX)
        assertTrue("centerY=$centerY", abs(centerY - 2656 / 2) <= 1)
        // 最底一行仍映射到屏幕底边，证明没有额外 inset 偏移。
        assertEquals(2656, mapper.toScreenY(1567))
    }

    @Test
    fun nonUniformScales_areAppliedPerAxis() {
        val mapper = FrameCoordinateMapper(
            imageWidth = 720,
            imageHeight = 1567,
            screenWidth = 1220,
            screenHeight = 2656
        )

        assertEquals(610, mapper.toScreenX(360))
        assertEquals(1327, mapper.toScreenY(783))
        assertEquals(57, mapper.toImageY(96))
        assertTrue(mapper.toScreenY(783) / 783f != mapper.toScreenX(360) / 360f)
    }

    @Test
    fun imageAndScreenSameSize_roundTripsExactly() {
        val mapper = FrameCoordinateMapper(
            imageWidth = 1280,
            imageHeight = 720,
            screenWidth = 1280,
            screenHeight = 720
        )

        listOf(0, 1, 100, 640, 1279).forEach { x ->
            assertEquals(x, mapper.toScreenX(x))
            assertEquals(x, mapper.toImageX(x))
        }
        listOf(0, 1, 100, 360, 719).forEach { y ->
            assertEquals(y, mapper.toScreenY(y))
            assertEquals(y, mapper.toImageY(y))
        }
    }

    @Test
    fun imageCenter_roundTripsToScreenCenter_andBack() {
        val mapper = FrameCoordinateMapper(
            imageWidth = 720,
            imageHeight = 1600,
            screenWidth = 1080,
            screenHeight = 2400
        )

        val screenX = mapper.toScreenX(720 / 2)
        val screenY = mapper.toScreenY(1600 / 2)
        assertEquals(540, screenX)
        assertEquals(1200, screenY)
        assertEquals(720 / 2, mapper.toImageX(screenX))
        assertEquals(1600 / 2, mapper.toImageY(screenY))
    }
}
