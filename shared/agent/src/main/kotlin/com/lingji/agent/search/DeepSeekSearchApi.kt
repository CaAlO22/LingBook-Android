package com.lingji.agent.search

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * DeepSeek「网页搜索」接口的纯逻辑：请求体构造、响应解析、上下文编排。
 *
 * 依据官方文档（2026-12 校对）：
 * - 接口：`POST https://api.deepseek.com/v1/tools/search`
 *   鉴权 `Authorization: Bearer <DeepSeek API Key>` + `Content-Type: application/json`
 *   见 https://api-docs.deepseek.com/zh-cn/guides/search/ 与
 *      https://api-docs.deepseek.com/zh-cn/api/search/
 * - 请求字段：`query`(必填, 1~128 个 Unicode 字符, 不能全为空白)、
 *   `count`(可选, 1~50, 默认 10)、`ori_question`(可选, 1~128, 传 null 视为未提供)、
 *   `localization`(可选, 默认 "")、`need_content`(可选, 默认 false)。
 * - 响应：`{"results": [...]}`，无匹配时为空数组。
 * - 错误：OpenAI 兼容格式 `{"error": {message, type, param, code}}`。
 *
 * 这里不发网络请求，安卓与桌面复用同一套构造与解析，单测无需真实网络。
 */
object DeepSeekSearchApi {

    /** Search 接口路径；Base URL 与对话接口同源（https://api.deepseek.com）。 */
    const val SEARCH_PATH = "/v1/tools/search"

    /** 文档约束：query 1~128 个 Unicode 字符。 */
    const val QUERY_MIN_CODEPOINTS = 1
    const val QUERY_MAX_CODEPOINTS = 128

    /** 文档约束：count 1~50，默认 10。 */
    const val COUNT_MIN = 1
    const val COUNT_MAX = 50
    const val COUNT_DEFAULT = 10

    /** 文档约束：ori_question 1~128 个字符。 */
    const val ORI_QUESTION_MAX_CODEPOINTS = 128

    /** 喂给模型的搜索上下文学符预算，避免搜索结果把笔记正文挤出上下文窗口。 */
    const val CONTEXT_BUDGET_CHARS = 6_000

    /** 单条结果正文/摘要的截断长度。 */
    private const val PER_RESULT_MAX_CHARS = 1_200

    /**
     * 构造 Search 接口请求体。
     *
     * 只做「裁剪到合法区间」，不做拒绝：非法 query 由 [validateQuery] 在使用前拦下。
     * `ori_question` 缺失时按文档「传 null 视为未提供」直接省略字段。
     */
    fun buildRequestBody(query: WebSearchQuery): JsonObject {
        val obj = JsonObject()
        obj.addProperty("query", trimCodePoints(query.query, QUERY_MAX_CODEPOINTS))
        obj.addProperty("count", clampCount(query.count))
        val ori = query.oriQuestion?.trim().orEmpty()
        if (ori.isNotEmpty()) {
            obj.addProperty("ori_question", trimCodePoints(ori, ORI_QUESTION_MAX_CODEPOINTS))
        }
        obj.addProperty("need_content", query.needContent)
        return obj
    }

    /**
     * count 落到文档允许的 1~50；非法值收敛到本端请求默认值而不是抛错。
     *
     * 注意这里用 [WebSearchQuery.DEFAULT_COUNT]（5）而不是文档里省略 count 时的
     * [COUNT_DEFAULT]（10）：请求体总会带上 count，本端希望把搜索上下文控制在更小的预算内。
     */
    fun clampCount(count: Int): Int = when {
        count < COUNT_MIN -> WebSearchQuery.DEFAULT_COUNT.coerceIn(COUNT_MIN, COUNT_MAX)
        count > COUNT_MAX -> COUNT_MAX
        else -> count
    }

    /**
     * 校验 query 是否满足接口硬约束。返回 null 表示可用，否则为可直接展示的错误文案。
     *
     * 长度按 Unicode 码点计（与文档「128 个 Unicode 字符」一致），
     * 中文与 emoji 都按 1 个字符算，不能用 String.length（代理对会算 2）。
     */
    fun validateQuery(query: String): String? {
        if (query.isBlank()) return "搜索词不能为空"
        if (countCodePoints(query) > QUERY_MAX_CODEPOINTS) {
            return "搜索词过长（${countCodePoints(query)} 字符），最多 $QUERY_MAX_CODEPOINTS 个字符"
        }
        return null
    }

