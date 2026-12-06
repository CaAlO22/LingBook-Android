package com.lingji.app.util

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 给模型看的绝对时刻文案：`yyyy-MM-dd HH:mm`，按设备本地时区。
 *
 * agent 工具返回体（提醒时刻、待办完成时刻）与 dream 素材里的「用户完成于 …」共用这一份口径，
 * 免得两处各自格式化后写法漂移。刻意不到秒：模型不需要，用户也不会按秒回忆。
 * 顺带提供本地日界判定（[localDay] / [sameLocalDay] / [millisUntilNextLocalDay]），
 * 聚合页「临时代办跨 0 点隐藏」与这里用的是同一个本地时区口径。
 */
object TimeFormat {

    private val atFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun at(at: Long): String =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(at), ZoneId.systemDefault()).format(atFormatter)

    /** 本地时区下的「第几天」（epoch day）：同一天内任意两个时刻相等，跨过本地 0 点才变。 */
    fun localDay(millis: Long): Long =
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()

    /** 两个时刻是否落在同一个本地日。刻意只看日期，不看相差多少毫秒——跨 0 点判定要的就是这个。 */
    fun sameLocalDay(a: Long, b: Long): Boolean = localDay(a) == localDay(b)

    /**
     * 距 [millis] 之后下一个本地 0 点还有多少毫秒。
     *
     * 给「停在页面上的列表跨 0 点自动重算」用：睡这么久再醒一次即可，不需要轮询。
     * 时钟回拨或时区跳变时可能算出很小的值，这里兜到 1 秒，避免 delay(0) 变成忙等。
     */
    fun millisUntilNextLocalDay(millis: Long): Long {
        val zone = ZoneId.systemDefault()
        val nextMidnight = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
            .plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return (nextMidnight - millis).coerceAtLeast(1_000L)
    }
}
