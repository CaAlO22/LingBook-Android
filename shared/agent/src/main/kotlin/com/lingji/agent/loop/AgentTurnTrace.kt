package com.lingji.agent.loop

import com.lingji.agent.search.DeepSeekWebSearch
import com.lingji.agent.search.WebCitation
import com.lingji.agent.search.WebCitations
import com.lingji.agent.search.WebCitationSelection

/**
 * 一轮 agent 运行的派生数据：实测思考用时 + 本轮搜索引用。
 *
 * 之所以在共享层记账而不是让各端自己算：
 *
 * 1. 两端都要显示，口径必须一致（阈值、去重、编号对齐）；
 * 2. 只有 [AgentLoop] 知道「推理段」的边界在哪——供应商只在流式增量里区分
 *    `reasoning_content` 与 `content`，平台层看到的是同一条 SSE。
 *
 * 时钟走 [nanoClock]（单调、不受系统时间改动影响），注入点用于单测给出确定的时长。
 * 不估、不模拟：没有收到推理增量就是 0，界面据此不显示这一行。
 */
class AgentTurnTrace(private val nanoClock: () -> Long = System::nanoTime) {

    /** 已闭合的推理段累计毫秒数。 */
    private var accumulatedMillis = 0L

    /** 在途推理段的起点；[NO_SEGMENT] 表示当前不在推理。 */
    private var segmentStart = NO_SEGMENT

    /** 本轮是否收到过非空推理增量——即「这一轮确实开了思考」。 */
    private var sawReasoning = false

    /** 每次 `web_search` 返回一批链接，按发生顺序攒着，收尾时再合并去重。 */
    private val searchBatches = mutableListOf<List<WebCitation>>()

    /**
     * 原生联网模式（路径一）里模型自己标注的引用，按响应到达顺序攒着。
     *
     * 与 [searchBatches] 分开记：这批链接天生就是「被用到」的，收尾时不参与正文匹配。
     */
    private val modelCitations = mutableListOf<WebCitation>()

    /** 收到推理增量：不在推理中就开一段，计时的起点就是第一个增量到达的时刻。 */
    fun noteReasoningDelta(delta: String?) {
        if (delta.isNullOrEmpty()) return
        sawReasoning = true
        if (segmentStart == NO_SEGMENT) segmentStart = nanoClock()
    }

    /**
     * 收到正文增量：说明模型已经想完了。
     *
     * 正文与推理在同一次流式响应里先后到达，第一个正文字符就是推理段的自然终点，
     * 比等整个响应结束再收尾更准（正文还会继续流好几秒）。
     *
     * @return 真的闭合了一段推理才返回 true，调用方据此决定要不要刷一次用时
     */
    fun noteAnswerDelta(delta: String?): Boolean {
        if (delta.isNullOrEmpty()) return false
        return closeSegment()
    }

    /** 闭合当前推理段；重复调用无副作用，返回是否真的闭合了一段。 */
    fun closeSegment(): Boolean {
        val start = segmentStart
        if (start == NO_SEGMENT) return false
        segmentStart = NO_SEGMENT
        accumulatedMillis += millisSince(start, nanoClock())
        return true
    }

    /** 记录一次工具返回，只挑 `web_search` 的链接。 */
    fun noteToolResult(toolName: String, result: String) {
        if (toolName != DeepSeekWebSearch.PROXY_TOOL_NAME) return
        val links = WebCitations.parseToolResult(result)
        if (links.isNotEmpty()) searchBatches.add(links)
    }

    /**
     * 记录一次响应里的服务端引用注解（DeepSeek 原生联网）。
     *
     * 多轮工具循环里每轮响应都可能带一批，按 URL 去重后累加；空输入不改变状态。
     */
    fun noteModelCitations(links: List<WebCitation>) {
        if (links.isEmpty()) return
        modelCitations.addAll(links)
    }

    /**
     * 本轮到此刻为止实测到的思考用时（含仍在进行的那一段）。
     *
     * 流式途中读它得到的是「到目前为止」，被打断或异常收尾时读它同样有意义，
     * 不需要额外分支去猜一个值。
     */
    fun elapsedMillis(): Long {
        val start = segmentStart
        val open = if (start == NO_SEGMENT) 0L else millisSince(start, nanoClock())
        return accumulatedMillis + open
    }

    /** 本轮是否开启并实际收到了思考内容。 */
    fun hasReasoning(): Boolean = sawReasoning

    /**
     * 收尾：把两条搜索路径的引用汇成一份展示列表。
     *
     * 服务端注解排在前面（它按正文引用顺序给出，且天然就是「用到的来源」），
     * 其后是按正文匹配出来的工具结果，按 URL 去重。同一条回答里两者不会重复计数。
     */
    fun citations(answer: String?): WebCitationSelection {
        val fromTools = WebCitations.selectForAnswer(answer, WebCitations.merge(searchBatches))
        val merged = WebCitations.merge(listOf(modelCitations, fromTools.links))
        // 有服务端注解时编号重排：注解本身不带角标，编号只服务展示，留着两边的号会出现两个「1.」。
        // 纯代理轮次不动编号——模型看到的 `[n]` 就是那个 n，改了就和正文对不上。
        val links = if (modelCitations.isEmpty()) merged else merged.mapIndexed { i, c -> c.copy(index = i + 1) }
        return WebCitationSelection(
            links = links.take(WebCitations.MAX_LINKS),
            matchedByReference = fromTools.matchedByReference || modelCitations.isNotEmpty()
        )
    }

    /** 一次回合的可展示结论。 */
    fun summary(answer: String?): AgentTurnSummary {
        closeSegment()
        val selection = citations(answer)
        return AgentTurnSummary(
            thinkingMillis = elapsedMillis(),
            citations = selection.links,
            matchedByReference = selection.matchedByReference
        )
    }

    private fun millisSince(startNanos: Long, nowNanos: Long): Long {
        val delta = nowNanos - startNanos
        return if (delta > 0L) delta / NANOS_PER_MILLI else 0L
    }

    private companion object {
        const val NO_SEGMENT = Long.MIN_VALUE
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/**
 * 回合收尾时交给平台的派生数据；两端都从这里取要落库和渲染的字段。
 *
 * @param thinkingMillis 实测思考毫秒数，0 表示本轮没思考
 * @param citations 该展示的引用链接（已去重、按搜索结果顺序、封顶 [WebCitations.MAX_LINKS]）
 * @param matchedByReference 引用是按回答里的编号/URL 命中的，还是兜底给出的
 */
data class AgentTurnSummary(
    val thinkingMillis: Long,
    val citations: List<WebCitation>,
    val matchedByReference: Boolean
) {
    /** 落库用的引用 JSON；没有引用时为 null，与旧数据同形。 */
    val citationsJson: String? get() = WebCitations.encode(citations)
}
