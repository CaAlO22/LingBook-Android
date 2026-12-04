package com.lingji.desktop.data.repository

import com.google.gson.JsonObject
import com.google.gson.JsonParser

object ChangelogRepository {
    data class Entry(val version: String, val date: String, val sections: List<Section>)
    data class Section(val title: String, val items: List<String>)

    fun load(): List<Entry> = runCatching {
        val stream = javaClass.getResourceAsStream("/android-changelog.json") ?: return emptyList()
        stream.bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }
    }.getOrDefault(emptyList())

    internal fun parse(text: String): List<Entry> {
        val root = JsonParser.parseString(text)
        if (!root.isJsonArray) return emptyList()
        return root.asJsonArray.mapNotNull { element ->
            val entry = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val version = entry.text("version").trim()
            val sections = entry.get("sections")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { part ->
                val section = part.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val items = section.get("items")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull {
                    it.takeIf { item -> item.isJsonPrimitive && item.asJsonPrimitive.isString }?.asString?.takeIf(String::isNotBlank)
                }.orEmpty()
                if (items.isEmpty()) null else Section(section.text("title"), items)
            }.orEmpty()
            if (version.isEmpty() || sections.isEmpty()) null else Entry(version, entry.text("date"), sections)
        }
    }

    private fun JsonObject.text(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
}
