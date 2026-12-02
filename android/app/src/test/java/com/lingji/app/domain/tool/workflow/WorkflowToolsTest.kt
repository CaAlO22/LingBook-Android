package com.lingji.app.domain.tool.workflow

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.model.Workflow
import com.lingji.agent.port.WorkflowLauncher
import com.lingji.agent.port.WorkflowRunStore
import com.lingji.agent.port.WorkflowStore
import com.lingji.agent.workflow.WorkflowTools
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowToolsTest {

    @Test
    fun runWorkflow_passesSharedInputAndResolvedImagesToLauncher() = runTest {
        val store = mockk<WorkflowStore>()
        val workflow = Workflow(
            id = "w1",
            name = "签到",
            description = "打开应用签到",
            createdAt = 1L,
            updatedAt = 1L
        )
        coEvery { store.byId("w1") } returns workflow
        val launched = mutableListOf<Triple<String, String, List<String>>>()
        val launcher = object : WorkflowLauncher {
            override suspend fun start(
                workflowId: String,
                input: String,
                inputImages: List<String>,
                announce: Boolean
            ): String {
                launched += Triple(workflowId, input, inputImages)
                return "run1"
            }
        }
        val imageStore = InMemoryImageStore().apply {
            addImages(listOf("data:image/png;base64,img"))
        }
        val tool = WorkflowTools.create(
            store = store,
            runs = mockk<WorkflowRunStore>(),
            launcher = launcher,
            imageStore = imageStore
        ).first { it.name == "run_workflow" }
        val params = JsonObject().apply {
            addProperty("id", "w1")
            addProperty("input", "分享原文")
            add("image_numbers", JsonArray().apply { add(1) })
        }

        val result = tool.execute(params)

        assertTrue(result.contains("\"run_id\":\"run1\""))
        assertEquals(1, launched.size)
        assertEquals("w1", launched[0].first)
        assertEquals("分享原文", launched[0].second)
        assertEquals(listOf("data:image/png;base64,img"), launched[0].third)
    }
}
