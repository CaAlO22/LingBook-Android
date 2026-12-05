package com.lingji.agent.search

/**
 * 网页搜索的跨端数据契约（单一真源）。
 *
 * 字段对齐 DeepSeek「网页搜索」接口的 `results[]` 项
 * （见 https://api-docs.deepseek.com/zh-cn/api/search/），
 * 平台侧只负责发 HTTP，归一化与展示口径在这里统一。
 */
data class WebSearchResult(
    val title: String,
    val url: String,
    /** 短摘要，官方说明 100～200 字符，适用于前端展现。 */
    val snippet: String = "",
    /** 长摘要，官方说明 600～800 字符，适用于给模型阅读。 */
    val summary: String = "",
    /** 网页正文；`need_content` 为 false 或正文缺失时为空字符串。 */
    val content: String = "",
    val siteName: String? = null,
    /** 发布时间，UTC RFC 3339；未知时为 null。 */
    val date: String? = null,
    /** 排序分数 0～3，>=1.5 为优质结果。 */
    val rerankScore: Double = 0.0,
    /** 权威性 0～4，-1 表示未知。 */
    val authority: Int = -1
)

/** 一次搜索请求的意图；平台网关按此拼装供应商字段。 */
data class WebSearchQuery(
    val query: String,
    /** 触发搜索的用户原始问题，可空；供应商用它更好理解意图。 */
    val oriQuestion: String? = null,
    val count: Int = WebSearchQuery.DEFAULT_COUNT,
    /** 是否要求返回网页正文；默认 false，省带宽也省上下文。 */
    val needContent: Boolean = false
) {
    companion object {
        const val DEFAULT_COUNT = 5
    }
}

/**
 * 搜索出口结果。失败分可重试与不可重试两类：
 * 官方文档明确 408/429/5xx 等待后重试，402 需先充值，其余 4xx 不改请求不要重试。
 */
sealed class WebSearchOutcome {
    data class Success(val results: List<WebSearchResult>) : WebSearchOutcome()

    data class Failure(
        /** 用户可读的中文说明（已带上下文，可直接展示）。 */
        val message: String,
        val httpStatus: Int = 0,
        val retryable: Boolean = false
    ) : WebSearchOutcome()
}

/**
 * 平台实现的搜索网关：安卓与桌面各用本端 OkHttp 发一次
 * `POST https://api.deepseek.com/v1/tools/search`，把响应交给
 * [DeepSeekSearchApi.parseResults] 归一化后返回。
 *
 * 共享层刻意不带 okhttp，以保持 `shared/agent` 纯 Kotlin/JVM（见 shared/agent/README.md）。
 */
interface WebSearchGateway {
    suspend fun search(apiKey: String, query: WebSearchQuery): WebSearchOutcome

    /** 连接与鉴权校验：设置页开启开关前必须跑通。返回 null 表示正常，否则为可读错误。 */
    suspend fun probe(apiKey: String): String?
}
