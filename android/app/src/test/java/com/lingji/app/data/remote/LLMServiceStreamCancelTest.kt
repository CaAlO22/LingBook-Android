package com.lingji.app.data.remote

import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.APIProvider
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Call
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis

/**
 * 「点了停止却没停下来」的回归。
 *
 * Bug 2 现场：工作流正在跑一个 45 秒的长流式回合，用户点 AI 岛的「停止」，
 * 协程确实被取消了，但 [okhttp3.Call.execute] 是阻塞调用、不响应协程取消，
 * 于是这一轮要一直读到流结束才落终态（模拟器实测 46 秒；生产上限是 readTimeout 120 秒）。
 * 修复分两层：每读一行前检查取消状态（[HttpCancelBridge]），以及看门狗在取消那一刻
 * 直接关掉连接（[executeCancellable]）——后者连「一个字节都还没收到」的等待也能立刻断开。
 */
class LLMServiceStreamCancelTest {

    private val call = mockk<Call>(relaxed = true)

    /** 调用还在飞：桥什么都不做，不能把好端端的连接掐了。 */
    @Test
    fun activeJob_leavesConnectionAlone() {
        val job = Job()
        val bridge = HttpCancelBridge(job, call)

        bridge.ensureStreamAlive()

        assertFalse(bridge.cancelled)
        verify(exactly = 0) { call.cancel() }
    }

    /** 调用方已取消：关掉这次请求，并抛 CancellationException，让上层按「用户终止」收尾。 */
    @Test
    fun cancelledJob_closesConnectionAndReportsCancellation() {
        val job = Job()
        job.cancel()
        val bridge = HttpCancelBridge(job, call)

        val thrown = runCatching { bridge.ensureStreamAlive() }.exceptionOrNull()

        assertTrue("期望 CancellationException，实际 $thrown", thrown is CancellationException)
        assertTrue(bridge.cancelled)
        verify(exactly = 1) { call.cancel() }
    }

    /** 拿不到调用方 Job（非协程上下文直接调用）时不能误伤：继续正常读流。 */
    @Test
    fun missingJob_isANoOp() {
        val bridge = HttpCancelBridge(null, call)

        bridge.ensureStreamAlive()

        assertFalse(bridge.cancelled)
        verify(exactly = 0) { call.cancel() }
    }

    /**
     * 核心回归：流还在一 tok 一 tok 地吐，取消必须立刻生效，而不是等本轮流结束。
     * 3.3.0 在这里会一直读到 20 秒的流跑完才落 aborted。
     */
    @Test
    fun cancelDuringStreaming_abortsWithinOneChunk() {
        val server = SseStub(chunkCount = 200, chunkIntervalMs = 100L)
        try {
            val tokens = AtomicInteger()
            val scope = CoroutineScope(Dispatchers.IO)
            val job = scope.launch {
                runCatching {
                    LLMService().streamGenerate(
                        "讲个长故事",
                        server.settings(),
                        onToken = { tokens.incrementAndGet() }
                    )
                }
            }
            awaitUntil(6_000) { tokens.get() >= 3 }
            assertTrue("桩没有正常送出 token", tokens.get() >= 3)

            val waitMs = measureTimeMillis {
                job.cancel()
                awaitCompletion(job)
            }
            assertTrue("取消后等了 ${waitMs}ms 才结束，说明连接没被掐断", waitMs < 2_000)

            // 结束之后不再继续收 token
            val seenAtCancel = tokens.get()
            Thread.sleep(400)
            assertEquals(seenAtCancel, tokens.get())
            scope.cancel()
        } finally {
            server.close()
        }
    }

    /**
     * 更狠的一种：连接建好但服务器一个字节都还没发（首 token 之前模型在想）。
     * 这时读循环根本没有机会做取消检查，只有看门狗能把 socket 关掉。
     */
    @Test
    fun cancelBeforeFirstByte_abortsImmediately() {
        val server = SseStub(chunkCount = 0, chunkIntervalMs = 0L, firstByteDelayMs = 15_000L)
        try {
            val scope = CoroutineScope(Dispatchers.IO)
            val elapsed = measureTimeMillis {
                val job = scope.launch {
                    runCatching {
                        LLMService().streamGenerate(
                            "等很久的那种",
                            server.settings(),
                            onToken = { }
                        )
                    }
                }
                Thread.sleep(700)
                job.cancel()
                awaitCompletion(job)
            }
            assertTrue("取消后 ${elapsed}ms 才结束，说明连接没被掐断", elapsed < 2_000)
            scope.cancel()
        } finally {
            server.close()
        }
    }

