package com.lingji.app.domain.dream

import com.lingji.app.domain.memory.MemorySimilarity

/**
 * dream 待确认问句的落库闸门。
 *
 * 提示词已经要求「档案里有的不要再问」，但模型看见新素材时仍会照问不误，所以写库前再拦一道：
 * 与 `agent_memories` 已有内容做二字组重合比较，命中即丢弃；本轮内部近重复也丢弃；
 * 再给单次提问数量封顶。宁可漏拦（多问一句），不可误杀（把真正的新信息吞掉），
 * 因此阈值与最少重合字数取的是偏保守的一侧，见 [MemorySimilarity]。
 */
object DreamConfirmationGate {

    /** 单次 dream 最多问 5 条，再多就是刷屏。 */
    const val MAX_PER_RUN = 5

    /** 跨天冷却窗口：同一件事用户没答时，两周内不再问第二遍。 */
    const val COOLDOWN_DAYS = 14L

    val COOLDOWN_MS: Long = COOLDOWN_DAYS * 24L * 60L * 60L * 1000L

    /** 回看历史问句的条数上限，够覆盖冷却窗口即可，避免把整张消息表读进内存。 */
    const val HISTORY_LIMIT = 200

    /** 问句是否已被长期记忆（含 profile 档案）覆盖。 */
    fun coveredByMemory(question: String, knownMemories: List<String>): Boolean =
        MemorySimilarity.coveredBy(MemorySimilarity.grams(question), knownMemories.map { MemorySimilarity.grams(it) })

    /** 问句是否落在近期已提问的冷却窗口内。 */
    fun coolingDown(question: String, recentQuestions: List<String>): Boolean =
        MemorySimilarity.coveredBy(MemorySimilarity.grams(question), recentQuestions.map { MemorySimilarity.grams(it) })

    /**
     * 依次过滤：已被记忆覆盖 → 冷却期内问过 → 本轮已收下的近重复，最后按 [maxPerRun] 截断。
     * 先过滤再截断，被拦掉的问句不会占掉名额。
     */
    fun gate(
        questions: List<String>,
        knownMemories: List<String>,
        recentQuestions: List<String>,
        maxPerRun: Int = MAX_PER_RUN
    ): List<String> {
        if (questions.isEmpty() || maxPerRun <= 0) return emptyList()
        val memoryGrams = knownMemories.map { MemorySimilarity.grams(it) }
        val cooldownGrams = recentQuestions.map { MemorySimilarity.grams(it) }
        val accepted = mutableListOf<String>()
        val acceptedGrams = mutableListOf<Set<String>>()
        for (question in questions) {
            val grams = MemorySimilarity.grams(question)
            if (grams.isEmpty()) continue
            if (MemorySimilarity.coveredBy(grams, memoryGrams)) continue
            if (MemorySimilarity.coveredBy(grams, cooldownGrams)) continue
            if (acceptedGrams.any { MemorySimilarity.sameMatter(grams, it) }) continue
            accepted += question
            acceptedGrams += grams
            if (accepted.size >= maxPerRun) break
        }
        return accepted
    }
}
