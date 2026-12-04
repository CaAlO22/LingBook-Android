package com.lingji.desktop.data.remote

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.lingji.core.llm.ApiKeyEnv
import com.lingji.core.model.APIProvider
import com.lingji.core.provider.ProviderRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicReference

/** 只查询供应商公开的账户余额；路径、认证与展示格式复用 core，不推算用量。 */
class ProviderBalanceService(
    private val client: HttpClient = defaultClient,
    private val requestTimeoutMillis: Long = 20_000,
    private val environmentLookup: (String) -> String? = ApiKeyEnv::systemLookup,
) {
    init {
        require(requestTimeoutMillis > 0) { "请求超时必须大于 0" }
        require(client.followRedirects() == HttpClient.Redirect.NEVER) { "余额查询禁止重定向" }
        require(client.connectTimeout().filter { !it.isZero && !it.isNegative }.isPresent) {
            "余额查询必须设置有限的连接超时"
        }
    }

    suspend fun query(provider: APIProvider, baseUrl: String, apiKey: String): Result<String> =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            try {
                val config = ProviderRegistry.config(provider)
                val path = config.balancePath ?: throw QueryFailure("该供应商暂不支持余额查询")
                if (apiKey.isBlank()) throw QueryFailure("请先填写 API Key")
                // 仅在请求时解析，既不改设置，也不递归解析环境变量里的字面值。
                val key = try {
                    ApiKeyEnv.resolve(apiKey, environmentLookup)
                } catch (_: ApiKeyEnv.ResolveException) {
                    throw QueryFailure("API Key 环境变量不存在、为空或引用无效，请检查后重启应用")
                }
                if (key.any { it.isISOControl() }) {
                    throw QueryFailure("API Key 格式无效，请检查是否包含控制字符")
                }
                val base = baseUrl.ifBlank { config.defaultBaseUrl }.trimEnd('/')
                val request = HttpRequest.newBuilder(balanceUri(base, path))
                    .timeout(Duration.ofMillis(requestTimeoutMillis))
                    .header("Accept", "application/json")
                    .header(config.authHeaderName, config.authHeaderPrefix + key)
                    .GET()
                    .build()
                // JDK 请求超时不足以覆盖所有慢响应体；这里限制完整接收过程。
                val body = withTimeoutOrNull(requestTimeoutMillis) { receive(request) }
                    ?: throw QueryFailure(TIMEOUT_MESSAGE)
                val json = try {
                    gson.fromJson(body.toString(Charsets.UTF_8), JsonObject::class.java)
                        ?: throw QueryFailure("余额接口返回的不是有效 JSON 对象")
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw QueryFailure("余额接口返回的不是有效 JSON 对象")
                }
                val text = config.formatBalance(json).ifBlank { "余额信息为空" }
                currentCoroutineContext().ensureActive()
                // 即使成功响应把凭据填进余额字段，也不能让其出现在界面上。
                Result.success(redact(text, apiKey, key))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val cause = unwrap(e)
                if (cause is CancellationException) throw cause
                // 不保留原异常 cause/suppressed：其中可能含响应、Header 或 URL 凭据。
                Result.failure(
                    QueryFailure(
                        when (cause) {
                            is QueryFailure -> cause.message.orEmpty()
                            is HttpTimeoutException -> TIMEOUT_MESSAGE
                            else -> "余额查询失败，请检查网络及接口设置"
                        }
                    )
                )
            }
        }

    private fun balanceUri(base: String, path: String): URI {
        try {
            val uri = URI(base)
            if ((!uri.scheme.equals("http", true) && !uri.scheme.equals("https", true)) ||
                uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
                uri.rawQuery != null || uri.rawFragment != null ||
                (uri.port != -1 && uri.port !in 1..65535)
            ) throw IllegalArgumentException()
            // 与 Android 一致：保留 /v1、自定义前缀，不使用会覆盖路径的 URI.resolve。
            return URI(base + path)
        } catch (_: Exception) {
            throw QueryFailure("余额查询地址无效，请使用不含凭据、查询参数或片段的 HTTP(S) 地址")
        }
    }

    private suspend fun receive(request: HttpRequest): ByteArray = suspendCancellableCoroutine { continuation ->
        if (!continuation.isActive) return@suspendCancellableCoroutine
        val subscriber = AtomicReference<LimitedBodySubscriber?>()
        val future = client.sendAsync(request, HttpResponse.BodyHandler { info ->
            val rejection = when {
                info.statusCode() !in 200..299 -> QueryFailure(httpError(info.statusCode()))
                (info.headers().firstValue("Content-Length").orElse("").toLongOrNull() ?: 0L) > MAX_BODY_BYTES ->
                    QueryFailure(SIZE_MESSAGE)
                else -> null
            }
            LimitedBodySubscriber(rejection).also {
                subscriber.set(it)
                // 取消可能早于响应头到达，不能因此遗漏后创建的订阅。
                if (!continuation.isActive) it.cancel()
            }
        })
        continuation.invokeOnCancellation {
            future.cancel(true)
            subscriber.get()?.cancel()
        }
        future.whenComplete { response, failure ->
            if (failure != null) continuation.resumeWith(Result.failure(failure))
            else continuation.resumeWith(Result.success(response.body()))
        }
    }

    /** 在复制每个网络块之前计数；声明长度和 chunked 响应都受同一上限约束。 */
    private class LimitedBodySubscriber(private val rejection: QueryFailure?) : HttpResponse.BodySubscriber<ByteArray> {
        private val result = CompletableFuture<ByteArray>()
        private val bytes = ByteArrayOutputStream()
        private var subscription: Flow.Subscription? = null
        private var finished = false

        override fun getBody(): CompletionStage<ByteArray> = result

        @Synchronized
        override fun onSubscribe(value: Flow.Subscription) {
            if (subscription != null || finished) {
                value.cancel()
                return
            }
            subscription = value
            if (rejection != null) fail(rejection) else value.request(1)
        }

        @Synchronized
        override fun onNext(items: List<ByteBuffer>) {
            if (finished) return
            for (buffer in items) {
                if (buffer.remaining() > MAX_BODY_BYTES - bytes.size()) {
                    fail(QueryFailure(SIZE_MESSAGE))
                    return
                }
                val chunk = ByteArray(buffer.remaining())
                buffer.get(chunk)
                bytes.write(chunk)
            }
            subscription?.request(1)
        }

        @Synchronized
        override fun onError(throwable: Throwable) {
            if (finished) return
            finished = true
            bytes.reset()
            result.completeExceptionally(throwable)
        }

        @Synchronized
        override fun onComplete() {
            if (finished) return
            finished = true
            result.complete(bytes.toByteArray())
            bytes.reset()
        }

        @Synchronized
        fun cancel() {
            if (finished) return
            finished = true
            subscription?.cancel()
            bytes.reset()
            result.cancel(false)
        }

        private fun fail(failure: QueryFailure) {
            finished = true
            subscription?.cancel()
            bytes.reset()
            result.completeExceptionally(failure)
        }
    }

    private class QueryFailure(message: String) : IOException(message)

    private companion object {
        const val MAX_BODY_BYTES = 1024 * 1024
        const val SIZE_MESSAGE = "余额接口响应超过 1 MiB 限制"
        const val TIMEOUT_MESSAGE = "余额查询超时，请稍后重试"
        val gson = GsonBuilder().setStrictness(Strictness.STRICT).create()
        val defaultClient: HttpClient by lazy {
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()
        }

        fun httpError(status: Int): String {
            val hint = when (status) {
                in 300..399 -> "不允许重定向，请检查接口地址"
                401, 403 -> "请检查 API Key 与账户权限"
                429 -> "请求过于频繁，请稍后重试"
                else -> "余额接口请求失败，请稍后重试"
            }
            // 不透传 error.message/message、Location 或任意服务端文案。
            return "查询失败（HTTP $status）：$hint"
        }

        fun unwrap(error: Throwable): Throwable {
            var current = error
            while (current is CompletionException || current is ExecutionException) {
                current = current.cause ?: break
            }
            return current
        }

        fun redact(text: String, vararg secrets: String): String = secrets
            .flatMap { listOf(it, it.trim()) }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }
            .fold(text) { safe, secret -> safe.replace(secret, "***") }
    }
}
