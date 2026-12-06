package com.lingji.agent.workflow

/**
 * 运行岛正文的文本裁剪。
 *
 * 运行岛（应用内 Compose 岛 / 后台悬浮岛）只有几行空间，展示的必须是「最近一段」内容，
 * 而不是「最后一行」：模型经常吐出不带换行的长段落，最后一行会一直变长，
 * 岛又只显示开头那一截，现场表现就是「岛卡着不动」。这里把换行压成空格后取尾部若干字符，
 * 岛按宽度自动折行后，最新内容始终落在末尾，长段落也能一眼看出还在推进。
 */
object WorkflowIslandText {

    /** 运行岛正文可容纳的字数上限（按 360dp 宽、12sp 正文、四行估算并留出余量）。 */
    const val TAIL_CHARS = 100

    private val WHITESPACE = Regex("\\s+")

    fun tail(text: CharSequence, maxChars: Int = TAIL_CHARS): String {
        if (text.isEmpty()) return ""
        // 只扫尾部，避免长文本全量遍历；留 3 倍余量给空白压缩
        val oneLine = text.takeLast(maxChars * 3).replace(WHITESPACE, " ").trim()
        if (oneLine.length <= maxChars) return oneLine
        val start = oneLine.length - maxChars
        // 别把 emoji 之类的代理对劈成半个字符，否则会显示成乱码方块
        val safeStart = if (oneLine[start].isLowSurrogate()) start + 1 else start
        return "…" + oneLine.substring(safeStart)
    }
}
