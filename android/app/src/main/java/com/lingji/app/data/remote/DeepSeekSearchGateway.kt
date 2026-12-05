package com.lingji.app.data.remote

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.lingji.agent.search.DeepSeekSearchApi
import com.lingji.agent.search.WebSearchGateway
import com.lingji.agent.search.WebSearchOutcome
import com.lingji.agent.search.WebSearchQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 安卓端 DeepSeek Search 网关（OkHttp 实现）。
 *
 * 请求形态与桌面 `core/llm/DeepSeekSearchGateway.kt` 完全一致，字段构造与响应解析
 * 都来自共享层 [DeepSeekSearchApi]，本文件只负责发一次 HTTP：
 * `POST https://api.deepseek.com/v1/tools/search` + `Authorization: Bearer <key>`。
 *
 * 不把 okhttp 放进 `shared/agent`：共享层要保持纯 Kotlin/JVM（见 shared/agent/README.md）。
 */
@Singleton
class DeepSeekSearchGateway private constructor(
    /** Search 接口 Base URL；官方文档写死为 https://api.deepseek.com。 */
    private val baseUrl: String,
    private val client: OkHttpClient
) : WebSearchGateway {

    /** Hilt 用的默认实例。 */
    @Inject
    constructor() : this(DEFAULT_BASE_URL, defaultClient())

    /** 测试入口：指向 MockWebServer。 */
    internal constructor(baseUrl: String) : this(baseUrl, defaultClient())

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

            runCatching {
                client.newCall(request).execute().use { response ->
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
                }
            }.getOrElse { throwable ->
                // 协程取消必须向上传播，否则停止后还会继续产生工具调用。
                if (throwable is CancellationException) throw throwable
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
