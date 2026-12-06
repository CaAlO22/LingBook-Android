package com.lingji.agent.search

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.llm.ChatAnnotation
import com.lingji.agent.llm.ChatAnnotations

/**
 * 一条可以点开看的引用链接。
 *
 * [url] 只可能来自搜索接口真实返回的 `results[].url`
 * （见 [DeepSeekSearchApi.parseResults]），绝不由标题或站点名拼出来。
 */
data class WebCitation(
    val title: String,
    val url: String,
    /** 搜索结果里给模型看的编号（1 基）；回答用 `[n]` 标注引用时靠它对齐。 */
    val index: Int
)

/**
 * 一次回答该展示哪些引用，以及是按标注命中的还是兜底给出的。
 *
 * @param links 最终要渲染的链接，已按搜索结果的先后顺序去重
 * @param matchedByReference 回答里确实出现了编号或链接标注；false 表示走的是兜底全集
 */
data class WebCitationSelection(
    val links: List<WebCitation>,
    val matchedByReference: Boolean
) {
    val isEmpty: Boolean get() = links.isEmpty()
}

/**
 * 从 `web_search` 工具的返回值里还原「本轮搜到了哪些链接」，并挑出回答真正引用的那些。
 *
 * 两条搜索路径都在这里汇合：路径二（灵记自己调搜索接口）走 [parseToolResult] +
 * [selectForAnswer]，路径一（DeepSeek 服务端联网）走 [fromAnnotations]——后者的注解
 * 本身就是服务端认定的引用，不需要再匹配正文。
 *
 * 单一真源：安卓与桌面都从这里取引用，展示口径与挑选规则因此一致。
 *
 * 为什么解析文本而不是改工具返回结构：[DeepSeekSearchApi.formatToolResult] 产出的那段文本
 * 就是要喂给模型的唯一载体，链接一定在里面（被上下文预算挤掉的结果不在，
 * 那些模型本来也读不到，展示出来反而是凭空多给的来源）。格式由本仓库自己写出、
 * 且有 `WebSearchRequestTest` 兜底，解析它比让工具额外回传一份结构化副本更省事。
 */
object WebCitations {

    /** 搜索结果条目的编号行：`[3] 标题`。 */
    private val ENTRY_HEADER = Regex("^\\[(\\d{1,3})]\\s*(.*)$")

    /** [DeepSeekSearchApi.formatContext] 写出的链接行前缀。 */
    private const val LINK_PREFIX = "链接："

    /** 回答里的编号标注：`[1]`、`[1][2]`、`【1】` 都算。 */
    private val INDEX_MARK = Regex("[\\[【](\\d{1,3})[\\]】]")

    /** 最多展示几条，避免长答案下面挂一串链接把气泡撑爆。 */
    const val MAX_LINKS = 8

    /** 标题截断长度；URL 不截断（截了就打不开）。 */
    private const val TITLE_MAX_CHARS = 120

    /**
     * 模型一个编号都没标注时，是否退回展示本轮搜索返回的全部链接。
     *
     * 关掉就变成严格模式：没有显式标注的轮次整段引用都不显示。
     */
    const val FALLBACK_TO_ALL_RESULTS = true

