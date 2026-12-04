package com.lingji.app.ui.chat.html

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.lingji.app.ui.components.BitmapRelease
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import kotlin.coroutines.resume

/**
 * 内联快照管线：后台 WebView 离屏渲染一次 → 截图 Bitmap → 气泡内只显示图片。
 * 内联层因此零嵌套滚动冲突、零 LazyColumn 回收成本；交互只在点开全屏 sheet 时发生。
 *
 * 快照失效 key = (html 内容 hash, 宽度 px, 主题)：折叠屏内外屏/分屏宽度变化、
 * 主题切换时自动重渲染。渲染串行化（Mutex），同一时刻至多一个离屏 WebView。
 */
object HtmlSnapshotRenderer {

    private const val MAX_CACHE_BYTES = 16 * 1024 * 1024
    private const val RENDER_TIMEOUT_MS = 6_000L
    private const val FRAME_TIMEOUT_MS = 1_000L
    private const val MAX_HEIGHT_PX = 4096

    // 故意**不**重写 entryRemoved 去 recycle：被淘汰的快照可能正被某个气泡的绘制帧引用，
    // 而且 API 26+ 的位图像素在 native 内存、由 finalizer 释放。这里只丢引用，不碰位图本体。
    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // 快照尺寸单独存一份：Bitmap 被 LRU 淘汰后，气泡仍能按原高度占位，
    // 避免重新渲染期间高度塌陷引起列表跳变。
    private val sizeCache = object : LruCache<String, IntArray>(64) {
        override fun sizeOf(key: String, value: IntArray): Int = 1
    }
    private val renderMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    fun cacheKey(html: String, widthPx: Int, theme: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(html.toByteArray())
        val hash = digest.joinToString("") { "%02x".format(it) }.take(32)
        return "$hash|$widthPx|$theme"
    }

    fun cached(key: String): Bitmap? = cache.get(key)

    /** 返回已渲染快照的像素尺寸（宽, 高）；缓存被淘汰后仍可用。 */
    fun sizeOf(key: String): IntArray? = sizeCache.get(key)

    /** 渲染失败返回 null；调用方展示失败卡片并可重试。 */
    suspend fun render(context: Context, html: String, widthPx: Int, backgroundCss: String, foregroundCss: String): Bitmap? {
        if (widthPx <= 0) return null
        val wrapped = HtmlSandbox.wrapHtml(html, backgroundCss, foregroundCss, withBridge = true)
        return renderMutex.withLock {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val appContext = context.applicationContext
                    val host = context.findActivity()?.window?.decorView as? ViewGroup
                    val webView = WebView(appContext)
                    var settled = false
                    var cleaned = false
                    var readyReceived = false
                    var timeout: Runnable? = null
                    var capture: Runnable? = null

                    fun cleanup() {
                        if (cleaned) return
                        cleaned = true
                        timeout?.let { mainHandler.removeCallbacks(it) }
                        timeout = null
                        capture?.let { host?.removeCallbacks(it) }
                        capture = null
                        if (webView.parent is ViewGroup) {
                            (webView.parent as ViewGroup).removeView(webView)
                        }
                        webView.destroy()
                    }

                    fun finish(bitmap: Bitmap?) {
                        // 清理不依赖 settled：取消发生在 onReady 后的等帧阶段也必须销毁 WebView。
                        cleanup()
                        if (settled) return
                        settled = true
                        if (cont.isActive) cont.resume(bitmap)
                    }

                    val renderTimeout = Runnable { finish(null) }
                    timeout = renderTimeout
                    mainHandler.postDelayed(renderTimeout, RENDER_TIMEOUT_MS)
                    cont.invokeOnCancellation {
                        mainHandler.post { finish(null) }
                    }
                    runCatching {
                        HtmlSandbox.configure(webView, appContext)
                        // 软件层渲染：避免离屏 WebView 的 GPU 内容无法写入 Bitmap。
                        webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        val density = appContext.resources.displayMetrics.density
                        webView.addJavascriptInterface(object {
                            @JavascriptInterface
                            fun onReady(cssHeight: Int) {
                                mainHandler.post {
                                    if (settled || cleaned || readyReceived) return@post
                                    readyReceived = true
                                    timeout?.let { mainHandler.removeCallbacks(it) }
                                    timeout = null
                                    val captureFrame = Runnable {
                                        capture = null
                                        if (settled || cleaned) return@Runnable
                                        val bitmap = runCatching {
                                            val heightPx = ((cssHeight.coerceAtLeast(1)) * density).toInt()
                                                .coerceAtMost(MAX_HEIGHT_PX)
                                            // WebView 完全离窗时页面宽度/高度计算不可靠（图表会被压成 16px）。
                                            // 在加载前先以离屏尺寸挂到 Activity decorView，保证视口和 Chart.js 布局正确。
                                            webView.measure(
                                                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                                                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                                            )
                                            webView.layout(0, 0, widthPx, heightPx)
                                            val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
                                            webView.draw(Canvas(bmp))
                                            bmp
                                        }.getOrNull()
                                        finish(bitmap)
                                    }
                                    capture = captureFrame
                                    // onReady 后单独限时等待动画帧，避免宿主永不下帧时泄漏 WebView/Mutex。
                                    val frameTimeout = Runnable { finish(null) }
                                    timeout = frameTimeout
                                    mainHandler.postDelayed(frameTimeout, FRAME_TIMEOUT_MS)
                                    if (host != null) host.postOnAnimation(captureFrame) else captureFrame.run()
                                }
                            }
                        }, "LingjiBridge")
                        if (host != null) {
                            // 预留足够高度，避免 Chart.js 在 1px 高的初始视口中把画布压扁；
                            // 内容高度由 body.scrollHeight 上报，不会把这段预留空白截进快照。
                            webView.translationX = -widthPx.toFloat()
                            webView.translationY = -MAX_HEIGHT_PX.toFloat()
                            host.addView(webView, ViewGroup.LayoutParams(widthPx, MAX_HEIGHT_PX))
                        }
                        webView.loadDataWithBaseURL(HtmlSandbox.ASSET_ORIGIN, wrapped, "text/html", "utf-8", null)
                    }.onFailure { finish(null) }
                }
            }
        }
    }

    fun put(key: String, bitmap: Bitmap) {
        // 快照位图由 LruCache 长期持有，同一个 key 还可能被多个气泡同时绘制（同一条回复里重复的
        // 图示、或历史消息与流式行同时出现）。这里登记为**共享**：任何界面的位图释放策略都不许
        // 回收它，淘汰只交给缓存本身与 GC，避免 use-after-recycle。
        BitmapRelease.adoptShared(bitmap)
        cache.put(key, bitmap)
        sizeCache.put(key, intArrayOf(bitmap.width, bitmap.height))
    }
}