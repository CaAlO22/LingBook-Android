package com.lingji.agent.tool

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * 轻量 JSON schema 构建 DSL。共享层与安卓端保持同一实现语义，
 * 避免两套 builder 对 key/value 的处理出现漂移。
 */
class JsonObjectBuilder {
    private val json = JsonObject()

    infix fun String.to(value: Any?) {
        when (value) {
            null -> json.add(this, com.google.gson.JsonNull.INSTANCE)
            is String -> json.addProperty(this, value)
            is Number -> json.addProperty(this, value)
            is Boolean -> json.addProperty(this, value)
            is JsonObject -> json.add(this, value)
            is JsonArray -> json.add(this, value)
            else -> json.addProperty(this, value.toString())
        }
    }

    fun build(): JsonObject = json
}

class JsonArrayBuilder {
    private val json = JsonArray()

    operator fun String.unaryPlus() {
        json.add(this)
    }

    operator fun Number.unaryPlus() {
        json.add(this)
    }

    operator fun Boolean.unaryPlus() {
        json.add(this)
    }

    operator fun JsonObject.unaryPlus() {
        json.add(this)
    }

    fun build(): JsonArray = json
}

fun buildJsonObject(block: JsonObjectBuilder.() -> Unit): JsonObject =
    JsonObjectBuilder().apply(block).build()

fun buildJsonArray(block: JsonArrayBuilder.() -> Unit): JsonArray =
    JsonArrayBuilder().apply(block).build()
