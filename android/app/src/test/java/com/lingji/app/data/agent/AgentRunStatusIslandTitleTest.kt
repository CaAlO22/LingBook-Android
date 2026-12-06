package com.lingji.app.data.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * 工作流运行时运行岛的文案分工：
 * 当前节点跟在「手机操控中…」后面（标题），正文只留给模型的思考/输出。
 */
class AgentRunStatusIslandTitleTest {

    @Test
    fun titleCarriesCurrentNodeAfterMobileControlLabel() {
        assertEquals(
            "手机操控中… · 【每日签到】中的【打开森空岛】",
            AgentRunStatusStore.islandTitle("每日签到", "打开森空岛")
        )
    }

    @Test
    fun titleDegradesWhenTaskOrNodeMissing() {
        assertEquals("手机操控中…", AgentRunStatusStore.islandTitle("", ""))
        assertEquals("手机操控中… · 【打开森空岛】", AgentRunStatusStore.islandTitle("", "打开森空岛"))
        assertEquals("手机操控中… · 【每日签到】", AgentRunStatusStore.islandTitle("每日签到", ""))
    }

    @Test
    fun workflowStatusKeepsNodeInTitleAndStreamTextInBody() {
        val store = AgentRunStatusStore()
        store.syncWorkflow(
            "run-1",
            running = true,
            taskName = "每日签到",
            nodeName = "打开森空岛",
            detail = "截屏延时 1.2s"
        )
        store.syncWorkflowStream("run-1", reasoningLine = "", outputLine = "Let me proceed.")

        val status = store.workflowAsStatus(store.workflowStatus.value)

        assertNotNull(status)
        assertEquals("手机操控中… · 【每日签到】中的【打开森空岛】", status!!.title)
        assertEquals("Let me proceed.", status.latestLine)
        assertFalse(status.latestLineIsReasoning)
    }

    @Test
    fun bodyFallsBackToStepDetailBeforeAnyStreamText() {
        val store = AgentRunStatusStore()
        store.syncWorkflow(
            "run-1",
            running = true,
            taskName = "每日签到",
            nodeName = "打开森空岛",
            detail = "截屏延时 1.2s"
        )

        val status = store.workflowAsStatus(store.workflowStatus.value)

        assertNotNull(status)
        assertEquals("截屏延时 1.2s", status!!.latestLine)
    }
}
