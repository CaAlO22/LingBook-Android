package com.lingji.app.ui.chat.html

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlSandboxTest {

    @Test
    fun policy_allowsOnlyLocalAndInterceptedChartScriptSources() {
        val wrapped = HtmlSandbox.wrapHtml("<h1>图表</h1>", "#ffffff", "#111111", withBridge = false)
        val policy = Regex("content=\"([^\"]*connect-src 'none'[^\"]*)\"").find(wrapped)?.groupValues?.get(1)

        assertFalse(policy.isNullOrBlank())
        val value = requireNotNull(policy)
        assertTrue(value.contains("script-src 'self' https://appassets.androidplatform.net"))
        assertTrue(value.contains("https://cdn.jsdelivr.net"))
        assertTrue(value.contains("https://cdnjs.cloudflare.com"))
        assertFalse(value.contains("https://*"))
        assertFalse(value.contains("https://*."))
        assertTrue(value.contains("connect-src 'none'"))
        assertTrue(value.contains("frame-src 'none'"))
        assertTrue(value.contains("object-src 'none'"))
    }

    @Test
    fun policy_isInjectedIntoExistingHeadAndBridgeIsOptional() {
        val wrapped = HtmlSandbox.wrapHtml(
            "<html><head><title>test</title></head><body>ok</body></html>",
            "#ffffff",
            "#111111",
            withBridge = false
        )

        assertTrue(wrapped.indexOf("Content-Security-Policy") < wrapped.indexOf("<title>"))
        assertFalse(wrapped.contains("LingjiBridge"))
    }

    @Test
    fun policy_precedesRetainedModelScriptsAndDropsScriptsOutsideHeadAndBody() {
        val beforeHead = "<script id=\"before-head\">const fake = '<head><title>fake</title></head><body>fake</body>';</script>"
        val headScript = "<script id=\"head-script\">window.headScript = true;</script>"
        val bodyScript = "<script id=\"body-script\">window.bodyScript = true;</script>"
        val afterBody = "<script id=\"after-body\">window.afterBody = true;</script>"
        val wrapped = HtmlSandbox.wrapHtml(
            "$beforeHead<html><head><title>kept</title>$headScript</head>" +
                "<body><p>kept body</p>$bodyScript</body></html>$afterBody",
            "#ffffff",
            "#111111",
            withBridge = false
        )

        assertTrue(wrapped.indexOf("Content-Security-Policy") < wrapped.indexOf(headScript))
        assertTrue(wrapped.indexOf("Content-Security-Policy") < wrapped.indexOf(bodyScript))
        assertTrue(wrapped.contains("<title>kept</title>"))
        assertTrue(wrapped.contains("<p>kept body</p>"))
        assertTrue(wrapped.contains(headScript))
        assertTrue(wrapped.contains(bodyScript))
        assertFalse(wrapped.contains("before-head"))
        assertFalse(wrapped.contains("after-body"))
        assertFalse(wrapped.contains("fake"))
    }

    @Test
    fun policy_precedesScriptInFragment() {
        val modelScript = "<script>window.fragmentScript = true;</script>"
        val wrapped = HtmlSandbox.wrapHtml(
            "$modelScript<p>fragment</p>",
            "#ffffff",
            "#111111",
            withBridge = false
        )

        assertTrue(wrapped.contains(modelScript))
        assertTrue(wrapped.indexOf("Content-Security-Policy") < wrapped.indexOf(modelScript))
    }

    @Test
    fun oversizedHtml_isReplacedWithLocalNoticeAndDropsModelScripts() {
        val modelPayload = "MODEL_PAYLOAD_" + "x".repeat(HtmlSandbox.MAX_MODEL_HTML_BYTES)
        val wrapped = HtmlSandbox.wrapHtml(
            "<script id=\"model-script\">$modelPayload</script>",
            "#ffffff",
            "#111111",
            withBridge = false
        )

        assertTrue(wrapped.contains("已停止加载"))
        assertFalse(wrapped.contains("MODEL_PAYLOAD_"))
        assertFalse(wrapped.contains("model-script"))
        assertFalse(wrapped.contains("<script"))
    }

    @Test
    fun unhandledRequests_onlyAllowInlineDataBlobAndAboutBlank() {
        listOf(
            "data:image/png;base64,AA==",
            "DATA:text/plain,ok",
            "blob:https://appassets.androidplatform.net/id",
            "about:blank",
            "ABOUT:blank"
        ).forEach { assertTrue(it, HtmlSandbox.allowsUninterceptedUrl(it)) }

        listOf(
            "ws://example.com/socket",
            "wss://example.com/socket",
            "file:///etc/passwd",
            "content://provider/secret",
            "javascript:alert(1)",
            "intent://scan",
            "ftp://example.com/file",
            "https://example.com/script.js"
        ).forEach { assertFalse(it, HtmlSandbox.allowsUninterceptedUrl(it)) }
    }
}
