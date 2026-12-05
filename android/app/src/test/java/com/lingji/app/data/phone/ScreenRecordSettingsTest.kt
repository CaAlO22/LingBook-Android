package com.lingji.app.data.phone

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「设备操作录制」总开关的存储行为。
 *
 * 用 mocked SharedPreferences 而不是 Robolectric：要验的只是「默认关 + 写入后读得回 +
 * 落在自己的 prefs 文件里」，与 Android 框架无关。开关刻意不进 Room，是为了不 bump 数据库版本
 * （见 ScreenRecordSettings 的类注释），所以这里连文件名也要钉住，避免误写进别的 prefs。
 */
class ScreenRecordSettingsTest {

    private val store = linkedMapOf<String, Any?>()
    private var readFrom: String? = null

    private fun context(): Context {
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putBoolean(any(), any()) } answers {
            store[firstArg()] = secondArg<Boolean>()
            editor
        }
        every { editor.apply() } returns Unit

        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getBoolean(any(), any()) } answers {
            (store[firstArg<String>()] as? Boolean) ?: secondArg()
        }
        every { prefs.edit() } returns editor

        val app = mockk<Context>(relaxed = true)
        every { app.getSharedPreferences(any(), any()) } answers {
            readFrom = firstArg()
            prefs
        }

        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns app
        return context
    }

    @Test
    fun `没写过开关时默认是关的`() {
        assertFalse(ScreenRecordSettings.isEnabled(context()))
    }

    /** 默认关是隐私底线：录屏会把聊天、验证码、支付页整屏写进本机文件。 */
    @Test
    fun `读不到值时兜底是 false`() {
        var defaultArg: Boolean? = null
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getBoolean(any(), any()) } answers {
            defaultArg = secondArg<Boolean>()
            (store[firstArg<String>()] as? Boolean) ?: secondArg()
        }
        val app = mockk<Context>(relaxed = true)
        every { app.getSharedPreferences(any(), any()) } returns prefs
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns app

        assertFalse(ScreenRecordSettings.isEnabled(context))
        assertEquals(false, defaultArg)

        // 已写 true 时读得到 true，说明兜底值不会盖掉用户的选择
        store["enabled"] = true
        assertTrue(ScreenRecordSettings.isEnabled(context))
    }

    @Test
    fun `开关能写入也能关回去`() {
        val context = context()

        ScreenRecordSettings.setEnabled(context, true)
        assertTrue(ScreenRecordSettings.isEnabled(context))

        ScreenRecordSettings.setEnabled(context, false)
        assertFalse(ScreenRecordSettings.isEnabled(context))
    }

    /** 只动 enabled 这一个键，别把别的设置的值顺手覆盖掉。 */
    @Test
    fun `写开关只碰 enabled 一个键`() {
        val context = context()
        ScreenRecordSettings.setEnabled(context, true)

        assertEquals(mapOf<String, Any?>("enabled" to true), store)
    }

    @Test
    fun `开关放在自己的 prefs 文件里`() {
        val context = context()
        ScreenRecordSettings.setEnabled(context, true)

        // 独立文件：与同步配置、搜索配置互不干扰
        assertEquals("screen_record_prefs", readFrom)
    }
}
