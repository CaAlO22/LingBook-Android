package com.lingji.app.domain.dream

/** 印象层是给用户看的表达产物：假设语气、正向/中性、证据锚定，且永不参与推理。 */
object ImpressionPolicy {
    private val NEGATIVE_LABELS = listOf(
        "失败", "糟糕", "差劲", "没用", "无能", "废物", "讨厌", "恶心", "丑陋", "愚蠢",
        "自私", "懒惰", "懒", "懦弱", "胆小", "玻璃心", "脆弱", "神经质", "病态",
        "抑郁", "躁狂", "双相", "人格障碍", "无可救药", "没救"
    )
    private val HEDGES = listOf("我注意到", "我观察到", "像是", "似乎", "可能", "或许", "大概", "感觉")

    fun isValid(text: String, evidenceDates: Collection<String>): Boolean {
        val value = text.trim()
        if (value.length !in 4..280) return false
        if (evidenceDates.map(String::trim).filter(String::isNotEmpty).distinct().isEmpty()) return false
        if (NEGATIVE_LABELS.any { value.contains(it) }) return false
        return HEDGES.any { value.contains(it) }
    }
}
