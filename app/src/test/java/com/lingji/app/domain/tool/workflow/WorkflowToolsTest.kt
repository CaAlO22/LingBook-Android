package com.lingji.app.domain.tool.workflow

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.domain.tool.image.ConversationImageStore
import com.lingji.app.domain.workflow.WorkflowRunner
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowToolsTest {

    @Test
    fun runWorkflow_passesSharedInputAndResolvedImagesToRunner() = runTest {
        val dao = mockk<WorkflowDao>()
        val runner = mockk<WorkflowRunner>()
        val imageStore = ConversationImageStore().apply { addImages(listOf("data:image/png;base64,img")) }
        val workflow = AgentWorkflowEntity(
            id = "w1",
            name = "签到",
            description = "打开应用签到",
            createdAt = 1L,
            updatedAt = 1L
        )
        coEvery { dao.getByIdOnce("w1") } returns workflow
        coEvery {
            runner.start("w1", input = "分享原文", inputImages = listOf("data:image/png;base64,img"), announce = true)
        } returns "run1"
        val tool = WorkflowTools.create(dao, mockk<WorkflowRunDao>(), dagger.Lazy { runner }, imageStore)
            .first { it.name == "run_workflow" }
        val params = JsonObject().apply {
            addProperty("id", "w1")
            addProperty("input", "分享原文")
            add("image_numbers", JsonArray().apply { add(1) })
        }

        val result = tool.execute(params)

        assertTrue(result.contains("\"run_id\":\"run1\""))
        coVerify(exactly = 1) {
            runner.start("w1", input = "分享原文", inputImages = listOf("data:image/png;base64,img"), announce = true)
        }
    }
}
