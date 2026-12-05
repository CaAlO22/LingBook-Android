package com.lingji.agent.search

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.tool.Tool
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.buildJsonObject
import com.lingji.agent.tool.missingParameter
import com.lingji.agent.tool.paramInt
import com.lingji.agent.tool.paramString
import com.lingji.agent.tool.toolError

/**
 * 路径二：把 DeepSeek Search 接口包装成模型可调用的 `web_search` 工具。
 *
 * 当前对话的模型不支持 DeepSeek 原生联网工具时由灵记调用它：
 * 模型发起 `web_search` → 灵记调用 `POST https://api.deepseek.com/v1/tools/search`
 * → 结果按编号编排成文本，作为 tool 消息回流给当前模型，等价于一次联网搜索。
 *
 * 计费提醒：Search 接口按成功请求计费（官方文档：每 1000 次成功请求 5 元），
 * 与模型 token 费用相互独立。
 */
class WebSearchTool(
    private val gateway: WebSearchGateway,
    /** 取当前生效的 DeepSeek API Key；由平台决定复用模型配置还是搜索设置里填的。 */
    private val apiKeyProvider: suspend () -> String,
    private val maxResults: Int = DEFAULT_MAX_RESULTS
) : Tool {

    override val name: String = DeepSeekWebSearch.PROXY_TOOL_NAME

    override val description: String =
        "联网搜索最新网页资料。需要实时信息（新闻、价格、版本发布、今天/最近发生的事、你不确定的事实）时调用。" +
            "返回带编号的网页摘要列表，回答时请用 [编号] 标注引用的来源。"

    override val parameters: JsonObject = buildJsonObject {
        "type" to "object"
        "properties" to buildJsonObject {
            "query" to buildJsonObject {
                "type" to "string"
                "description" to
                    "搜索词，${DeepSeekSearchApi.QUERY_MIN_CODEPOINTS}~${DeepSeekSearchApi.QUERY_MAX_CODEPOINTS} 个字符。" +
                    "支持 site:、-词、\"精确短语\"、lang:zh、after:2025-01-01 等语法。"
            }
            "count" to buildJsonObject {
                "type" to "integer"
                "description" to "返回条数 ${DeepSeekSearchApi.COUNT_MIN}~${DeepSeekSearchApi.COUNT_MAX}，默认 $DEFAULT_MAX_RESULTS。"
            }
            "ori_question" to buildJsonObject {
                "type" to "string"
                "description" to "触发本次搜索的用户原始问题（可空），有助于理解搜索意图。"
            }
        }
        "required" to JsonArray().apply { add("query") }
    }

    override suspend fun execute(params: JsonObject): String {
        val query = params.paramString("query")
        if (query.isNullOrBlank()) return missingParameter("query")
        DeepSeekSearchApi.validateQuery(query)?.let { invalid ->
            return toolError(
                ToolErrorCode.INVALID_PARAMETER,
                invalid,
                "tool_name" to name,
                "suggestion" to "把搜索词缩短到 ${DeepSeekSearchApi.QUERY_MAX_CODEPOINTS} 个字符以内"
            )
        }
        val apiKey = runCatching { apiKeyProvider() }.getOrNull().orEmpty()
        if (!WebSearchGate.isWellFormed(apiKey)) {
            return toolError(
                ToolErrorCode.INVALID_PARAMETER,
                "尚未配置可用的 DeepSeek API Key，无法联网搜索",
                "tool_name" to name,
                "suggestion" to "在设置 > 搜索工具里填入 DeepSeek API Key 并通过连接测试"
            )
        }
        // 模型偶尔把条数写成字符串数字，paramInt 取不到时退回字符串解析，仍不合法就用默认值。
        val requestedCount = params.paramInt("count")
            ?: params.get("count")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.toIntOrNull()
        return when (
            val outcome = gateway.search(
                apiKey,
                WebSearchQuery(
                    query = query,
                    oriQuestion = params.paramString("ori_question"),
                    count = requestedCount ?: maxResults
                )
            )
        ) {
            is WebSearchOutcome.Success ->
                DeepSeekSearchApi.formatToolResult(query, outcome.results)

            is WebSearchOutcome.Failure ->
                toolError(
                    ToolErrorCode.EXECUTION_FAILED,
                    outcome.message,
                    "tool_name" to name,
                    "retryable" to outcome.retryable,
                    "suggestion" to if (outcome.retryable) "稍后重试一次" else "不要重复同样的搜索，改用已有信息作答"
                )
        }
    }

    companion object {
        const val DEFAULT_MAX_RESULTS = 5
    }
}
