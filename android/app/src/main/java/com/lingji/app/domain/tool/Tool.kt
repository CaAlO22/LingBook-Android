package com.lingji.app.domain.tool

import com.google.gson.JsonObject

/**
 * Agent 工具协议：单一真源在 shared/agent（com.lingji.agent.tool.Tool）。
 * 本文件仅保留旧包名与 OpenAI 声明转换，工具实现与既有调用方无需改动。
 */
typealias Tool = com.lingji.agent.tool.Tool

/** Convert a Tool to OpenAI function-calling format. */
fun Tool.toOpenAITool(): JsonObject = buildJsonObject {
    "type" to "function"
    "function" to buildJsonObject {
        "name" to name
        "description" to description
        "parameters" to parameters
    }
}
