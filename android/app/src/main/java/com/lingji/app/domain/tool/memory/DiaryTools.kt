package com.lingji.app.domain.tool.memory

import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.paramInt
import com.lingji.app.domain.tool.paramString

/** 日记只读查询；不提供修改人格、底线或环境提示词的能力。 */
object DiaryTools {
    fun create(dao: DiaryDao): List<Tool> = listOf(QueryDiary(dao))

    private class QueryDiary(private val dao: DiaryDao) : Tool {
        override val name = "query_diary"
        override val description =
            "按日期或关键词查询灵记的日记。date 用 yyyy-MM-dd；keyword 可匹配正文或一句话总结。" +
                "用户问起过去的日记、某天发生了什么或需要日记细节时使用。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "date" to buildJsonObject {
                    "type" to "string"
                    "description" to "可选，精确日期 yyyy-MM-dd"
                }
                "keyword" to buildJsonObject {
                    "type" to "string"
                    "description" to "可选，正文或总结关键词"
                }
                "limit" to buildJsonObject {
                    "type" to "integer"
                    "description" to "最多返回条数，默认 10，最大 50"
                }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val date = params.paramString("date")?.trim()?.takeIf { it.isNotEmpty() }
            val keyword = params.paramString("keyword")?.trim()?.takeIf { it.isNotEmpty() }
            val limit = (params.paramInt("limit") ?: 10).coerceIn(1, 50)
            val results = dao.query(date, keyword).take(limit)
            return buildJsonObject {
                "results" to buildJsonArray {
                    results.forEach { entry ->
                        +buildJsonObject {
                            "id" to entry.id
                            "date" to entry.date
                            "body" to entry.body
                            "summary" to entry.summary
                            "updated_at" to entry.updatedAt
                        }
                    }
                }
                "count" to results.size
            }.toString()
        }
    }
}
