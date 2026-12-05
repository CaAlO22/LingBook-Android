package com.lingji.app.data.remote

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 更新包断点续传的回归。
 *
 * 旧实现每次都删掉半截文件从头下载，下载中途断网或进程被杀就白下。
 * 新实现把已下载字节留在 ``.part`` 文件里，下次带 ``Range`` 接着下，
 * 并且必须区分三种服务端响应：206 续传、200 整包重发（必须覆盖写）、
 * 416 长度越界（必须清掉重下）。
 */
class UpdateCheckerResumeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var checker: UpdateChecker

    private val storedPrefs = mutableMapOf<String, String>()
    private val editor = mockk<SharedPreferences.Editor>(relaxed = true)
    private val prefs = mockk<SharedPreferences>(relaxed = true)

    private val body = ByteArray(4096) { (it % 251).toByte() }
    private val otherBody = ByteArray(2048) { ((it * 7) % 251).toByte() }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server = MockWebServer()
        server.start()
        cacheDir = tempFolder.newFolder("cache")

        every { prefs.getString(any(), any()) } answers {
            storedPrefs[firstArg<String>()] ?: secondArg<String?>()
        }
        every { prefs.edit() } returns editor
        every { editor.putString(any(), any()) } answers {
            storedPrefs[firstArg<String>()] = secondArg<String>()
            editor
        }
        every { editor.remove(any()) } answers {
            storedPrefs.remove(firstArg<String>())
            editor
        }
        every { editor.commit() } returns true

        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns cacheDir
        every { context.getSharedPreferences(any(), any()) } returns prefs
        checker = UpdateChecker(context)
    }

    @After
    fun tearDown() {
        server.shutdown()
        Dispatchers.resetMain()
    }

    private fun partFile() = File(cacheDir, "lingji-update.apk.part")

    private fun apkFile() = File(cacheDir, "lingji-update.apk")

    /** 只发出前 [prefix] 字节就断开：声明的长度对不上，客户端必然抛 IOException。 */
    private fun truncatedResponse(prefix: Int): MockResponse = MockResponse()
        .setBody(Buffer().write(body, 0, prefix))
        .setHeader("Content-Length", body.size.toString())
        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)

    private fun fullResponse(data: ByteArray = body): MockResponse =
        MockResponse().setBody(Buffer().write(data))

    /** 按请求里的 Range 回 206，只发剩余字节。 */
    private fun partialContent(request: RecordedRequest, data: ByteArray = body): MockResponse {
        val start = request.getHeader("Range")!!
            .removePrefix("bytes=")
            .substringBefore('-')
            .toInt()
        return MockResponse()
            .setResponseCode(206)
            .setHeader("Content-Range", "bytes $start-${data.size - 1}/${data.size}")
            .setBody(Buffer().write(data, start, data.size - start))
    }

    @Test
    fun interruptedDownload_keepsPartialBytes_thenResumesWithRange() = runTest {
        val firstRequest = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (firstRequest.getAndSet(false)) truncatedResponse(1500) else partialContent(request)
        }
        val url = server.url("/update.apk").toString()

        assertNull("下载中断应返回 null", checker.downloadApk(url) {})
        val downloaded = partFile().length()
        assertTrue("已下载字节必须留在 .part 里，实际 $downloaded", downloaded > 0)

        val apk = checker.downloadApk(url) {}
        assertArrayEquals("续传后应拼出完整安装包", body, apk!!.readBytes())
        assertFalse("完成后 .part 应改名为正式 apk", partFile().exists())
        assertTrue(apkFile().exists())

        server.takeRequest()
        assertEquals("bytes=$downloaded-", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun serverIgnoresRange_overwritesPartialFileInsteadOfAppending() = runTest {
        val firstRequest = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (firstRequest.getAndSet(false)) truncatedResponse(1500) else fullResponse()
        }
        val url = server.url("/update.apk").toString()

        assertNull(checker.downloadApk(url) {})
        val downloaded = partFile().length()
        assertTrue(downloaded > 0)

        val apk = checker.downloadApk(url) {}
        // Gitee 的 CDN 就是这种行为：带 Range 也整包重发。接在旧字节后面会拼出坏包。
        assertArrayEquals(body, apk!!.readBytes())
        server.takeRequest()
        assertEquals("bytes=$downloaded-", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun rangeNotSatisfiable_restartsFromScratch() = runTest {
        val firstRequest = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                firstRequest.getAndSet(false) -> truncatedResponse(1500)
                request.getHeader("Range") != null ->
                    MockResponse().setResponseCode(416)
                else -> fullResponse()
            }
        }
        val url = server.url("/update.apk").toString()

        assertNull(checker.downloadApk(url) {})

        val apk = checker.downloadApk(url) {}
        assertArrayEquals(body, apk!!.readBytes())
        assertEquals("中断 + 416 + 整包重下共三次请求", 3, server.requestCount)
        server.takeRequest()
        assertNotNull("第二次应带 Range", server.takeRequest().getHeader("Range"))
        assertNull("重下时不应再带 Range", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun differentUrl_discardsPartialFile() = runTest {
        val firstRequest = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (firstRequest.getAndSet(false)) truncatedResponse(1500) else fullResponse(otherBody)
        }

        assertNull(checker.downloadApk(server.url("/v1.apk").toString()) {})
        assertTrue(partFile().length() > 0)

        val apk = checker.downloadApk(server.url("/v2.apk").toString()) {}
        // 换了版本：旧版本残留的字节不能接到新版本文件头上
        assertArrayEquals(otherBody, apk!!.readBytes())
        server.takeRequest()
        assertNull("换了下载地址就不该续传", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun completeDownload_reportsFullProgress() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = fullResponse()
        }

        val progress = mutableListOf<Int>()
        val apk = checker.downloadApk(server.url("/update.apk").toString()) { progress += it }

        assertArrayEquals(body, apk!!.readBytes())
        assertEquals(100, progress.last())
        assertFalse(partFile().exists())
    }
}
