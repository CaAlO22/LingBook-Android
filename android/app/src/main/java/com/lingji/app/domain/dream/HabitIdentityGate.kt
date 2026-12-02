package com.lingji.app.domain.dream

data class HabitIdentityCandidate(
    val key: String,
    val statement: String,
    val status: String
)

data class HabitIdentityMatch(
    val candidate: HabitIdentityCandidate,
    val similarity: Double
)

/**
 * 身份闸门匹配“描述”而不是 key 字面量：中文字级 bigram Jaccard + 行为关键词 + key token 加分。
 * 归档习惯也参与候选，避免用户旧习惯回归时被重复新建。
 */
object HabitIdentityGate {
    const val MATCH_THRESHOLD = 0.34
    private const val MAX_CANDIDATES = 5

    private val SYNONYMS = listOf(
        listOf("咖啡馆", "咖啡店", "cafe", "coffee shop", "咖啡"),
        listOf("冰美式", "美式咖啡", "美式"),
        listOf("拿铁咖啡", "拿铁"),
        listOf("看书", "阅读"),
        listOf("跑步", "慢跑"),
        listOf("睡觉", "睡眠"),
        listOf("玩手机", "刷手机")
    )

    private val BEHAVIOR_KEYWORDS = listOf(
        "咖啡", "美式", "拿铁", "茶", "酒", "烟", "跑步", "慢跑", "散步", "阅读", "看书",
        "学习", "工作", "写报告", "加班", "睡眠", "睡觉", "熬夜", "早起", "晚睡", "健身",
        "游泳", "瑜伽", "早餐", "午餐", "晚餐", "外卖", "做饭", "游戏", "手机", "社交",
        "朋友", "家人", "猫", "狗", "喝水", "饮料", "甜食", "零食"
    )

    fun findMatches(
        statement: String,
        proposedKey: String,
        candidates: List<HabitIdentityCandidate>,
        limit: Int = MAX_CANDIDATES
    ): List<HabitIdentityMatch> {
        if (statement.isBlank() || candidates.isEmpty()) return emptyList()
        val proposedText = normalize(statement)
        val proposedBigrams = bigrams(proposedText)
        val proposedKeywords = keywords(proposedText)
        val proposedTokens = keyTokens(proposedKey)

        return candidates.mapNotNull { candidate ->
            val candidateText = normalize(candidate.statement)
            if (candidateText.isEmpty()) return@mapNotNull null
            val candidateBigrams = bigrams(candidateText)
            val union = (proposedBigrams + candidateBigrams).toSet()
            val jaccard = if (union.isEmpty()) 0.0 else {
                (proposedBigrams intersect candidateBigrams).size.toDouble() / union.size
            }
            val candidateKeywords = keywords(candidateText)
            val keywordUnion = (proposedKeywords + candidateKeywords).toSet()
            val keywordScore = if (keywordUnion.isEmpty()) 0.0 else {
                (proposedKeywords intersect candidateKeywords).size.toDouble() / keywordUnion.size
            }
            val candidateTokens = keyTokens(candidate.key)
            val tokenUnion = (proposedTokens + candidateTokens).toSet()
            val tokenScore = if (tokenUnion.isEmpty()) 0.0 else {
                (proposedTokens intersect candidateTokens).size.toDouble() / tokenUnion.size
            }
            val similarity = (0.70 * jaccard + 0.20 * keywordScore + 0.10 * tokenScore).coerceIn(0.0, 1.0)
            HabitIdentityMatch(candidate, similarity)
        }
            .filter { it.similarity > 0.0 }
            .sortedWith(compareByDescending<HabitIdentityMatch> { it.similarity }
                .thenBy { it.candidate.status != "active" }
                .thenBy { it.candidate.key })
            .take(limit)
    }

    fun hasBlockingMatch(matches: List<HabitIdentityMatch>): Boolean =
        matches.any { it.similarity >= MATCH_THRESHOLD }

    private fun normalize(text: String): String {
        var normalized = text.lowercase()
        SYNONYMS.forEach { group ->
            val canonical = group.last()
            group.forEach { synonym -> normalized = normalized.replace(synonym, canonical) }
        }
        return normalized.filter { it.isLetterOrDigit() }
    }

    private fun bigrams(text: String): Set<String> {
        if (text.length < 2) return if (text.isEmpty()) emptySet() else setOf(text)
        return text.windowed(2).toSet()
    }

    private fun keywords(text: String): Set<String> =
        BEHAVIOR_KEYWORDS.filter { text.contains(it) }.toSet()

    private fun keyTokens(key: String): Set<String> =
        key.lowercase().split('.', '_', '-', '/').filter { it.isNotBlank() }.toSet()
}
