package com.lingji.agent.conversation

/**
 * 被打断的半截回答：落库正文的唯一写法与读出口。
 *
 * 两端（Android Room / 桌面 JSON）都把中断标记**写在正文尾部**，而不是另加一列状态：
 * 1. 历史组装本来就是「原样把 content 喂给模型」，标记写在正文里就自动进了下一轮上下文，
 *    两端不需要各自再写一遍「带标记的历史分支」；
 * 2. 云同步与 `.ling` 导出走的是既有字段，加列要同时改实体、迁移、同步白名单与一致性校验，
 *    写进正文则天然跨端一致（与 [com.lingji.agent.workflow.WorkflowCompletionReport] 的
 *    `【工作流运行回执】` 同一套路）；
 * 3. 界面上「未完成/已中断」的提示可以由 [isInterrupted] 复原，需要纯正文时用 [strip]。
 *
 * 标记只认**正文末行**：模型自己吐出同样的字样不会把一条完整回答误判成中断。
 */
object ChatInterruption {

    /** 标记行的起始字样，也是判定「这一行是中断标记」的凭据。 */
    private const val MARKER_PREFIX = "【生成中断"

    private const val MARKER_SUFFIX = "】"

    private const val BODY = "以上回答未完成"

    private const val REASON_LABEL = "原因："

    /** 归因进正文时保留的长度：异常信息可能整段 HTTP 响应，气泡里只需要一句人话。 */
    private const val MAX_REASON_CHARS = 80

    private val whitespace = Regex("\\s+")

    /** 单独一行的中断标记。 */
    fun marker(reason: String? = null): String = buildString {
        append(MARKER_PREFIX)
        append(" · ")
        append(BODY)
        shortReason(reason)?.let {
            append(" · ")
            append(REASON_LABEL)
            append(it)
        }
        append(MARKER_SUFFIX)
    }

    /**
     * 半截正文 + 标记行，落库用的最终形态。
     *
     * @param partial 已经流出来、但没写完的正文；空白时只留标记行，保证这条消息不会以空正文落库
     * @param reason 中断归因（用户停止、异常消息），可为空
     */
    fun mark(partial: String, reason: String? = null): String {
        val body = partial.trimEnd()
        val line = marker(reason)
        return if (body.isEmpty()) line else "$body\n\n$line"
    }

    /** 这条落库正文是否以中断标记结尾。 */
    fun isInterrupted(content: String): Boolean = trailingMarker(content) != null

    /**
     * 去掉尾部标记，还原「模型实际说出来的那半截」。
     *
     * 复制、导出、以及「继续写」时接着上文重新生成都要用它，否则标记会被当成正文带上。
     */
    fun strip(content: String): String {
        val line = trailingMarker(content) ?: return content
        return content.substringBeforeLast(line).trimEnd()
    }

    /** 标记里记录的归因；只写了标记没写原因时返回 null。 */
    fun reasonOf(content: String): String? {
        val line = trailingMarker(content) ?: return null
        if (!line.contains(REASON_LABEL)) return null
        return line.substringAfter(REASON_LABEL).removeSuffix(MARKER_SUFFIX).trim().takeIf { it.isNotEmpty() }
    }

    private fun trailingMarker(content: String): String? {
        val trimmed = content.trimEnd()
        if (!trimmed.endsWith(MARKER_SUFFIX)) return null
        return trimmed.substringAfterLast('\n').takeIf { it.startsWith(MARKER_PREFIX) && it.contains(BODY) }
    }

    private fun shortReason(reason: String?): String? = reason
        ?.replace(whitespace, " ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.take(MAX_REASON_CHARS)
}
