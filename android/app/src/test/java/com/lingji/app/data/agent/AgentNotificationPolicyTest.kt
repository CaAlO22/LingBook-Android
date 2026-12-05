package com.lingji.app.data.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通知栏文案与真实状态是否对得上。
 *
 * 回归的原始问题：普通问答（不涉及任何设备操作）时，通知栏也会常驻
 * 「灵记正在操作手机」，让人以为助理一直在操控手机。
 */
class AgentNotificationPolicyTest {

    @Test
    fun plainQaWithoutDeviceToolNeverReportsOperating() {
        // 正在生成回答，但没有任何设备工具在飞
        assertEquals(AgentNotificationMode.Running, AgentNotificationPolicy.decide(true, false))
    }

    @Test
    fun realDeviceOperationReportsOperating() {
        assertEquals(AgentNotificationMode.Operating, AgentNotificationPolicy.decide(true, true))
    }

    @Test
    fun nothingRunningShowsNoNotification() {
        // 运行结束后即使设备计数还没回落，也不应该留下常驻通知
        assertEquals(AgentNotificationMode.None, AgentNotificationPolicy.decide(false, true))
        assertEquals(AgentNotificationMode.None, AgentNotificationPolicy.decide(false, false))
    }

    @Test
    fun screenAndGestureToolsCountAsDeviceOperations() {
        listOf(
            "get_screen", "screenshot", "click", "pre_click", "type_text", "swipe",
            "global_action", "open_app", "open_settings", "dial", "share_text"
        ).forEach {
            assertTrue("$it 应算作操作手机", AgentNotificationPolicy.isDeviceTool(it))
        }
    }

    @Test
    fun noteMemoryAndDelayToolsAreNotDeviceOperations() {
        listOf(
            "list_subjects", "create_subject", "create_page", "append_fragment", "search_notes",
            "recall", "remember", "save_diary", "wait", "run_workflow", "ask_user", "read_note"
        ).forEach {
            assertFalse("$it 不该被算成操作手机", AgentNotificationPolicy.isDeviceTool(it))
        }
    }

    @Test
    fun externalMcpToolsAreNotAssumedToTouchThePhone() {
        assertFalse(AgentNotificationPolicy.isDeviceTool("mcp__filesystem__read_file"))
        assertFalse(AgentNotificationPolicy.isDeviceTool(""))
    }
}

/**
 * 设备操作计数的时间轴：并发在飞、空档期回落、异常与不成对调用都不能把状态卡死。
 */
class DeviceOperationLedgerTest {

    private var now = 1_000_000L
    private val settleMs = 15_000L
    private fun ledger() = DeviceOperationLedger(settleMs = settleMs, clock = { now })

    @Test
    fun operatingFollowsTheToolInFlight() {
        val l = ledger()
        assertFalse(l.isOperating())

        l.begin("get_screen")
        assertTrue(l.isOperating())

        l.end("get_screen")
        // 刚结束仍在空档期内，避免文案在两次点击之间反复跳
        assertTrue(l.isOperating())

        now += settleMs
        assertFalse("空档期过后必须回落为未在操作", l.isOperating())
    }

    @Test
    fun nonDeviceToolsDoNotChangeTheState() {
        val l = ledger()

        l.begin("list_subjects")
        l.begin("wait")
        assertFalse(l.isOperating())
        assertEquals(0, l.inFlightCount)

        l.end("list_subjects")
        l.end("wait")
        assertFalse(l.isOperating())
    }

    @Test
    fun concurrentOperationsOnlySettleAfterTheLastOneEnds() {
        val l = ledger()

        l.begin("get_screen")
        l.begin("screenshot")
        assertEquals(2, l.inFlightCount)

        l.end("get_screen")
        now += settleMs
        // 第一个已结束并超时，但 screenshot 仍在飞，不能说「没在操作」
        assertTrue(l.isOperating())

        l.end("screenshot")
        assertTrue(l.isOperating())
        now += settleMs
        assertFalse(l.isOperating())
    }

    @Test
    fun laterOperationExtendsTheWindowFromItsOwnEnd() {
        val l = ledger()

        l.begin("click")
        l.end("click")
        now += settleMs - 1_000
        l.begin("swipe")
        l.end("swipe")

        now += settleMs - 1_000
        assertTrue("以最后一次操作结束的时间为准", l.isOperating())
        now += 2_000
        assertFalse(l.isOperating())
    }

    @Test
    fun beginInsideTheWindowKeepsOperatingWithoutGap() {
        val l = ledger()

        l.begin("get_screen")
        l.end("get_screen")
        now += 3_000
        l.begin("click")
        assertTrue("空档期内再次操作应无缝续上", l.isOperating())
        assertEquals(Long.MAX_VALUE, l.msUntilSettled())

        l.end("click")
        now += settleMs - 1_000
        assertTrue(l.isOperating())
        now += 1_000
        assertFalse(l.isOperating())
    }

    @Test
    fun unbalancedEndDoesNotGoNegativeOrStick() {
        val l = ledger()

        l.begin("click")
        l.end("click")
        l.end("click")
        l.end("click")
        assertEquals(0, l.inFlightCount)

        now += settleMs
        assertFalse(l.isOperating())

        // 计数被吃掉的话，下一次 begin 就不会再进入操作态
        l.begin("screenshot")
        assertTrue(l.isOperating())
    }

    @Test
    fun resetClearsBothInFlightAndSettleTail() {
        val l = ledger()
        l.begin("click")
        l.begin("get_screen")
        l.end("click")

        l.reset()

        assertFalse(l.isOperating())
        assertEquals(0, l.inFlightCount)
        assertEquals(0L, l.msUntilSettled())
    }

    @Test
    fun msUntilSettledWakesTheFlowBeforeTheWindowExpires() {
        val l = ledger()
        l.begin("swipe")
        l.end("swipe")

        now += 5_000
        assertEquals(settleMs - 5_000, l.msUntilSettled())

        now += settleMs
        assertEquals(0L, l.msUntilSettled())
    }
}

/**
 * 全局 tracker 的状态流：工具执行点与通知侧之间就靠这条流通信。
 * 只验证同步可见的部分，空档期的定时回落由 [DeviceOperationLedgerTest] 覆盖。
 */
class DeviceOperationTrackerTest {

    @org.junit.Before
    fun clearState() = DeviceOperationTracker.reset()

    @Test
    fun tracksOnlyDeviceTools() {
        assertTrue(DeviceOperationTracker.tracks("click"))
        assertFalse(DeviceOperationTracker.tracks("list_subjects"))
    }

    @Test
    fun operatingFlipsWithToolLifecycle() {
        assertFalse(DeviceOperationTracker.operating.value)

        DeviceOperationTracker.begin("get_screen")
        assertTrue(DeviceOperationTracker.operating.value)

        DeviceOperationTracker.end("get_screen")
        assertTrue("刚结束仍在空档期内", DeviceOperationTracker.operating.value)

        DeviceOperationTracker.reset()
        assertFalse("运行结束必须清掉尾巴", DeviceOperationTracker.operating.value)
    }

    @Test
    fun ordinaryQaToolsLeaveOperatingFalse() {
        DeviceOperationTracker.begin("list_subjects")
        DeviceOperationTracker.begin("create_page")
        DeviceOperationTracker.end("list_subjects")
        DeviceOperationTracker.end("create_page")

        assertFalse(DeviceOperationTracker.operating.value)
    }
}
