package com.lingji.app.domain.tool.memory

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.dream.HabitMaintenance
import com.lingji.app.domain.dream.DreamHabitAction
import com.lingji.app.domain.dream.HabitIdentityCandidate
import com.lingji.app.domain.dream.HabitProposalError
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.missingParameter
import com.lingji.app.domain.tool.paramInt
import com.lingji.app.domain.tool.paramString
import com.lingji.app.domain.tool.toolError

/** 习惯只服务显式查询与用户亲口纠正；create/touch 永不暴露给聊天 agent。 */
object HabitTools {
    fun create(dao: HabitDao, maintenance: HabitMaintenance): List<Tool> = listOf(
        SearchHabits(dao),
        ReviseHabit(dao, maintenance),
        RetireHabit(dao, maintenance)
    )

    private class SearchHabits(private val dao: HabitDao) : Tool {
        override val name = "search_habits"
        override val description =
            "按关键词显式查询用户的生活习惯，可包含已归档条目。只在用户明确问起习惯、或需要定位要纠正的条目时使用；" +
                "不要用它代替 dream 的身份闸门，也不要为了聊天主动扫描习惯库。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "query" to buildJsonObject {
                    "type" to "string"
                    "description" to "自然语言关键词，如「咖啡」「晚上看书」"
                }
                "include_archived" to buildJsonObject {
                    "type" to "boolean"
                    "description" to "是否包含归档条目，默认 false"
                }
                "limit" to buildJsonObject {
                    "type" to "integer"
                    "description" to "最多返回条数，默认 5，最大 20"
                }
            }
            "required" to buildJsonArray { +"query" }
        }

        override suspend fun execute(params: JsonObject): String {
            val query = params.paramString("query")?.trim().orEmpty()
            if (query.isEmpty()) return missingParameter("query")
            val includeArchived = params.get("include_archived")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
            val limit = (params.paramInt("limit") ?: 5).coerceIn(1, 20)
            val grams = query.filterNot { it.isWhitespace() }.windowed(2, partialWindows = true).toSet()
            val results = dao.getAllOnce()
                .filter { includeArchived || it.status == "active" }
                .mapNotNull { habit ->
                    val haystack = "${habit.key} ${habit.statement}"
                    var score = grams.count { it in haystack }
                    if (query in haystack) score += 5
                    if (score > 0) habit to score else null
                }
                .sortedWith(compareByDescending<Pair<com.lingji.app.data.db.entities.HabitEntity, Int>> { it.second }
                    .thenByDescending { it.first.score })
                .take(limit)
            return buildJsonObject {
                "results" to buildJsonArray {
                    results.forEach { (habit, _) -> +habitJson(habit) }
                }
                "count" to results.size
            }.toString()
        }
    }

    private class ReviseHabit(
        private val dao: HabitDao,
        private val maintenance: HabitMaintenance
    ) : Tool {
        override val name = "revise_habit"
        override val description =
            "修改已有习惯的措辞或触发条件，分数与证据保留。只有在用户亲口纠正某条习惯时才能调用；" +
                "必须原样提供 correction_quote。不要用本工具新建习惯、加分或替用户解释性格。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "key" to buildJsonObject {
                    "type" to "string"
                    "description" to "要修改的习惯稳定 key，来自 search_habits 或提示词中的习惯"
                }
                "statement" to buildJsonObject {
                    "type" to "string"
                    "description" to "修订后的第三人称可观察行为短句"
                }
                "trigger" to buildJsonObject {
                    "type" to "object"
                    "description" to "可选，修订后的触发条件；不传则保留原值"
                }
                "correction_quote" to buildJsonObject {
                    "type" to "string"
                    "description" to "用户亲口表达纠正的原句，不能由 agent 自拟"
                }
            }
            "required" to buildJsonArray { +"key"; +"statement"; +"correction_quote" }
        }

        override suspend fun execute(params: JsonObject): String {
            val key = params.paramString("key")?.trim() ?: return missingParameter("key")
            val statement = params.paramString("statement")?.trim() ?: return missingParameter("statement")
            val quote = params.paramString("correction_quote")?.trim() ?: return missingParameter("correction_quote")
            if (dao.getByKey(key) == null) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "习惯 key 不存在：$key",
                    "parameter" to "key",
                    "suggestion" to "先用 search_habits 找到真实 key"
                )
            }
            val trigger = params.get("trigger")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()
                ?.associate { (name, value) -> name to if (value.isJsonPrimitive) value.asString else value.toString() }
                ?.filterValues { it.isNotBlank() }.orEmpty()
            val result = maintenance.applyUserCorrection(
                DreamHabitAction("revise", key, statement, trigger, emptyList(), correctionQuote = quote),
                quote
            )
            return correctionResult(key, result.applied, result.errors)
        }
    }

    private class RetireHabit(
        private val dao: HabitDao,
        private val maintenance: HabitMaintenance
    ) : Tool {
        override val name = "retire_habit"
        override val description =
            "立即归档已有习惯，但保留历史与审计。只有在用户亲口说某条习惯不对、不再适用或要求停止时才能调用；" +
                "必须原样提供 correction_quote。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "key" to buildJsonObject {
                    "type" to "string"
                    "description" to "要退役的习惯稳定 key，来自 search_habits 或提示词中的习惯"
                }
                "correction_quote" to buildJsonObject {
                    "type" to "string"
                    "description" to "用户亲口表达纠正或要求退役的原句"
                }
            }
            "required" to buildJsonArray { +"key"; +"correction_quote" }
        }

        override suspend fun execute(params: JsonObject): String {
            val key = params.paramString("key")?.trim() ?: return missingParameter("key")
            val quote = params.paramString("correction_quote")?.trim() ?: return missingParameter("correction_quote")
            if (dao.getByKey(key) == null) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "习惯 key 不存在：$key",
                    "parameter" to "key",
                    "suggestion" to "先用 search_habits 找到真实 key"
                )
            }
            val result = maintenance.applyUserCorrection(
                DreamHabitAction("retire", key, null, emptyMap(), emptyList(), correctionQuote = quote),
                quote
            )
            return correctionResult(key, result.applied, result.errors)
        }
    }

    private fun correctionResult(
        key: String,
        applied: Int,
        errors: List<HabitProposalError>
    ): String {
        if (errors.isNotEmpty()) {
            return buildJsonObject {
                "ok" to false
                "errors" to buildJsonArray { errors.forEach { +errorJson(it) } }
            }.toString()
        }
        return buildJsonObject {
            "ok" to true
            "key" to key
            "applied" to applied
        }.toString()
    }

    private fun errorJson(error: HabitProposalError): JsonObject = buildJsonObject {
        "code" to error.code
        "message" to error.message
        "suggestion" to error.suggestion
        "candidates" to buildJsonArray {
            error.candidates.forEach { candidate ->
                +buildJsonObject {
                    "key" to candidate.key
                    "statement" to candidate.statement
                    "status" to candidate.status
                }
            }
        }
    }

    private fun habitJson(habit: com.lingji.app.data.db.entities.HabitEntity): JsonObject = buildJsonObject {
        "key" to habit.key
        "statement" to habit.statement
        "trigger" to runCatching {
            Gson().fromJson(habit.triggerJson, Map::class.java) ?: emptyMap<String, String>()
        }.getOrDefault(emptyMap())
        "score" to habit.score
        "support_days" to habit.supportDays
        "first_seen" to habit.firstSeen
        "last_seen" to habit.lastSeen
        "status" to habit.status
        "evidence" to runCatching {
            Gson().fromJson(habit.evidenceJson, Array<String>::class.java)?.toList() ?: emptyList<String>()
        }.getOrDefault(emptyList())
        "needs_recheck" to habit.needsRecheck
    }
}
