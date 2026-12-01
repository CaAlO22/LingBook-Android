package com.lingji.app.data.remote

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lingji.app.data.remote.strategy.RequestStrategyRegistry
import com.lingji.app.domain.model.APIProvider
import com.lingji.app.domain.provider.ProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 供应商账户余额查询。
 *
 * 只负责发请求与错误归一化，接口路径与响应解析都交给 [ProviderRegistry] 里的
 * ProviderConfig（[com.lingji.app.domain.provider.ProviderConfig.balancePath] /
 * [com.lingji.app.domain.provider.ProviderConfig.formatBalance]），
 * 新增支持余额的供应商无需改这里。
 */
@Singleton
class ProviderBalanceService @Inject constructor() {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    suspend fun query(provider: APIProvider, baseUrl: String, apiKey: String): Result<String> =
        withContext(Dispatchers.IO) {
            val config = ProviderRegistry.config(provider)
            val path = config.balancePath
                ?: return@withContext Result.failure(IllegalStateException("该供应商暂不支持余额查询"))
            if (apiKey.isBlank()) {
                return@withContext Result.failure(IllegalStateException("请先填写 API Key"))
            }
            val base = baseUrl.ifBlank { config.defaultBaseUrl }.trimEnd('/')
            runCatching {
                val builder = Request.Builder().url(base + path).get()
                RequestStrategyRegistry.get(provider).applyHeaders(builder, apiKey)
                client.newCall(builder.build()).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        error(parseErrorMessage(body) ?: "查询失败（HTTP ${response.code}）")
                    }
                    val json = runCatching { gson.fromJson(body, JsonObject::class.java) }
                        .getOrNull() ?: error("余额接口返回的不是 JSON")
                    config.formatBalance(json).ifBlank { "余额信息为空" }
                }
            }
        }

    /** 从错误响应里提取可读信息，兼容 OpenAI 风格 `error.message` 与扁平 `message`。 */
    private fun parseErrorMessage(body: String): String? = runCatching {
        val json = gson.fromJson(body, JsonObject::class.java) ?: return@runCatching null
        val error = json.get("error")
        val message = when {
            error == null || error.isJsonNull -> null
            error.isJsonObject -> error.asJsonObject.get("message")?.takeIf { !it.isJsonNull }?.asString
            else -> error.asString
        }
        message ?: json.get("message")?.takeIf { !it.isJsonNull }?.asString
    }.getOrNull()?.takeIf { it.isNotBlank() }
}
