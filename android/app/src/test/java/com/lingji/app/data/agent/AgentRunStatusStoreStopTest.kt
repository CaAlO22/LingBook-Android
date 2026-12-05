package com.lingji.app.data.agent

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 悬浮岛「停止」的转发链路回归。
 *
 * 岛上的停止按钮只能碰到状态仓库（拿不到 ViewModel，也拿不到 runner），
 * 所以停止必须同时走两条路：ViewModel 的取消通道，以及 runner 直接注册的取消回调
 * ——后者保证应用切后台、Activity 已销毁时工作流照样停得下来。
 */
class AgentRunStatusStoreStopTest {

    private val store = AgentRunStatusStore()

    @Test
    fun requestStop_invokesRegisteredWorkflowCanceller() = runTest {
        var cancelled = 0
        store.setWorkflowCanceller { cancelled++ }

        store.requestStop()

        assertEquals(1, cancelled)
    }

    @Test
    fun requestStop_withoutCanceller_stillNotifiesViewModelChannel() = runTest {
        store.setWorkflowCanceller(null)

        store.requestStop()

        // 老路径不能丢：通知栏停止仍然靠 ViewModel 收集这个事件
        assertEquals(Unit, store.stopRequests.first())
    }

    @Test
    fun requestStop_marksWorkflowRunAsStoppedForIsland() = runTest {
        store.syncWorkflow("run-1", running = true, taskName = "点外卖", nodeName = "打开应用")
        assertTrue(store.workflowStatus.value.isRunning)
        var cancelled = 0
        store.setWorkflowCanceller {
            // 真实 runner 取消完会把活动运行摘掉，这里模拟同样的状态回流
            cancelled++
            store.syncWorkflow("run-1", running = false)
        }

        store.requestStop()

        assertEquals(1, cancelled)
        assertEquals(false, store.workflowStatus.value.isRunning)
    }
}
