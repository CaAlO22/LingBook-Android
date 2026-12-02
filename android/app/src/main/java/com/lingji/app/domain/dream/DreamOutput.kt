package com.lingji.app.domain.dream

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.app.domain.memory.MemoryPolicy
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** dream / deep_sleep 模型的结构化产出。所有内容先在内存中校验，再一次性落库。 */
data class DreamOutput(
    val memories: List<DreamMemory> = emptyList(),
    val memoryMaintenance: DreamMemoryMaintenance = DreamMemoryMaintenance(),
    val confirmations: List<String> = emptyList(),
    val passive: DreamSayIdea? = null,
    val chatCandidates: List<DreamSayIdea> = emptyList(),
    val urgent: List<DreamSayIdea> = emptyList(),
    val diary: DreamDiary? = null,
    val habits: List<DreamHabitAction> = emptyList(),
    val profileClues: List<DreamProfileClue> = emptyList(),
    val impressions: List<DreamImpression> = emptyList()
)

data class DreamMemory(val content: String, val category: String)

/** 夜间记忆维护：删除过时/重复条目，或把多条事件压缩成更稳定的一条 preference。 */
data class DreamMemoryMaintenance(
    val deletes: List<DreamMemoryDelete> = emptyList(),
    val updates: List<DreamMemoryUpdate> = emptyList()
)

data class DreamMemoryDelete(val id: String)
data class DreamMemoryUpdate(val id: String, val content: String, val category: String)

/** 习惯写入提案。分数、证据窗口、生命周期与审计均由应用计算。 */
data class DreamHabitAction(
    val action: String,
    val key: String,
    val statement: String?,
    val trigger: Map<String, String>,
    /** 日记日期 yyyy-MM-dd，不是 episode id。 */
    val evidence: List<String>,
    /** merge 提案的目标 key。 */
    val targetKey: String? = null,
    /** 聊天 agent 的用户亲口纠正原文；dream 可不填。 */
    val correctionQuote: String? = null
)

data class DreamProfileClue(val content: String, val evidence: List<String>)
data class DreamImpression(val text: String, val evidence: List<String>)

data class DreamSayIdea(
    val content: String,
    val eventKey: String,
    val score: Int,
    val deliverAt: Long
)

data class DreamDiary(val date: String, val body: String, val summary: String)

