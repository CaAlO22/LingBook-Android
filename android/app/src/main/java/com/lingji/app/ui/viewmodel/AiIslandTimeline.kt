package com.lingji.app.ui.viewmodel

/**
 * AI 运行岛的「按到达顺序」时间线。
 *
 * 思考增量、工具行、正文增量都按到达先后追加到同一条列表里，谁最新谁在末尾。
 * 历史上这里是 `思考行 + 正文行` 分段拼接：第一条工具行出现后，岛的 3 行窗口就被
 * 静态工具行永久占住，之后每轮思考都在折叠线以上，长时间思考时用户只能看到秒数跳动。
 */
object AiIslandTimeline {

    /**
     * 把一段流式增量追加到时间线末尾。
     *
     * @param lines 已到达的时间线。
     * @param text 本次到达的增量（不保证按行边界切分）。
     * @param isReasoning 该增量属于思考通道还是正文/工具通道；各通道只续写自己未结束（[AiIslandLine.streaming]）
     *                    的最后一行。通道切换会把之前没写完的那行收尾，之后的同通道增量另起一行。
     */
    fun append(lines: List<AiIslandLine>, text: String, isReasoning: Boolean): List<AiIslandLine> {
        if (text.isEmpty()) return lines
        val tail = lines.lastOrNull()?.takeIf { it.isReasoning == isReasoning && it.streaming }
        val base = if (tail == null) lines else lines.subList(0, lines.size - 1)
        val pending = if (tail == null) text else tail.text + text
        // 除最后一段以外都已经遇到换行，可以收尾；末尾空段直接丢掉，岛上不留空行
        val parts = pending.split('\n')
        val result = ArrayList<AiIslandLine>(base.size + parts.size)
        result.addAll(base)
        if (tail == null && result.isNotEmpty() && result.last().streaming) {
            // 通道切换（例如思考中途插入工具行）：上一通道没写完的那行就此收尾，
            // 保证时间线上最多只有一行还在续写、且它就是最后一行。
            result[result.size - 1] = result.last().copy(streaming = false)
        }
        parts.dropLast(1).forEach { part ->
            if (part.isNotBlank()) result.add(AiIslandLine(part, isReasoning))
        }
        val open = parts.last()
        if (open.isNotBlank()) result.add(AiIslandLine(open, isReasoning, streaming = true))
        return result
    }

    /**
     * 用「思考 + 正文」两段完整文本重建时间线。
     * 供一次性进度文案使用（索引进度等，不存在思考与工具行交错到达）。
     */
    fun of(reasoning: String, content: String): List<AiIslandLine> =
        split(reasoning, isReasoning = true) + split(content, isReasoning = false)

    private fun split(text: String, isReasoning: Boolean): List<AiIslandLine> =
        text.lineSequence()
            .filter { it.isNotBlank() }
            .map { line -> AiIslandLine(line, isReasoning) }
            .toList()
}
