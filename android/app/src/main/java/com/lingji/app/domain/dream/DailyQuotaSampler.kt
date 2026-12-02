package com.lingji.app.domain.dream

import java.util.Random

/** 每日闲聊额度采样：P(0)=0.3、P(1)=0.5、P(2)=0.2。额度是上限，不是任务。 */
object DailyQuotaSampler {
    fun sample(random: Random = Random()): Int {
        val value = random.nextDouble()
        return when {
            value < 0.3 -> 0
            value < 0.8 -> 1
            else -> 2
        }
    }
}