    /** 解析成功响应里的 `results`；字段缺失或类型异常时逐项跳过，不整体失败。 */
    fun parseResults(root: JsonElement?): List<WebSearchResult> {
        val array = root?.takeIf { it.isJsonObject }?.asJsonObject?.get("results")
            ?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            if (!element.isJsonObject) return@mapNotNull null
            val item = element.asJsonObject
            val url = item.stringValue("url") ?: return@mapNotNull null
            if (url.isBlank()) return@mapNotNull null
            WebSearchResult(
                title = item.stringValue("title").orEmpty(),
                url = url,
                snippet = item.stringValue("snippet").orEmpty(),
                summary = item.stringValue("summary").orEmpty(),
                content = item.stringValue("content").orEmpty(),
                siteName = item.stringValue("site_name"),
                date = item.stringValue("date"),
                rerankScore = item.doubleValue("rerank_score"),
                authority = item.intValue("authority", -1)
            )
        }
    }

    /** 解析 OpenAI 兼容错误体 `{"error": {"message": ...}}`；不是错误响应时返回 null。 */
    fun parseErrorMessage(root: JsonElement?): String? {
        if (root == null || !root.isJsonObject) return null
        val error = root.asJsonObject.get("error") ?: return null
        if (!error.isJsonObject) return error.toString()
        return error.asJsonObject.stringValue("message") ?: error.toString()
    }

    /**
     * 按 HTTP 状态码给出用户可读说明与是否值得重试。
     *
     * 分类依据文档「错误」小节：408/429/5xx 等待后重试；402 先充值；其余 4xx 不改请求不要重试。
     */
    fun describeHttpError(status: Int, bodyDetail: String?): String {
        val detail = bodyDetail?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: ""
        return when (status) {
            400 -> "搜索请求不合法（检查搜索词与参数）$detail"
            401 -> "DeepSeek API Key 无效或未填写，请在设置里重新填写并通过连接测试$detail"
            402 -> "DeepSeek 账号余额不足，Search 接口按成功请求计费，请先充值$detail"
            403 -> "搜索请求被安全策略拒绝$detail"
            404 -> "没有可用的搜索结果$detail"
            408 -> "搜索请求超时，请稍后重试$detail"
            413 -> "搜索请求体过大$detail"
            429 -> "搜索请求过于频繁（账号级 QPS 限制），请稍后重试$detail"
            500 -> "DeepSeek 服务内部错误，请稍后重试$detail"
            504 -> "DeepSeek 下游超时，请稍后重试$detail"
            else -> "搜索失败（HTTP $status）$detail"
        }
    }

    /** 该状态码是否属于「等待后可重试」，供上层决定是否提示重试。 */
    fun isRetryableStatus(status: Int): Boolean =
        status == 408 || status == 429 || status in 500..599

    /**
     * 把搜索结果编排成给模型阅读的上下文块。
     *
     * 优先用 `summary`（官方定位「适用于给模型阅读」），退化到 `content`/`snippet`；
     * 总量受 [CONTEXT_BUDGET_CHARS] 约束，保证不挤掉笔记正文。
     * 无结果时返回空串，调用方据此跳过注入。
     */
    fun formatContext(results: List<WebSearchResult>, budgetChars: Int = CONTEXT_BUDGET_CHARS): String {
        if (results.isEmpty()) return ""
        val out = StringBuilder()
        var used = 0
        for (index in results.indices) {
            val result = results[index]
            val body = listOf(result.summary, result.content, result.snippet)
                .firstOrNull { it.isNotBlank() }
                ?.let { trimCodePoints(it, PER_RESULT_MAX_CHARS) }
                .orEmpty()
            val site = result.siteName?.takeIf { it.isNotBlank() }
            val date = result.date?.takeIf { it.isNotBlank() }?.substringBefore('T')
            val meta = listOfNotNull(site, date).joinToString(" · ").takeIf { it.isNotEmpty() }
            val entry = buildString {
                append("[").append(index + 1).append("] ")
                append(result.title.ifBlank { result.url }).append('\n')
                if (meta != null) append("来源：").append(meta).append('\n')
                append("链接：").append(result.url).append('\n')
                if (body.isNotEmpty()) append(body)
            }
            // 供应商已按相关性排序：超预算就到此为止，
            // 跳过去塞后面的弱结果会让模型读到一堆次要来源、丢掉最相关的那条。
            if (used + entry.length > budgetChars) break
            if (out.isNotEmpty()) out.append("\n\n")
            out.append(entry)
            used += entry.length + 2
        }
        return out.toString()
    }

    /** 组装成工具返回值：搜索说明 + 结果块，供模型直接引用编号。 */
    fun formatToolResult(query: String, results: List<WebSearchResult>): String {
        val context = formatContext(results)
        if (context.isBlank()) {
            return JsonObject().let {
                it.addProperty("query", query)
                it.add("results", JsonArray())
                it.addProperty("message", "没有检索到相关网页")
                it.toString()
            }
        }
        return buildString {
            append("搜索词：").append(query).append('\n')
            append("以下是可引用的网页资料，请在结论中标注来源编号 [n]。\n\n")
            append(context)
        }
    }

    // ── 小工具：gson 取值对 null/类型异常都要容错，避免供应商加字段时解析崩掉 ──

    private fun JsonObject.stringValue(key: String): String? {
        val element = get(key) ?: return null
        if (element.isJsonNull) return null
        return runCatching { element.asString }.getOrNull()
    }

    private fun JsonObject.doubleValue(key: String): Double {
        val element = get(key) ?: return 0.0
        if (element.isJsonNull) return 0.0
        return runCatching { element.asDouble }.getOrDefault(0.0)
    }

    private fun JsonObject.intValue(key: String, fallback: Int): Int {
        val element = get(key) ?: return fallback
        if (element.isJsonNull) return fallback
        return runCatching { element.asInt }.getOrDefault(fallback)
    }

    /** 按 Unicode 码点数计长度（中文/emoji 各算 1）。 */
    fun countCodePoints(text: String): Int = text.codePointCount(0, text.length)

    /** 按码点截断，避免把代理对（emoji）切成半个字符。 */
    fun trimCodePoints(text: String, maxCodePoints: Int): String {
        if (maxCodePoints <= 0) return ""
        if (countCodePoints(text) <= maxCodePoints) return text
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints))
    }
}
