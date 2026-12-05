package com.lingji.core.llm

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.lingji.agent.search.DeepSeekSearchApi
import com.lingji.agent.search.WebSearchGateway
import com.lingji.agent.search.WebSearchOutcome
import com.lingji.agent.search.WebSearchQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 桌面端 DeepSeek Search 网关（OkHttp 实现）。
 *
 * 与安卓 `data/remote/DeepSeekSearchGateway.kt` 保持同一请求形态：
 * `POST https://api.deepseek.com/v1/tools/search` + `Authorization: Bearer <key>`。
 * 构造与解析都走共享层 [DeepSeekSearchApi]，这里只负责发一次请求。
 *
 * 共享层刻意不含 okhttp，所以两端各留一份薄薄的 HTTP 适配（与仓库里
 * LLMService 两端各一份的做法一致）。
 */
class DeepSeekSearchGateway(
    /** Search 接口 Base URL，默认官方；设置里改过 DeepSeek 端点时可一并覆盖。 */
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val client: OkHttpClient = defaultClient()
) : WebSearchGateway {

    override suspend fun search(apiKey: String, query: WebSearchQuery): WebSearchOutcome =
        withContext(Dispatchers.IO) {
            val invalid = DeepSeekSearchApi.validateQuery(query.query)
            if (invalid != null) return@withContext WebSearchOutcome.Failure(invalid)
            val request = Request.Builder()
                .url(resolveEndpoint(baseUrl))
                .post(
                    DeepSeekSearchApi.buildRequestBody(query)
                        .toString()
                        .toRequestBody(JSON_MEDIA_TYPE)
                )
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json")
                .build()

            runCatching { client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val root = parseJson(text)
                if (!response.isSuccessful) {
                    return@use WebSearchOutcome.Failure(
                        message = DeepSeekSearchApi.describeHttpError(
                            response.code,
                            DeepSeekSearchApi.parseErrorMessage(root)
                        ),
                        httpStatus = response.code,
                        retryable = DeepSeekSearchApi.isRetryableStatus(response.code)
                    )
                }
                // 200 也可能带 error 体，先按错误判一遍再取 results。
                DeepSeekSearchApi.parseErrorMessage(root)?.let { error ->
                    return@use WebSearchOutcome.Failure(error, response.code)
                }
                WebSearchOutcome.Success(DeepSeekSearchApi.parseResults(root))
            } }.getOrElse { throwable ->
                if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                WebSearchOutcome.Failure("无法连接 DeepSeek 搜索接口：${throwable.message ?: "网络异常"}")
            }
        }

    override suspend fun probe(apiKey: String): String? {
        // 打一次最小搜索：count=1，只为验证鉴权与接口可用（成功且出结果才计费，约 0.005 元）。
        val outcome = search(
            apiKey,
            WebSearchQuery(query = PROBE_QUERY, count = 1, needContent = false)
        )
        return when (outcome) {
            is WebSearchOutcome.Success -> null
            is WebSearchOutcome.Failure -> outcome.message
        }
    }

    private fun parseJson(text: String): JsonElement? =
        if (text.isBlank()) null else runCatching { JsonParser.parseString(text) }.getOrNull()

    companion object {
        const val DEFAULT_BASE_URL = "https://api.deepseek.com"
        private const val PROBE_QUERY = "DeepSeek"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun resolveEndpoint(baseUrl: String): String {
            val trimmed = baseUrl.trim().ifBlank { DEFAULT_BASE_URL }.trimEnd('/')
            return if (trimmed.endsWith(DeepSeekSearchApi.SEARCH_PATH)) trimmed
            else "$trimmed${DeepSeekSearchApi.SEARCH_PATH}"
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
