package com.lingji.app.domain.dream

import android.app.NotificationManager
import com.lingji.app.domain.model.DndMode
import java.util.Calendar
import java.util.Random

/** 免打扰与候选状态机的纯规则，方便单测。 */
object DndPolicy {
    fun isAppDndActive(
        nowMinutes: Int,
        startMinutes: Int,
        endMinutes: Int,
        enabled: Boolean,
        mode: DndMode = DndMode.SCHEDULED
    ): Boolean {
        if (!enabled) return false
        // 不定时：从打开开关起一直生效，直到用户自己关掉，不再看时段。
        if (mode == DndMode.INDEFINITE) return true
        if (startMinutes == endMinutes) return false
        val start = startMinutes.coerceIn(0, 1439)
        val end = endMinutes.coerceIn(0, 1439)
        return if (start < end) nowMinutes in start until end else nowMinutes >= start || nowMinutes < end
    }

    fun isSystemDnd(filter: Int): Boolean = filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
        filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN

    /** 午夜复查仍处于免打扰才作废；0 点前已关闭则允许随机延迟跨午夜。 */
    fun shouldVoidAtMidnight(dndActive: Boolean): Boolean = dndActive

    /** 随机等待到点再次开启免打扰，按设计直接作废，不再循环等待。 */
    fun shouldVoidAfterRetry(dndActive: Boolean): Boolean = dndActive

    fun randomDelayMillis(random: Random = Random()): Long =
        (random.nextDouble() * (90L * 60_000L + 1L)).toLong()

    fun nextMidnight(now: Long): Long = Calendar.getInstance().apply {
        timeInMillis = now
        add(Calendar.DAY_OF_YEAR, 1)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}
