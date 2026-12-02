package com.lingji.app.data.remote

import com.google.gson.JsonObject
import com.lingji.agent.loop.withWorkflowRequestContext
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeAgentServiceWorkflowInputTest {

    @Test
    fun runWorkflowWithoutInput_inheritsCurrentRequestAndImages() {
        val params = JsonObject().apply { addProperty("name", "签到") }

        params.withWorkflowRequestContext("分享的原始内容", listOf(3, 4))

        assertEquals("分享的原始内容", params.get("input").asString)
        assertEquals(listOf(3, 4), params.getAsJsonArray("image_numbers").map { it.asInt })
    }

    @Test
    fun runWorkflowWithExplicitInput_keepsAgentSelection() {
        val params = JsonObject().apply {
            addProperty("input", "只处理这个字段")
            add("image_numbers", com.google.gson.JsonArray().apply { add(1) })
        }

        params.withWorkflowRequestContext("完整分享内容", listOf(1, 2))

        assertEquals("只处理这个字段", params.get("input").asString)
        assertEquals(1, params.getAsJsonArray("image_numbers").size())
    }
}
