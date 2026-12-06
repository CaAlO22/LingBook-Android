package com.lingji.app.domain.tool.phone

import com.google.gson.JsonObject
import com.lingji.agent.tool.Tool
import com.lingji.app.data.phone.ScreenCaptureManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 读屏关掉之后，手机操作类工具必须**当场**返回不可用。
 *
 * 关掉的瞬间旧会话可能还没拆完，`isCapturing` 仍是 true；若继续往下走，助理就会拿着
 * 已经不算是现状的画面点按钮——这正是用户报的「我都关了它还在读屏」。
 * 因此既要断言返回 `SCREEN_CAPTURE_CLOSED`，也要断言**没有**进入授权等待（不弹窗、不空转）。
 */
class ScreenReadClosedToolTest {

    private class ProbeDelegate : Tool {
        var calls = 0
        override val name = "click"
        override val description = "probe"
        override val parameters = JsonObject()
        override suspend fun execute(params: JsonObject): String {
            calls += 1
            return """{"ok":true}"""
        }
    }

    private class Fixture(
        val tool: Tool,
        val delegate: ProbeDelegate,
        val manager: ScreenCaptureManager
    )

    private fun wrapper(readEnabled: Boolean, capturing: Boolean = true): Fixture {
        val delegate = ProbeDelegate()
        val manager = mockk<ScreenCaptureManager>(relaxed = true)
        every { manager.isScreenReadEnabled() } returns readEnabled
        every { manager.isCapturing } returns capturing
        every { manager.captureStatusError() } returns
            """Error: {"code":"SCREEN_CAPTURE_CLOSED","message":"读屏已由用户在设置里关闭"}"""
        coEvery { manager.awaitConsent(any()) } returns true
        return Fixture(RequireScreenCapture(delegate, manager), delegate, manager)
    }

    /** 开关关掉：工具直接返回不可用，既不执行动作，也不发起授权等待。 */
    @Test
    fun deviceToolFailsFastWithoutAskingForConsent() = runTest {
        val fixture = wrapper(readEnabled = false, capturing = true)

        val result = fixture.tool.execute(JsonObject())

        assertTrue(result.contains("SCREEN_CAPTURE_CLOSED"))
        assertEquals("读屏关着时不得执行任何设备操作", 0, fixture.delegate.calls)
        // 连「等用户点同意」都不该发起——那一路正是弹窗的入口。
        coVerify(exactly = 0) { fixture.manager.awaitConsent(any()) }
    }

    /** 开关开着且会话可用：照常执行，确认硬闸没有把正常路径一起挡掉。 */
    @Test
    fun deviceToolStillWorksWhenScreenReadIsOn() = runTest {
        val fixture = wrapper(readEnabled = true, capturing = true)

        val result = fixture.tool.execute(JsonObject())

        assertEquals("""{"ok":true}""", result)
        assertEquals(1, fixture.delegate.calls)
    }
}
