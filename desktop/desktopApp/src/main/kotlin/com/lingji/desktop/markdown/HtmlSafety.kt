package com.lingji.desktop.markdown

import org.jsoup.Jsoup

/**
 * HTML 白名单净化（内联映射与 WebView 兜底共用）。
 *
 * 默认移除脚本/样式/框架/表单/媒体等危险或不可控内容，剥离 on* 事件属性与
 * javascript:/data:text/html 等危险 URL，再把不在白名单里的标签解包为纯文本。
 * WebView 同时关闭 JavaScript，形成双保险。
 */
object HtmlSafety {

    val INLINE_TAGS = setOf(
        "span", "b", "strong", "i", "em", "u", "s", "del", "mark", "kbd", "code",
        "br", "sup", "sub", "a",
    )

    private val BLOCK_TAGS = setOf(
        "p", "div", "ul", "ol", "li", "table", "thead", "tbody", "tr", "th", "td",
        "pre", "hr", "blockquote", "details", "summary",
        "h1", "h2", "h3", "h4", "h5", "h6",
    )

    private val allowedTags = INLINE_TAGS + BLOCK_TAGS
    private val dangerousTags = listOf(
        "script", "style", "iframe", "object", "embed", "form", "input", "button",
        "link", "meta", "img", "video", "audio", "svg", "math", "template",
    )

    fun sanitize(html: String): String {
        val doc = Jsoup.parseBodyFragment(html)
        dangerousTags.forEach { tag -> doc.select(tag).remove() }
        doc.body().allElements.toList().asReversed().forEach { el ->
            if (el === doc.body()) return@forEach
            if (el.normalName() !in allowedTags) {
                el.unwrap()
                return@forEach
            }
            for (attr in el.attributes().asList()) {
                val key = attr.key.lowercase()
                when {
                    key.startsWith("on") -> el.removeAttr(attr.key)
                    key in setOf("href", "src", "action", "formaction") && isDangerousUrl(attr.value) ->
                        el.removeAttr(attr.key)
                }
            }
        }
        return doc.body().html()
    }

    fun isDangerousUrl(value: String): Boolean {
        val v = value.trim().lowercase()
        return v.startsWith("javascript:") || v.startsWith("vbscript:") || v.startsWith("data:text/html")
    }
}
