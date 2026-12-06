package com.lingji.app.data.phone

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「读屏关闭时无限弹授权窗、点了取消还弹」的管理器级回归。
 *
 * [CaptureAvailabilityPolicyTest] 验的是纯判据，这里验的是三处真实接线：
 * 1) **关着不弹**：读屏开关关闭时 `captureGateError` 直接返回不可用，弹窗一次都不推；
 * 2) **取消不重弹**：`dismissRequest` 之后反复调用门禁，都不会再出现弹窗，也不再记新取消；
 * 3) **不重置用户正看着的弹窗**：同一路反复调用，弹窗始终是同一个 `id`
 *    （旧实现每次轮询都新建请求对象，用户看到的弹窗会被不断刷回第一屏）；
 * 4) **不空等**：被压制时 `awaitConsent` 立刻返回 false，而不是等满 60 秒超时。
 */
class ScreenReadConsentGateTest {

    private val store = linkedMapOf<String, Any?>()

    @Before
    fun stubLog() {
        // PointerTrace 默认不开启，但 `Log.isLoggable` 本身在纯 JVM 单测里会抛「not mocked」。
        mockkStatic(android.util.Log::class)
        every { android.util.Log.isLoggable(any(), any()) } returns false
    }

    /** 造一个只认「读屏开关」的内存偏好存储，其余按各开关自己的默认值。 */
    private fun contextWith(readEnabled: Boolean): Context {
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putBoolean(any(), any()) } answers {
            store[firstArg()] = secondArg<Boolean>()
            editor
        }
        every { editor.putLong(any(), any()) } answers {
            store[firstArg()] = secondArg<Long>()
            editor
        }
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getBoolean(any(), any()) } answers {
            (store[firstArg<String>()] as? Boolean) ?: secondArg()
        }
        every { prefs.getLong(any(), any()) } answers {
            (store[firstArg<String>()] as? Long) ?: secondArg()
        }
        every { prefs.edit() } returns editor

        val app = mockk<Context>(relaxed = true)
        every { app.getSharedPreferences(any(), any()) } returns prefs
        every { app.applicationContext } returns app
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns app
        if (store.containsKey(ScreenReadPrefs.KEY_ENABLED).not()) {
            store[ScreenReadPrefs.KEY_ENABLED] = readEnabled
        }
        return context
    }

    private object ScreenReadPrefs {
        const val KEY_ENABLED = "enabled"
    }

    private fun manager(readEnabled: Boolean): ScreenCaptureManager =
        ScreenCaptureManager(contextWith(readEnabled), mockk<AgentOverlayController>(relaxed = true))

    /** 读屏关着：门禁只报「已关闭」，一次授权窗都不弹。 */
    @Test
    fun gateNeverPromptsWhenScreenReadIsOff() {
        val manager = manager(readEnabled = false)

        assertEquals(CaptureUnavailable.SCREEN_READ_OFF, manager.unavailableReason())
        repeat(5) {
            val error = manager.captureGateError()
            assertNotNull("关着时门禁必须返回错误", error)
            assertTrue(error!!.contains("SCREEN_CAPTURE_CLOSED"))
            assertNull("读屏关闭期间不得弹授权窗", manager.consentRequest.value)
        }
    }

    /** 读屏关着时 `awaitConsent` 必须立刻认输：否则每个手机工具都要空转满 60 秒。 */
    @Test
    fun awaitConsentFailsFastWhenScreenReadIsOff() {
        val manager = manager(readEnabled = false)

        val startedAt = System.currentTimeMillis()
        val granted = runBlocking { manager.awaitConsent(timeoutMs = 60_000L) }
        val elapsed = System.currentTimeMillis() - startedAt

        assertFalse(granted)
        assertTrue("被压制时不该空等，实际等了 ${elapsed}ms", elapsed < 1_000L)
        assertNull(manager.consentRequest.value)
    }

    /** 用户点取消：取消记录必须留住，之后反复调用都不再弹（这条是旧实现丢掉的那半）。 */
    @Test
    fun cancelDialogThenNoAutoReprompt() {
        val manager = manager(readEnabled = true)

        // 首次：正常问一次。
        assertNotNull(manager.captureGateError())
        assertNotNull("首次应当弹出授权说明", manager.consentRequest.value)

        manager.dismissRequest()

        repeat(5) {
            val error = manager.captureGateError()
            assertNotNull(error)
            assertNull("取消之后不得自动重弹", manager.consentRequest.value)
        }
        val waited = runBlocking { manager.awaitConsent(timeoutMs = 60_000L) }
        assertFalse("取消之后不该再等一轮", waited)
    }

    /** 取消这件事要立刻转达给 agent，且只说一遍。 */
    @Test
    fun cancelFeedsOneAgentNoticeOnly() {
        CaptureNoticeRelay.clearForSession()
        val manager = manager(readEnabled = true)
        manager.captureGateError()
        manager.dismissRequest()

        val notice = manager.pendingAgentNotice()
        assertNotNull("取消必须让 agent 知道没有画面了", notice)
        assertTrue(notice!!.contains("取消"))
        assertTrue("要堵住「自动再弹授权」的预期", notice.contains("授权"))
        assertNull("一次性：取过就不再重复", manager.pendingAgentNotice())
    }

    /** 同一路反复调用不能把用户正看着的弹窗换成新的（旧实现每 300ms 就重建一次请求对象）。 */
    @Test
    fun repeatedGateCallsKeepTheSameDialog() {
        val manager = manager(readEnabled = true)

        manager.captureGateError()
        val firstId = manager.consentRequest.value?.id
        assertNotNull(firstId)

        repeat(8) { manager.captureGateError() }
        assertEquals("弹窗不能被反复重建", firstId, manager.consentRequest.value?.id)
    }

    /** 用户重新打开开关 = 明确再次发起：更早的取消记录作废，可以正常再问一次。 */
    @Test
    fun reEnablingSwitchAllowsAskingAgain() {
        val manager = manager(readEnabled = true)
        manager.captureGateError()
        manager.dismissRequest()
        assertNull(manager.consentRequest.value)

        // 打开开关：偏好值写回 true，并记下「此刻重新授权了读屏」。
        // 加一秒只是把「取消」与「重开」分开——真机上是两次人手操作，间隔不可能在同一毫秒内。
        store[ScreenReadPrefs.KEY_ENABLED] = true
        store["enabled_at_ms"] = System.currentTimeMillis() + 1_000L

        val gate = manager.captureGateError()
        assertNotNull("用户主动打开开关后应当可以再问一次", gate)
        assertNotNull("重开开关后允许再问一次", manager.consentRequest.value)
    }
}
