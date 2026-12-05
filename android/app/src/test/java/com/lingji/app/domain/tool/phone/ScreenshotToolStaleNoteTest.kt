package com.lingji.app.domain.tool.phone

import com.google.gson.JsonObject
import com.lingji.app.data.phone.CapturedFrame
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.phone.ScreenCaptureSessionPolicy
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.model.APIProvider
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.tool.image.ConversationImageStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复用旧帧时的措辞回归。
 *
 * Bug 1 的另一半：3.3.0 取不到新帧就把上一帧回给模型，还写着「画面确实没跳转」，
 * 于是模型拿着刚授权时那张界面继续点击，怎么点都「没反应」。
 * 现在年龄超过 [ScreenCaptureSessionPolicy.STALE_RETAINED_MS] 的兜底帧必须明确说
 * 「不能当成当前屏幕」，并带 `stale` 让模型改回控件树核对。
 */
class ScreenshotToolStaleNoteTest {

    private fun tool(frame: CapturedFrame): ScreenshotTool {
        val captureManager = mockk<ScreenCaptureManager>(relaxed = true)
        every { captureManager.captureGateError() } returns null
        coEvery { captureManager.capture() } returns frame
        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        coEvery { settingsRepository.getSettingsOnce() } returns AISettings(
            provider = APIProvider.DEEPSEEK,
            modelName = "deepseek-flash"
        )
        val imageStore = mockk<ConversationImageStore>(relaxed = true)
        every { imageStore.addImages(any()) } returns listOf(7)
        return ScreenshotTool(captureManager, imageStore, settingsRepository)
    }

    private suspend fun result(frame: CapturedFrame): JsonObject {
        val json = tool(frame).execute(JsonObject())
        return com.google.gson.JsonParser.parseString(json).asJsonObject
    }

    private fun frame(fromCache: Boolean, ageMs: Long) = CapturedFrame(
        dataUri = "data:image/jpeg;base64,AAA",
        imageWidth = 720,
        imageHeight = 1280,
        screenWidth = 1080,
        screenHeight = 2400,
        captureMs = 12L,
        fromCache = fromCache,
        frameAgeMs = ageMs
    )

    /** 画面真的静止（刚取过帧、几秒前）：可以说坐标仍然有效，别浪费一次截图。 */
    @Test
    fun freshCachedFrame_saysCoordinatesAreStillValid() = runTest {
        val result = result(frame(fromCache = true, ageMs = 2_000L))

        assertTrue(result.get("success").asBoolean)
        assertFalse("`stale` 只能是「老到不能当现状」的帧", result.get("stale").asBoolean)
        val note = result.get("note").asString
        assertTrue(note, note.contains("坐标仍然有效"))
        assertFalse(note, note.contains("不能当成当前屏幕"))
    }

    /**
     * 回归主案：兜底帧已经老了十几秒，说明这段时间系统一直没送新帧。
     * 这时绝不能再说「画面没变化」，必须让模型改用控件树复核。
     */
    @Test
    fun agedCachedFrame_isReportedAsUnusableForCurrentScreen() = runTest {
        val result = result(
            frame(
                fromCache = true,
                ageMs = ScreenCaptureSessionPolicy.STALE_RETAINED_MS + 20_000L
            )
        )

        assertTrue(result.get("stale").asBoolean)
        val note = result.get("note").asString
        assertTrue(note, note.contains("不能当成当前屏幕"))
        assertTrue(note, note.contains("get_screen"))
        assertFalse(note, note.contains("画面自上次截图后没有变化"))
        // 年龄要报出来，用户才能在日志里看出「一直是同一帧」
        assertTrue(note, note.contains("${(ScreenCaptureSessionPolicy.STALE_RETAINED_MS + 20_000L) / 1000} 秒"))
    }

    /** 取到新帧时不提兜底、也不打 stale 标记。 */
    @Test
    fun realNewFrame_carriesNoCacheNote() = runTest {
        val result = result(frame(fromCache = false, ageMs = 0L))

        assertFalse(result.get("stale").asBoolean)
        assertFalse(result.get("from_cache").asBoolean)
        val note = result.get("note").asString
        assertFalse(note, note.contains("同一帧"))
        assertEquals(7, result.get("image_number").asInt)
    }
}