object DreamOutputParser {
    private val categories = MemoryPolicy.DREAM_WRITABLE
    private val habitActions = setOf("create", "touch", "revise", "retire", "merge")
    private val dateRegex = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    fun parse(raw: String, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): DreamOutput {
        val json = extractJson(raw)
        val memories = json.array("memories").mapNotNull { element ->
            val obj = element.asJsonObjectOrNull() ?: return@mapNotNull null
            val content = obj.string("content")?.trim()?.take(500) ?: return@mapNotNull null
            // 事件与事实由日记承载，dream 输出的 event/fact 直接丢弃，不落库。
            val category = obj.string("category")?.lowercase()?.takeIf { it in categories } ?: return@mapNotNull null
            DreamMemory(content, category)
        }.distinctBy { it.content }
        val maintenance = json.obj("memory_maintenance")?.let { obj ->
            val deletes = obj.array("delete").take(MemoryPolicy.MAINTAIN_MAX_ACTIONS).mapNotNull { element ->
                val item = element.asJsonObjectOrNull() ?: return@mapNotNull null
                val id = item.string("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                DreamMemoryDelete(id)
            }.distinctBy { it.id }
            val updates = obj.array("update").take(MemoryPolicy.MAINTAIN_MAX_ACTIONS).mapNotNull { element ->
                val item = element.asJsonObjectOrNull() ?: return@mapNotNull null
                val id = item.string("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val content = item.string("content")?.trim()?.take(500)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                // 维护只能改写为 preference，避免把存量 event/fact 又写回新的事件/事实。
                val category = item.string("category")?.lowercase()?.takeIf { it in MemoryPolicy.MAINTAIN_UPDATABLE }
                    ?: return@mapNotNull null
                DreamMemoryUpdate(id, content, category)
            }.distinctBy { it.id }
            DreamMemoryMaintenance(deletes, updates)
        } ?: DreamMemoryMaintenance()
        val confirmations = json.array("confirmations")
            .mapNotNull { it.asStringOrNull()?.trim()?.take(500) }
            .filter { it.isNotEmpty() }
            .distinct()
        val passive = json.obj("passive")?.let { parseIdea(it, now, zone, "passive", defaultDelayMinutes = 0) }
        val chats = json.array("chat_candidates").mapNotNull {
            parseIdea(it.asJsonObjectOrNull() ?: return@mapNotNull null, now, zone, "chat", 120)
        }
        val urgent = json.array("urgent").mapNotNull {
            parseIdea(it.asJsonObjectOrNull() ?: return@mapNotNull null, now, zone, "urgent", 0)
        }
        val diary = json.obj("diary")?.let { obj ->
            val date = obj.string("date")?.trim() ?: return@let null
            val body = obj.string("body")?.trim()?.take(1_200) ?: return@let null
            val summary = obj.string("summary")?.trim()?.take(500) ?: return@let null
            if (!dateRegex.matches(date) || runCatching { LocalDate.parse(date) }.isFailure || body.isEmpty() || summary.isEmpty()) null
            else DreamDiary(date, body, summary)
        }
        val habits = json.array("habits").take(30).mapNotNull { element ->
            val obj = element.asJsonObjectOrNull() ?: return@mapNotNull null
            val action = obj.string("action")?.lowercase()?.takeIf { it in habitActions } ?: return@mapNotNull null
            val key = obj.string("key")?.trim()?.take(120) ?: return@mapNotNull null
            if (key.isEmpty()) return@mapNotNull null
            val statement = obj.string("statement")?.trim()?.take(500)
            val targetKey = obj.string("target_key")?.trim()?.take(120)?.takeIf { it.isNotEmpty() }
            val correctionQuote = obj.string("correction_quote")?.trim()?.take(500)?.takeIf { it.isNotEmpty() }
            val trigger = obj.obj("trigger")?.entrySet()?.associate { (name, value) ->
                name.take(40) to (value.takeIf { it.isJsonPrimitive }?.asString?.take(120) ?: "")
            }?.filterValues { it.isNotBlank() } ?: emptyMap()
            val evidence = obj.array("evidence").mapNotNull { it.asStringOrNull()?.trim() }
                .filter { dateRegex.matches(it) && runCatching { LocalDate.parse(it) }.isSuccess }
                .distinct().take(12)
            if (action in setOf("create", "revise") && statement.isNullOrEmpty()) return@mapNotNull null
            if (action == "merge" && targetKey.isNullOrEmpty()) return@mapNotNull null
            DreamHabitAction(action, key, statement, trigger, evidence, targetKey, correctionQuote)
        }.distinctBy { it.action to it.key to it.targetKey }
        val profileClues = json.array("profile_clues").take(3).mapNotNull { element ->
            val obj = element.asJsonObjectOrNull() ?: return@mapNotNull null
            val content = obj.string("content")?.trim()?.take(500) ?: return@mapNotNull null
            val evidence = obj.evidenceDates()
            if (content.isEmpty() || evidence.isEmpty()) null else DreamProfileClue(content, evidence)
        }.distinctBy { it.content }
        val impressions = json.array("impressions").take(1).mapNotNull { element ->
            val obj = element.asJsonObjectOrNull() ?: return@mapNotNull null
            val text = obj.string("text")?.trim()?.take(280) ?: return@mapNotNull null
            val evidence = obj.evidenceDates()
            if (text.isEmpty() || evidence.isEmpty()) null else DreamImpression(text, evidence)
        }
        return DreamOutput(
            memories = memories,
            memoryMaintenance = maintenance,
            confirmations = confirmations,
            passive = passive,
            chatCandidates = chats,
            urgent = urgent,
            diary = diary,
            habits = habits,
            profileClues = profileClues,
            impressions = impressions
        )
    }

    private fun parseIdea(
        obj: JsonObject,
        now: Long,
        zone: ZoneId,
        prefix: String,
        defaultDelayMinutes: Long
    ): DreamSayIdea? {
        val content = obj.string("content")?.trim()?.take(2_000) ?: return null
        if (content.isEmpty()) return null
        val key = obj.string("event_key")?.trim()?.take(160) ?: hash(content)
        val score = obj.int("score")?.coerceIn(0, 100) ?: if (prefix == "urgent") 100 else 50
        val deliverAt = parseTime(obj.string("deliver_at"), now, zone)
            ?: now + defaultDelayMinutes * 60_000L
        return DreamSayIdea(content, "$prefix:$key", score, deliverAt.coerceAtLeast(now))
    }

    private fun parseTime(value: String?, now: Long, zone: ZoneId): Long? {
        val text = value?.trim() ?: return null
        if (text.equals("now", true) || text == "即刻") return now
        val parsed = runCatching { LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching {
                val date = LocalDate.parse(text)
                date.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
            }.getOrNull()
        return parsed
    }

    private fun extractJson(raw: String): JsonObject {
        val cleaned = raw.trim().removePrefix("```json").removePrefix("```JSON")
            .removePrefix("```").trim().removeSuffix("```").trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) throw IllegalArgumentException("dream 输出不是 JSON 对象")
        return JsonParser.parseString(cleaned.substring(start, end + 1)).asJsonObject
    }

    private fun JsonObject.evidenceDates(): List<String> = array("evidence")
        .mapNotNull { it.asStringOrNull()?.trim() }
        .filter { dateRegex.matches(it) && runCatching { LocalDate.parse(it) }.isSuccess }
        .distinct().take(12)

    private fun hash(content: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(content.toByteArray())
        return bytes.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun JsonObject.array(name: String): List<com.google.gson.JsonElement> =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray?.toList() ?: emptyList()

    private fun JsonObject.obj(name: String): JsonObject? = get(name)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.string(name: String): String? = get(name)?.takeIf { !it.isJsonNull }?.asString
    private fun JsonObject.int(name: String): Int? = get(name)?.takeIf { !it.isJsonNull }?.runCatching { asInt }?.getOrNull()
    private fun com.google.gson.JsonElement.asJsonObjectOrNull(): JsonObject? = takeIf { it.isJsonObject }?.asJsonObject
    private fun com.google.gson.JsonElement.asStringOrNull(): String? = takeIf { it.isJsonPrimitive && asJsonPrimitive.isString }?.asString
}
