package com.lingji.agent.tool

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * Agent 工具协议（单一真源）。
 * 安卓与桌面实现同名工具、相同参数与返回 JSON；循环只依赖本接口。
 */
interface Tool {
    val name: String
    val description: String
    val parameters: JsonObject

    suspend fun execute(params: JsonObject): String
}

/** Convert a Tool to OpenAI function-calling format. */
fun Tool.toOpenAITool(): JsonObject = buildJsonObject {
    "type" to "function"
    "function" to buildJsonObject {
        "name" to name
        "description" to description
        "parameters" to parameters
    }
}

/** 把一组工具声明组装为 OpenAI tools 数组。 */
fun Iterable<Tool>.toOpenAITools(): JsonArray = JsonArray().apply {
    this@toOpenAITools.forEach { add(it.toOpenAITool()) }
}
