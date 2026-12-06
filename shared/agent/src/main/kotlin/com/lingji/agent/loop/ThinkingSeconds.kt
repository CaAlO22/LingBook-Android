package com.lingji.agent.loop

/**
 * 「思考 xx 秒」这一行的取值口径（跨端单一真源）。
 *
 * 时长来自 [AgentTurnTrace] 的单调钟实测（推理首个增量 → 该段推理结束），
 * 这里只负责把它折算成给用户看的量级：
 *
 * - 没开启思考 / 一个推理增量都没收到 → null，界面整行不显示；
 * - 不足 1 秒 → [UnderOneSecond]，写成「思考不到 1 秒」而不是四舍五入成「思考 0 秒」；
 * - 1 秒及以上 → [Seconds]，四舍五入。
 *
 * 安卓把这两种形态映射到 `strings.xml`，桌面直接取 [label]，阈值因此不会两端跑偏。
 */
object ThinkingSeconds {

    /** 展示形态；null 表示本轮没有思考，界面不显示这一行。 */
    fun display(millis: Long): Thinking? = when {
        millis < MIN_MEASURABLE_MILLIS -> null
        millis < 1_000L -> Thinking.UnderOneSecond
        else -> Thinking.Seconds(roundSeconds(millis))
    }

    /** 桌面与单测用的成品文案。 */
    fun label(millis: Long): String? = when (val value = display(millis)) {
        null -> null
        Thinking.UnderOneSecond -> "思考不到 1 秒"
        is Thinking.Seconds -> "思考 ${value.seconds} 秒"
    }

    fun roundSeconds(millis: Long): Long = (millis + 500L) / 1_000L

    /**
     * 低于这个值当作「没有实测到推理」：单调钟同刻返回 0，或时间被拨动导致小幅负数。
     * 取 1ms 而不是 0，是为了不把 nanoTime 换算出的 0 当成有效思考。
     */
    private const val MIN_MEASURABLE_MILLIS = 1L
}

sealed class Thinking {
    /** 收到了推理增量，但整段不足 1 秒。 */
    data object UnderOneSecond : Thinking()

    /** 已可精确到秒。 */
    data class Seconds(val seconds: Long) : Thinking()
}
