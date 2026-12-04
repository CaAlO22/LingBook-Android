package com.lingji.app.domain.memory

import java.util.Locale

/**
 * 中文轻量文本相似度：先剥掉人称、疑问脚手架与标点，再用相邻二字组的重合度判断「是不是一回事」。
 *
 * 口径与 `MemoryTools` 的检索打分一致（中文没有空格分词，二字组是够用的近似），区别在这里把重合度
 * 按**较短一方**归一到 0..1，好让「同一件事换了个说法」也能被判出来。
 *
 * 放在 `domain/memory` 而不是复用 `domain/tool/memory/MemoryTools` 里的私有实现：dream 的落库闸门
 * 属于领域层，领域层不该反向依赖工具层。
 */
object MemorySimilarity {

    /**
     * 判定「同一件事」所需的最低二字组重合度。
     * 取 0.75 而不是更低的值：档案复读类的提问几乎逐字重合（0.85～1.0），
     * 而「已记下下午写报告，又问上午写报告」这类真正的新信息重合度只有 0.6 左右，
     * 阈值低于 0.7 就会把新闻题误杀成重复提问。
     */
    const val COVER_THRESHOLD = 0.75

    /** 至少共享的二字组个数。只有 1 个重合（常见双字词偶然相同）时不判重复。 */
    const val MIN_SHARED_GRAMS = 2

    /**
     * 疑问与请求脚手架。档案是第三人称陈述句，提问是第二人称疑问句，
     * 留着这些词会压低同一件事的字面重合度；替换成分隔符而不是删掉，避免造出跨越词界的假二字组。
     */
    private val PHRASES = listOf(
        "要不要", "需不需要", "用不用", "是不是", "有没有", "喜不喜欢", "想不想", "愿不愿意",
        "能不能", "是否需要", "是否", "需要", "可以", "愿意", "想要", "打算", "确认", "请问",
        "记住", "记得", "记下", "记录", "记进", "帮你", "给你", "顺便", "另外", "还有",
        "用户", "档案", "这条", "这个", "这件事", "一下"
    )

    /** 单字功能词与人称代词：两侧同样剔除后，剩下的才是可比的内容字。 */
    private val NOISE_CHARS = setOf(
        '的', '了', '过', '地', '得', '吗', '呢', '吧', '嘛', '啊', '呀', '哦', '哈', '啦',
        '我', '你', '您', '他', '她', '它', '们', '咱', '就', '都', '也', '挺', '把', '被',
        '和', '与', '及', '或', '很', '更', '最', '这', '那', '个', '些', '么'
    )

    /** 文本 → 归一化后的二字组集合；空白文本返回空集。 */
    fun grams(text: String): Set<String> {
        if (text.isBlank()) return emptySet()
        var normalized = text.lowercase(Locale.ROOT)
        PHRASES.forEach { phrase -> normalized = normalized.replace(phrase, " ") }
        // 噪声单字与非文字字符统一当作分隔符，二字组不会跨越它们拼接。
        val spaced = normalized.map { char ->
            if (char.isLetterOrDigit() && char !in NOISE_CHARS) char else ' '
        }.joinToString("")
        return spaced.split(' ')
            .filter { it.isNotBlank() }
            .flatMap { segment ->
                if (segment.length < 2) listOf(segment)
                else (0 until segment.length - 1).map { segment.substring(it, it + 2) }
            }
            .toSet()
    }

    /** 两组二字组的重合度，按较短一方归一：0 表示毫无交集，1 表示短的一方被完整包含。 */
    fun overlap(left: Set<String>, right: Set<String>): Double {
        if (left.isEmpty() || right.isEmpty()) return 0.0
        val shared = left.count { it in right }
        if (shared < MIN_SHARED_GRAMS) return 0.0
        val shorter = minOf(left.size, right.size)
        if (shorter == 0) return 0.0
        return shared.toDouble() / shorter
    }

    /** 两组二字组是否说的是同一件事。 */
    fun sameMatter(left: Set<String>, right: Set<String>): Boolean = overlap(left, right) >= COVER_THRESHOLD

    /** 目标文本是否已被参照组里的某一条覆盖（参照组预先 gram 化，供整批比较复用）。 */
    fun coveredBy(target: Set<String>, references: List<Set<String>>): Boolean =
        target.isNotEmpty() && references.any { sameMatter(target, it) }

    /** 便捷入口：两段原始文本的重合度，主要给测试和排查用。 */
    fun similarity(left: String, right: String): Double = overlap(grams(left), grams(right))
}
