package com.lingji.agent.tool

/**
 * 记忆检索类工具的返回口径（跨端单一真源）。
 *
 * 两端的 search_memory 各自实现（安卓 `domain/tool/memory/MemoryTools.SearchMemory`、
 * 桌面 `data/agent/DesktopAgentExtras.memoryTools`），但返回给模型的文案必须一致：
 * 只回一个空的 `results` 数组时，模型很容易顺着用户问题自行「回忆」出一段不存在的内容，
 * 所以空结果与检索失败都要把「不要编造」写进返回值本身，而不是只靠工具描述或提示词。
 *
 * - 空结果与失败分两条文案：前者是「确实没有这条记忆」，后者是「查不了、无法确认」，
 *   对用户的说法不同，不能混用。
 * - 常量放共享层，安卓与桌面的测试分别断言同一句，一端改词另一端立刻失败；
 *   [SEARCH_EMPTY_HINT] / [SEARCH_FAILED_HINT] 还被 `SystemPromptBuilder` 的记忆规则直接引用，
 *   保证提示词描述的行为与工具实际返回对得上。
 */
object MemoryToolSupport {

    /** 检索执行成功、但没有任何条目命中。 */
    const val SEARCH_EMPTY_HINT = "未搜索到相关记忆，请勿编造信息"

    /** search_memory 空结果时写进 `message` 字段的完整文案。 */
    const val SEARCH_EMPTY_MESSAGE = "$SEARCH_EMPTY_HINT；请如实告诉用户没有查到相关记忆。"

    /** 检索没能执行（存储读取异常等）：有没有这条记忆无法确认。 */
    const val SEARCH_FAILED_HINT = "记忆检索失败，无法确认是否存在相关记忆，请勿编造信息"

    /** 检索异常时写进错误返回 `message` 的完整文案（不带底层原因）。 */
    const val SEARCH_FAILED_MESSAGE = "$SEARCH_FAILED_HINT；可稍后重试，或如实说明暂时查不到。"

    private const val MAX_REASON_CHARS = 200

    /** 检索异常文案带上底层原因，便于模型如实转述，同时保留「不要编造」的约束。 */
    fun searchFailedMessage(reason: String?): String {
        val detail = reason?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
            ?: return SEARCH_FAILED_MESSAGE
        return "$SEARCH_FAILED_HINT（原因：${detail.take(MAX_REASON_CHARS)}）；可稍后重试，或如实说明暂时查不到。"
    }
}