    /** 没取消就该正常读完：证明桩本身是通的，测试不是因为超时或报错提前收场。 */
    @Test
    fun withoutCancel_streamCompletes() {
        val server = SseStub(chunkCount = 6, chunkIntervalMs = 40L)
        try {
            val scope = CoroutineScope(Dispatchers.IO)
            val result = AtomicReference<String>()
            val received = AtomicInteger()
            val job = scope.launch {
                result.set(
                    runCatching {
                        LLMService().streamGenerate(
                            "短回答",
                            server.settings(),
                            onToken = { received.incrementAndGet() }
                        )
                    }.getOrElse { "error:$it" }
                )
            }
            awaitCompletion(job)
            assertEquals("收到 6 个 token 才能比对正文，实际 ${received.get()}", 6, received.get())
            assertEquals("tok0tok1tok2tok3tok4tok5", result.get())
            scope.cancel()
        } finally {
            server.close()
        }
    }

    /** 等条件成立，最多等 [timeoutMs]；轮询而不是共享流，避免和取消时机纠缠。 */
    private fun awaitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
    }

    /** 等这个 Job 结束；被取消的 Job 会立刻结束。 */
    private fun awaitCompletion(job: Job) {
        val lock = Object()
        val done = AtomicBoolean(false)
        job.invokeOnCompletion {
            synchronized(lock) {
                done.set(true)
                lock.notifyAll()
            }
        }
        synchronized(lock) {
            while (!done.get()) lock.wait(10_000)
        }
    }

    /** 只装一个字符串，省掉再引一个依赖。 */
    private class AtomicReference<T> @JvmOverloads constructor(@Volatile private var value: T? = null) {
        fun set(newValue: T) {
            value = newValue
        }

        fun get(): T? = value
    }

    /**
     * 最小 SSE 桩：chunked 传输、按节拍吐 token，用来模拟一个「还在跑」的长回合。
     * Android 单元测试的 classpath 里没有 MockWebServer，这里自己手写分块编码。
     */
    private class SseStub(
        private val chunkCount: Int,
        private val chunkIntervalMs: Long,
        private val firstByteDelayMs: Long = 0L
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val port = socket.localPort

        fun settings(): AISettings = AISettings(
            provider = APIProvider.OPENAI,
            baseUrl = "http://127.0.0.1:$port/v1",
            apiKey = "stub-key",
            modelName = "stub-model"
        )

        init {
            thread(isDaemon = true, name = "sse-stub-accept") {
                while (!socket.isClosed) {
                    val conn = try {
                        socket.accept()
                    } catch (_: Exception) {
                        return@thread
                    }
                    thread(isDaemon = true, name = "sse-stub-conn") { serve(conn) }
                }
            }
        }

        private fun serve(conn: Socket) {
            runCatching {
                // 只读请求头，不能 close：close 输入流会把整个 socket 一起关掉
                val input = conn.getInputStream().bufferedReader()
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                }
                if (firstByteDelayMs > 0L) Thread.sleep(firstByteDelayMs)
                val out = conn.getOutputStream()
                out.write(
                    (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/event-stream\r\n" +
                            "Cache-Control: no-cache\r\n" +
                            "Connection: close\r\n" +
                            "Transfer-Encoding: chunked\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                )
                out.flush()
                repeat(chunkCount) { index ->
                    // 每块内容不同：LLMService.sanitizeOutput 会把「前后两半完全一样」的
                    // 正文当重复输出裁掉一半，用同一个 token 会让断言看起来像丢帧
                    writeChunk(
                        out,
                        "data: {\"choices\":[{\"delta\":{\"content\":\"tok$index\"}}]}\n\n"
                    )
                    out.flush()
                    if (chunkIntervalMs > 0L) Thread.sleep(chunkIntervalMs)
                }
                writeChunk(out, "data: [DONE]\n\n")
                // chunked 必须有零长终止块，否则客户端会当成截断（EOFException）
                out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            }
            // 客户端取消后这里写不出去，正说明连接真的被关掉了
            runCatching { conn.close() }
        }

        private fun writeChunk(out: OutputStream, text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            out.write("%x\r\n".format(bytes.size).toByteArray(Charsets.US_ASCII))
            out.write(bytes)
            out.write("\r\n".toByteArray(Charsets.US_ASCII))
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }
}
