package com.lingji.app.domain.dream

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * 本地时间水位处理本机记录，服务端 rev 补捞晚到的离线修改。轻量和每日独立记账。
 * 预算未覆盖的晚到条目保留精确版本，不回退水位重算期间的全部笔记。
 */
class DreamProgress(
    private val checkpoint: JsonObject,
    private val inputs: JsonArray,
    private val rev: Long
) {
    val dailyPending get() = checkpoint["dailyPending"]?.asBoolean == true

    fun dailyDone(today: String) = checkpoint["dailyDate"]?.asString == today

    fun window(daily: Boolean, since: Long, until: Long): Window {
        val key = if (daily) "daily" else "light"
        val cursor = checkpoint[key + "Rev"]?.asLong ?: rev
        val late = buildSet {
            fun collect(rows: JsonArray, fresh: Boolean) {
                for (row in rows) {
                    val cols = row.asJsonArray
                    if (fresh && cols[0].asLong <= cursor) continue
                    if (cols[3].asLong <= since) add(cols)
                }
            }
            checkpoint.getAsJsonArray(key + "Late")?.let { collect(it, false) }
            collect(inputs, true)
        }
        return Window(daily, since, until, late)
    }

    inner class Window(
        private val daily: Boolean,
        private val since: Long,
        private val until: Long,
        private val late: Set<JsonArray>
    ) {
        val lowerBound = minOf(since, late.minOfOrNull { it[3].asLong - 1 } ?: since)
        private val versions = late.mapTo(hashSetOf()) { Triple(it[1].asString, it[2].asString, it[3].asLong) }

        fun accepts(item: DreamInputItem) = item.updatedAt > since ||
            Triple(item.table, item.id, item.updatedAt) in versions

        fun advance(nextPendingAt: Long?, today: String): Long {
            val watermark = nextPendingAt?.let { maxOf(since, it - 1) } ?: until
            val key = if (daily) "daily" else "light"
            checkpoint.addProperty(key + "Rev", rev)
            checkpoint.addProperty(key + "Pending", nextPendingAt != null)
            checkpoint.add(key + "Late", JsonArray().apply {
                if (nextPendingAt != null) late.filter { it[3].asLong >= nextPendingAt }.forEach { add(it) }
            })
            if (daily && nextPendingAt == null) {
                checkpoint.addProperty("dailyDate", today)
                checkpoint.addProperty("lightRev", rev)
                checkpoint.remove("lightLate")
                checkpoint.remove("lightPending")
            }
            return watermark
        }
    }
}
