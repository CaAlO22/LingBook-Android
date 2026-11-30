package com.lingji.app.domain.dream

/** 承重模型只记可观察行为，不把日记解读成性格判词。 */
object HabitStatementPolicy {
    private val PERSONALITY_LABELS = listOf(
        "性格", "内向", "外向", "外向型", "内向型", "焦虑型", "回避型", "依赖型", "讨好型",
        "完美主义", "神经质", "情绪化", "敏感", "脆弱", "玻璃心", "坚强", "强大", "善良",
        "自私", "懒", "懒惰", "勤奋", "自律", "自强", "胆小", "懦弱", "固执", "偏执",
        "抑郁", "躁狂", "双相", "人格", "情商", "智商", "没救", "无可救药"
    )

    fun isObservableBehavior(statement: String): Boolean {
        val text = statement.trim()
        if (text.length < 4 || text.length > 500) return false
        if (!text.contains("用户")) return false
        if (PERSONALITY_LABELS.any { text.contains(it) }) return false
        if (Regex("用户(天生|本来|本质上|就是一个|是一个|很|特别|过于)").containsMatchIn(text)) return false
        return true
    }
}
