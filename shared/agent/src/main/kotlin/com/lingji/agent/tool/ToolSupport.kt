package com.lingji.agent.tool

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject

/**
 * 工具层统一错误码与参数容错。
 * 文案与安卓端保持一致；桌面新增错误码只追加，不改旧值。
 */
object ToolErrorCode {
    const val UNKNOWN_TOOL = "UNKNOWN_TOOL"
    const val MISSING_PARAMETER = "MISSING_PARAMETER"
    const val INVALID_PARAMETER = "INVALID_PARAMETER"
    const val SUBJECT_NOT_FOUND = "SUBJECT_NOT_FOUND"
    const val OBJECT_NOT_FOUND = "OBJECT_NOT_FOUND"
    const val UNSUPPORTED_FOR_SUBJECT_TYPE = "UNSUPPORTED_FOR_SUBJECT_TYPE"
    const val AMBIGUOUS_TITLE = "AMBIGUOUS_TITLE"
    const val SUBJECT_INDEX_OUT_OF_RANGE = "SUBJECT_INDEX_OUT_OF_RANGE"
    const val AMBIGUOUS_MATCH = "AMBIGUOUS_MATCH"
    const val EXECUTION_FAILED = "EXECUTION_FAILED"
    const val ACCESSIBILITY_DISABLED = "ACCESSIBILITY_DISABLED"
    const val SCREEN_CAPTURE_DISABLED = "SCREEN_CAPTURE_DISABLED"
    const val APP_NOT_FOUND = "APP_NOT_FOUND"
    const val MCP_NOT_CONNECTED = "MCP_NOT_CONNECTED"
    const val MCP_CALL_FAILED = "MCP_CALL_FAILED"

    // 桌面平台专用（只增不改）
    const val UIA_UNAVAILABLE = "UIA_UNAVAILABLE"
    const val WINDOW_NOT_FOUND = "WINDOW_NOT_FOUND"
    const val ELEVATED_TARGET = "ELEVATED_TARGET"
}

fun toolError(code: String, message: String, vararg fields: Pair<String, Any?>): String {
    val obj = JsonObject()
    obj.addProperty("code", code)
    obj.addProperty("message", message)
    for ((key, value) in fields) {
        when (value) {
            null -> obj.add(key, JsonNull.INSTANCE)
            is String -> obj.addProperty(key, value)
            is Number -> obj.addProperty(key, value)
            is Boolean -> obj.addProperty(key, value)
            is JsonObject -> obj.add(key, value)
            is JsonArray -> obj.add(key, value)
            else -> obj.addProperty(key, value.toString())
        }
    }
    return "Error: $obj"
}

fun missingParameter(vararg names: String): String = toolError(
    ToolErrorCode.MISSING_PARAMETER,
    "缺少必填参数：${names.joinToString(" / ")}",
    "parameter" to names.joinToString(" / "),
    "suggestion" to "补齐参数后重试"
)

fun objectNotFound(kind: String, id: String): String = toolError(
    ToolErrorCode.OBJECT_NOT_FOUND,
    "$kind 不存在：$id",
    "object_type" to kind,
    "object_id" to id,
    "suggestion" to "先调用对应的 list_* 工具重新获取 id"
)

fun JsonObject.paramString(name: String): String? = runCatching {
    get(name)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString?.trim()?.takeIf { it.isNotEmpty() }
}.getOrNull()

fun JsonObject.paramInt(name: String): Int? = runCatching {
    get(name)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asInt
}.getOrNull()

fun JsonObject.paramBoolean(name: String): Boolean? = runCatching {
    get(name)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asBoolean
}.getOrNull()