    /**
     * 解析单个 `web_search` 返回值。
     *
     * 逐行扫：`[n]` 行开一个条目，条目内第一条 [LINK_PREFIX] 才是这条结果的链接
     * ——正文里也可能出现「链接：」字样，取第一条可以避免把网页正文当成来源。
     * 编号必须紧接上一条递增，否则视为正文里的假编号。
     */
    fun parseToolResult(result: String?): List<WebCitation> {
        if (result.isNullOrEmpty()) return emptyList()
        val out = mutableListOf<WebCitation>()
        var expectIndex = 1
        var title = ""
        var number = 0
        var url: String? = null
        var open = false
        result.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            val header = ENTRY_HEADER.matchEntire(line)
            if (header != null && header.groupValues[1].toIntOrNull() == expectIndex) {
                emit(out, number, title, url)
                number = expectIndex
                title = header.groupValues[2].trim()
                url = null
                expectIndex++
                open = true
                return@forEach
            }
            if (!open || url != null) return@forEach
            if (!line.startsWith(LINK_PREFIX)) return@forEach
            url = line.removePrefix(LINK_PREFIX).trim().takeIf { isHttpUrl(it) }
            // 链接行存在但不是 http(s)：标记为「已处理」，不再去正文里找第二个链接。
            if (url == null) url = ""
        }
        emit(out, number, title, url)
        return out.filter { isHttpUrl(it.url) }
    }

    /** 收尾一条已解析的条目；`链接：` 缺失或非法都不产出。 */
    private fun emit(out: MutableList<WebCitation>, number: Int, rawTitle: String, rawUrl: String?) {
        if (number == 0) return
        val url = rawUrl?.trim().orEmpty()
        if (!isHttpUrl(url)) return
        // formatContext 在标题为空时会拿 URL 顶位，那种情况就没有独立标题可展示。
        val title = if (rawTitle == url) "" else rawTitle
        out.add(WebCitation(title = title, url = url, index = number))
    }

    /**
     * DeepSeek 原生联网模式（路径一）的引用：把响应 `annotations` 里的 `url_citation` 转成展示结构。
     *
     * 与 [parseToolResult] 的关键区别：这些注解就是服务端认定「本条回答引用到的来源」，
     * 不需要再拿正文去匹配编号，所以直接按注解顺序产出、编号也从 1 顺着排。
     * 文档说明 `title` 未知时会填 URL 本身，那种情况和没有标题一样，展示时退回 URL。
     */
    fun fromAnnotations(annotations: List<ChatAnnotation>?): List<WebCitation> {
        if (annotations.isNullOrEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<WebCitation>()
        annotations.forEach { annotation ->
            if (annotation.type != ChatAnnotations.URL_CITATION) return@forEach
            val citation = annotation.url_citation ?: return@forEach
            val url = citation.url?.trim().orEmpty()
            if (!isHttpUrl(url)) return@forEach
            val key = normalizeUrl(url)
            if (!seen.add(key)) return@forEach
            val rawTitle = citation.title?.trim().orEmpty()
            out.add(
                WebCitation(
                    title = if (rawTitle.equals(url, ignoreCase = true)) "" else rawTitle,
                    url = url,
                    index = out.size + 1
                )
            )
        }
        return out.take(MAX_LINKS)
    }

    /** 本轮多次搜索的链接合并：按 URL 去重，保留第一次出现的顺序与编号。 */
    fun merge(batches: List<List<WebCitation>>): List<WebCitation> {
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<WebCitation>()
        batches.flatten().forEach { citation ->
            val key = normalizeUrl(citation.url)
            if (key.isNotEmpty() && seen.add(key)) out.add(citation)
        }
        return out
    }

    /**
     * 挑出回答「用到」的链接。
     *
     * 命中条件（任一）：回答里原样出现了该链接；回答里 `[n]` 编号标注指向它。
     * 一条都没命中时按 [FALLBACK_TO_ALL_RESULTS] 决定是否退回展示本轮全部搜索结果。
     * 结果顺序始终按搜索结果的先后，不按回答里的出现次序——读者关心的是来源相关性。
     */
    fun selectForAnswer(answer: String?, citations: List<WebCitation>): WebCitationSelection {
        if (citations.isEmpty()) return WebCitationSelection(emptyList(), matchedByReference = false)
        val text = answer.orEmpty()
        if (text.isBlank()) return fallback(citations)
        val citedIndexes = INDEX_MARK.findAll(text)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .toSet()
        val matched = citations.filter { citation ->
            text.contains(citation.url, ignoreCase = true) || citation.index in citedIndexes
        }
        return if (matched.isNotEmpty()) {
            WebCitationSelection(matched.take(MAX_LINKS), matchedByReference = true)
        } else {
            fallback(citations)
        }
    }

    private fun fallback(citations: List<WebCitation>): WebCitationSelection =
        if (FALLBACK_TO_ALL_RESULTS) {
            WebCitationSelection(citations.take(MAX_LINKS), matchedByReference = false)
        } else {
            WebCitationSelection(emptyList(), matchedByReference = false)
        }

    /**
     * 落库用的紧凑 JSON：`[{"i":1,"t":"标题","u":"https://…"}]`。
     *
     * 空列表返回 null，让旧数据与「本轮没搜索」在库里长得一样，不必新增第三种状态。
     */
    fun encode(citations: List<WebCitation>): String? {
        if (citations.isEmpty()) return null
        val array = JsonArray()
        citations.take(MAX_LINKS).forEach { citation ->
            val obj = JsonObject()
            obj.addProperty("i", citation.index)
            obj.addProperty("t", citation.title.take(TITLE_MAX_CHARS))
            obj.addProperty("u", citation.url)
            array.add(obj)
        }
        return array.toString()
    }

    /** 读库：脏数据、缺字段、旧版本没有这一列时一律返回空列表，绝不让气泡渲染失败。 */
    fun decode(raw: String?): List<WebCitation> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { JsonParser.parseString(raw).asJsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            if (!element.isJsonObject) return@mapNotNull null
            val obj = element.asJsonObject
            val url = obj.get("u")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            if (!isHttpUrl(url)) return@mapNotNull null
            val title = obj.get("t")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val index = runCatching { obj.get("i")?.asInt }.getOrNull() ?: 0
            WebCitation(title = title, url = url, index = index)
        }.take(MAX_LINKS)
    }

    /** 只放过 http(s)：其它协议放进可点击列表里就是现成的钓鱼入口。 */
    fun isHttpUrl(url: String): Boolean {
        val value = url.trim()
        if (value.length > MAX_URL_CHARS) return false
        if (value.any { it <= ' ' }) return false
        return value.startsWith("https://", ignoreCase = true) ||
            value.startsWith("http://", ignoreCase = true)
    }

    /** 去重键：忽略大小写的协议与主机、丢掉末尾斜杠与 fragment，同一页面只留一条。 */
    fun normalizeUrl(url: String): String {
        val value = url.trim().lowercase()
        if (value.isEmpty()) return ""
        val withoutFragment = value.substringBefore('#')
        return withoutFragment.trimEnd('/')
    }

    /** 展示用短链：去掉协议与 www，过长时在末尾留可辨认的尾巴。 */
    fun displayHost(url: String): String {
        val value = url.trim()
            .removePrefix("https://").removePrefix("http://")
            .removePrefix("www.")
        return value.substringBefore('/')
    }

    private const val MAX_URL_CHARS = 2_048
}
