package com.lingji.core.agent.desktop

import com.lingji.agent.prompt.SystemPromptBuilder
import java.util.Calendar
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 桌面端时间注入回归。
 *
 * dream（写日记 / 后台整理）只有手机端实现，桌面没有对应链路；修「凌晨 4:30 干了这些事」时
 * 只应收紧 dream 的组装，交互链路照旧要把【环境】当前时间给模型——相对时间换算与提醒日期
 * 都依赖它，砍掉会连带把待办/提醒写错。
 */
class DesktopSystemPromptTimeTest {

    /** 2026-12-06 04:30 本地时刻，与手机端 DreamPromptTimePrivacyTest 用同一个样例。 */
    private val runAt: Long = Calendar.getInstance().apply {
        clear()
        set(2026, Calendar.DECEMBER, 6, 4, 30, 0)
    }.timeInMillis

    @Test
    fun globalPromptStillCarriesCurrentTime() {
        val prompt = SystemPromptBuilder.build(
            scope = SystemPromptBuilder.Scope.GLOBAL,
            memories = listOf("profile" to "用户叫小林"),
            assistantEnabled = false,
            device = WindowsDeviceProfile(),
            now = runAt
        )
        assertTrue(
            prompt.contains("【环境】当前时间：2026-12-06 04:30"),
            "桌面普通对话必须保留完整当前时间注入：$prompt"
        )
    }
}
