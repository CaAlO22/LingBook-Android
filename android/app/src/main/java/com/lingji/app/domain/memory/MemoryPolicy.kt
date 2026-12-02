package com.lingji.app.domain.memory

/**
 * 长期记忆的容量与维护策略。
 * profile 是用户确认过的档案，超限时拒绝写入并要求合并；
 * 其余类别超限时淘汰最旧条目，避免事件/事实无限堆积。
 */
object MemoryPolicy {
    const val PROFILE = "profile"
    const val PROFILE_LIMIT = 20
    const val PREFERENCE_LIMIT = 30
    const val EVENT_LIMIT = 30
    const val FACT_LIMIT = 50

    val CATEGORIES = setOf(PROFILE, "preference", "event", "fact")

    /** dream 每晚只整理这三类，profile 始终由用户确认。 */
    val MAINTAINABLE = setOf("preference", "event", "fact")

    /** dream 自动写入允许的类别：事件与事实由日记承载，不再重复写进长期记忆。 */
    val DREAM_WRITABLE = setOf(PROFILE, "preference")

    /** 夜间维护改写后的类别只能是 preference，避免存量 event/fact 被压缩时又生成新条目。 */
    val MAINTAIN_UPDATABLE = setOf("preference")

    val LIMITS = mapOf(
        PROFILE to PROFILE_LIMIT,
        "preference" to PREFERENCE_LIMIT,
        "event" to EVENT_LIMIT,
        "fact" to FACT_LIMIT
    )

    /** 单次夜间维护最多删除/改写各 10 条，防止模型一次性清空记忆。 */
    const val MAINTAIN_MAX_ACTIONS = 10
}
