package com.lingji.app.data.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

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

    @Test
    fun stoppedWorkflow_ignoresLateStream() {
        store.syncWorkflow("run-1", true, "每日签到", "打开应用")
        store.syncWorkflowStream("run-1", "正在思考", "正在操作")

        store.syncWorkflow("run-1", false)
        store.syncWorkflowStream("run-1", "迟到的思考", "迟到的输出")

        assertWorkflowStopped()
    }

    @Test
    fun stoppingOneWorkflow_keepsOtherWorkflowAndItsStream() {
        store.syncWorkflow("run-1", true, "森空岛签到", "打开森空岛")
        store.syncWorkflow("run-2", true, "米游社签到", "打开米游社")
        store.syncWorkflowStream("run-2", "思考", "操作")

        store.syncWorkflow("run-1", false)
        store.syncWorkflowStream("run-1", "", "迟到的输出")
        store.syncWorkflow("unknown", false)

        val status = store.workflowStatus.value
        assertTrue(status.isRunning)
        assertEquals("米游社签到", status.taskName)
        assertEquals("打开米游社", status.nodeName)
        assertEquals("思考", status.reasoningLine)
        assertEquals("操作", status.outputLine)
    }

    @Test
    fun advancingNode_clearsPreviousNodeStream() {
        store.syncWorkflow("run-1", true, "每日签到", "打开应用")
        store.syncWorkflowStream("run-1", "旧思考", "旧输出")

        store.syncWorkflow("run-1", true, "每日签到", "点击签到")

        val status = store.workflowStatus.value
        assertTrue(status.isRunning)
        assertEquals("点击签到", status.nodeName)
        assertEquals("", status.reasoningLine)
        assertEquals("", status.outputLine)
    }

    @Test
    fun streamReadRacingWithStop_cannotRestoreRemovedWorkflow() {
        val gate = UpdateGate()
        val workflows = object : ConcurrentHashMap<String, Any>() {
            override fun get(key: String): Any? {
                val value = super.get(key)
                gate.pauseUpdate()
                return value
            }
        }
        AgentRunStatusStore::class.java.getDeclaredField("activeWorkflows").apply {
            isAccessible = true
            set(store, workflows)
        }
        store.syncWorkflow("run-1", true, "每日签到", "点击签到")

        stopDuringUpdate(gate)

        assertWorkflowStopped()
        assertTrue(workflows.isEmpty())
        store.syncWorkflowStream("run-1", "", "再次迟到的输出")
        assertWorkflowStopped()
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun statusPublicationRacingWithStop_cannotPublishOldRunningSnapshot() {
        val gate = UpdateGate()
        val field = AgentRunStatusStore::class.java.getDeclaredField("_workflowStatus").apply {
            isAccessible = true
        }
        val original = field.get(store) as MutableStateFlow<AgentRunStatusStore.WorkflowStatus>
        val paused = object : MutableStateFlow<AgentRunStatusStore.WorkflowStatus> by original {
            override fun compareAndSet(
                expect: AgentRunStatusStore.WorkflowStatus,
                update: AgentRunStatusStore.WorkflowStatus
            ): Boolean {
                gate.pauseUpdate()
                return original.compareAndSet(expect, update)
            }
        }
        field.set(store, paused)
        store.syncWorkflow("run-1", true, "每日签到", "点击签到")

        stopDuringUpdate(gate)

        assertWorkflowStopped()
    }

    private fun assertWorkflowStopped() {
        val status = store.workflowStatus.value
        assertFalse(status.isRunning)
        assertEquals("", status.nodeName)
        assertEquals("", status.detail)
        assertEquals("", status.reasoningLine)
        assertEquals("", status.outputLine)
    }

    private fun stopDuringUpdate(gate: UpdateGate) {
        val update = FutureTask {
            store.syncWorkflowStream("run-1", "", "迟到的输出")
        }
        val stop = FutureTask { store.syncWorkflow("run-1", false) }
        val updateThread = Thread(update, "workflow-update").apply { isDaemon = true }
        val stopThread = Thread(stop, "workflow-stop").apply { isDaemon = true }
        var stopStarted = false
        updateThread.start()
        try {
            assertTrue("Update did not reach the gate", gate.entered.await(5, TimeUnit.SECONDS))
            stopThread.start()
            stopStarted = true
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            // 旧实现先完成停止；串行化后停止应阻塞在更新持有的锁上。
            while (!stop.isDone && stopThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertTrue("Stop neither finished nor waited for the update", stop.isDone || stopThread.state == Thread.State.BLOCKED)
        } finally {
            gate.release.countDown()
            update.get(5, TimeUnit.SECONDS)
            if (stopStarted) stop.get(5, TimeUnit.SECONDS)
        }
    }

    private class UpdateGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        fun pauseUpdate() {
            if (Thread.currentThread().name != "workflow-update") return
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "Update gate timed out" }
        }
    }
}
