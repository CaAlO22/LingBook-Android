package com.lingji.app.ui.chat.html

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale

/**
 * 内联图示沙箱：网络全断 + 库白名单本地供给。
 *
 * 白名单落地为「本地内置供给」而非远程 CDN 放行——即使白名单内的 CDN 主机，
 * URL 路径/查询串仍可携带隐私数据外泄。模型习惯写的已知 CDN 路径被重写到
 * assets 内置副本，白名单外的一切 http(s) 请求返回空响应，外泄面为零。
 */
object HtmlSandbox {

    const val ASSET_ORIGIN = "https://appassets.androidplatform.net"
    private const val ASSET_PREFIX = "/assets/"

    /** CDN URL → 本地 asset 路径。增补白名单 = 加 asset 文件 + 这里一行。 */
    private val CDN_REWRITES: List<Pair<Regex, String>> = listOf(
        Regex("^https?://cdn\\.jsdelivr\\.net/npm/chart\\.js@[^/]+/dist/chart\\.umd(\\.min)?\\.js(\\?.*)?$")
            to "htmlvendor/chart.umd.js",
        Regex("^https?://cdnjs\\.cloudflare\\.com/ajax/libs/Chart\\.js/[^/]+/chart\\.umd(\\.min)?\\.js(\\?.*)?$")
            to "htmlvendor/chart.umd.js"
    )

    /** 仅允许这两个 Chart.js CDN 源通过 CSP；请求仍由 shouldInterceptRequest 重写到 assets，不联网。 */
    private const val CHART_CDN_ORIGINS = "https://cdn.jsdelivr.net https://cdnjs.cloudflare.com"

    internal const val MAX_MODEL_HTML_BYTES = 64 * 1024
    private const val OVERSIZE_NOTICE_HTML = "<p>内联 HTML 内容超过 64 KB，已停止加载。</p>"
    internal val RAW_TEXT_ELEMENTS = setOf(
        "script", "style", "title", "textarea", "xmp", "iframe", "noembed", "noframes", "noscript"
    )

    internal data class HtmlTag(
        val name: String,
        val start: Int,
        val end: Int,
        val closing: Boolean
    )

    internal fun readHtmlTag(html: String, start: Int): HtmlTag? {
        if (html.getOrNull(start) != '<') return null
        var cursor = start + 1
        val closing = html.getOrNull(cursor) == '/'
        if (closing) cursor++
        if (html.getOrNull(cursor)?.isLetter() != true) return null
        val nameStart = cursor
        while (cursor < html.length) {
            val char = html[cursor]
            if (!char.isLetter() && !char.isDigit() && char != '-' && char != '_' && char != ':') break
            cursor++
        }
        if (cursor == nameStart) return null
        val name = html.substring(nameStart, cursor).lowercase(Locale.ROOT)
        var quote: Char? = null
        while (cursor < html.length) {
            val char = html[cursor]
            if (quote != null) {
                if (char == quote) quote = null
            } else {
                when (char) {
                    '\'', '"' -> quote = char
                    '>' -> return HtmlTag(name, start, cursor + 1, closing)
                }
            }
            cursor++
        }
        return null
    }

    internal fun declarationEnd(html: String, start: Int): Int {
        var cursor = start + 2
        var quote: Char? = null
        while (cursor < html.length) {
            val char = html[cursor]
            if (quote != null) {
                if (char == quote) quote = null
            } else {
                when (char) {
                    '\'', '"' -> quote = char
                    '>' -> return cursor + 1
                }
            }
            cursor++
        }
        return html.length
    }

    internal fun rawTextEnd(html: String, contentStart: Int, name: String): Int {
        val closingPrefix = "</$name"
        var searchFrom = contentStart
        while (searchFrom < html.length) {
            val closingStart = html.indexOf(closingPrefix, searchFrom, ignoreCase = true)
            if (closingStart < 0) return html.length
            val tag = readHtmlTag(html, closingStart)
            if (tag != null && tag.closing && tag.name == name) return tag.end
            searchFrom = closingStart + 2
        }
        return html.length
    }

    /** 只取真实 head/body 的内容；注释、原始文本和属性中的同名标签不会误判。 */
    private fun elementContent(html: String, elementName: String): String? {
        var cursor = 0
        var contentStart = -1
        while (cursor < html.length) {
            val tagStart = html.indexOf('<', cursor)
            if (tagStart < 0) break
            when {
                html.startsWith("<!--", tagStart) -> {
                    val end = html.indexOf("-->", tagStart + 4)
                    cursor = if (end < 0) html.length else end + 3
                    continue
                }
                html.startsWith("<![CDATA[", tagStart) -> {
                    val end = html.indexOf("]]>", tagStart + 9)
                    cursor = if (end < 0) html.length else end + 3
                    continue
                }
                html.startsWith("<!", tagStart) || html.startsWith("<?", tagStart) -> {
                    cursor = declarationEnd(html, tagStart)
                    continue
                }
            }
            val tag = readHtmlTag(html, tagStart)
            if (tag == null) {
                cursor = tagStart + 1
                continue
            }
            if (tag.name == elementName) {
                if (tag.closing) {
                    if (contentStart >= 0) return html.substring(contentStart, tag.start)
                } else if (contentStart < 0) {
                    contentStart = tag.end
                }
            }
            cursor = if (!tag.closing && tag.name in RAW_TEXT_ELEMENTS) {
                rawTextEnd(html, tag.end, tag.name)
            } else {
                tag.end
            }
        }
        return if (contentStart >= 0) html.substring(contentStart) else null
    }

    private fun assetPath(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            !uri.host.equals("appassets.androidplatform.net", ignoreCase = true) ||
            uri.port != -1
        ) return null
        val path = uri.path.orEmpty()
        val asset = if (path.startsWith(ASSET_PREFIX)) path.removePrefix(ASSET_PREFIX) else return null
        return asset.takeIf { it.isNotBlank() && it.split('/').none { part -> part == "." || part == ".." } }
    }

    internal fun allowsUninterceptedUrl(url: String): Boolean {
        val schemeEnd = url.indexOf(':')
        if (schemeEnd <= 0) return false
        return when (url.substring(0, schemeEnd).lowercase(Locale.ROOT)) {
            "data", "blob" -> true
            "about" -> url.substring(schemeEnd + 1).equals("blank", ignoreCase = true)
            else -> false
        }
    }

    private fun mimeFor(path: String): String = when {
        path.endsWith(".js") -> "application/javascript"
        path.endsWith(".css") -> "text/css"
        path.endsWith(".html") -> "text/html"
        path.endsWith(".json") -> "application/json"
        path.endsWith(".svg") -> "image/svg+xml"
        path.endsWith(".png") -> "image/png"
        path.endsWith(".woff2") -> "font/woff2"
        else -> "application/octet-stream"
    }

    private fun emptyResponse() =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(webView: WebView, context: Context) {
        val appContext = context.applicationContext
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
        }
        webView.setDownloadListener { _, _, _, _, _ -> /* 禁下载 */ }
        webView.webChromeClient = WebChromeClient() // 不接管任何弹窗/权限请求
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                // 本地供给源：精确匹配 origin 后直接读 assets
                val localAssetPath = assetPath(url)
                if (localAssetPath != null) {
                    return runCatching {
                        WebResourceResponse(mimeFor(localAssetPath), "utf-8", appContext.assets.open(localAssetPath))
                    }.getOrElse { emptyResponse() }
                }
                // 白名单 CDN 重写：模型按习惯写 CDN 引用也命中本地副本
                for ((pattern, assetPath) in CDN_REWRITES) {
                    if (pattern.matches(url)) {
                        return runCatching {
                            WebResourceResponse(mimeFor(assetPath), "utf-8", appContext.assets.open(assetPath))
                        }.getOrElse { emptyResponse() }
                    }
                }
                // data:/blob:/about:blank 交给 WebView 自处理；其余未重写请求一律阻断。
                return if (allowsUninterceptedUrl(url)) null else emptyResponse()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
        }
    }

    /**
     * 包装模型 HTML：CSP 始终位于模型内容之前，仅保留完整文档的 head/body 内容。
     * 超限内容不进入加载流程，只展示本地提示。
     */
    fun wrapHtml(html: String, backgroundCss: String, foregroundCss: String, withBridge: Boolean): String {
        val modelHtml = if (html.toByteArray(Charsets.UTF_8).size > MAX_MODEL_HTML_BYTES) {
            OVERSIZE_NOTICE_HTML
        } else {
            html
        }
        val bridgeScript = if (withBridge) """
            <script>
            window.addEventListener('load', function() {
              requestAnimationFrame(function() { requestAnimationFrame(function() {
                // chart.js 等库默认有 ~1s 绘制动画：检测到 canvas 时等动画结束再上报高度，
                // 避免快照截到半截图表；纯静态内容立即上报。
                var delay = document.querySelector('canvas') ? 1200 : 0;
                setTimeout(function() {
                  // 用 body 内容高度而不是 documentElement.scrollHeight：后者至少等于
                  // 离屏 WebView 的视口高度，会把预加载视口的大段空白截进快照。
                  var h = document.body ? document.body.scrollHeight : 0;
                  if (!h) { h = document.documentElement.scrollHeight; }
                  if (window.LingjiBridge) { window.LingjiBridge.onReady(h); }
                }, delay);
              }); });
            });
            </script>
        """.trimIndent() else ""
        val injection = """
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'self' $ASSET_ORIGIN data: blob: 'unsafe-inline'; script-src 'self' $ASSET_ORIGIN $CHART_CDN_ORIGINS 'unsafe-inline' 'unsafe-eval'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; connect-src 'none'; frame-src 'none'; object-src 'none'">
            <style>
              html, body { margin: 0; padding: 0; background: $backgroundCss; color: $foregroundCss; font-family: sans-serif; }
              body { padding: 8px; box-sizing: border-box; }
              canvas, svg, img { max-width: 100%; }
            </style>
            $bridgeScript
        """.trimIndent()
        val headContent = elementContent(modelHtml, "head")
        val bodyContent = elementContent(modelHtml, "body")
        val safeHead = headContent.orEmpty()
        val safeBody = bodyContent ?: if (headContent == null) modelHtml else ""
        return "<!DOCTYPE html><html><head>$injection$safeHead</head><body>$safeBody</body></html>"
    }
}
