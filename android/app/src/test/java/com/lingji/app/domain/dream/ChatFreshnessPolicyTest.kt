package com.lingji.app.domain.dream

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 闲聊 / 紧急候选的投递时效闸门。
 *
 * 起因（用户实测）：凌晨 1 点还在聊天，dream 生成「一点了还在熬 😅 明早 8 点可是要看剪头发优惠券的」，
 * 候选压在池子里，闹钟被 Doze / ROM 后台清理压到 09:30 才落地，旧口吻照发，看起来像把凌晨当成现在。
 */
class ChatFreshnessPolicyTest {

    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val defaultTimeZone = TimeZone.getDefault()

    @After
    fun restoreDefaultTimeZone() {
        TimeZone.setDefault(defaultTimeZone)
    }

    /** 用带时区的墙上时间换算 epoch，测试本身不依赖运行机器的时区。 */
    private fun at(wallClock: String, zone: ZoneId = shanghai): Long =
        LocalDateTime.parse(wallClock).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun reportedCase_nightCopyDeliveredInMorningIsStale() {
        val planned = at("2026-12-05T01:30")
        val delivered = at("2026-12-05T09:30")
        assertTrue("凌晨按计划该说的话压到早上必须判过期", ChatFreshnessPolicy.isStale(planned, delivered))
        assertEquals(480L, ChatFreshnessPolicy.lateness(planned, delivered) / 60_000)
    }

    @Test
    fun verdictDoesNotDependOnProcessTimeZone() {
        // 同样相隔 8 小时，换到 UTC 计算结论必须一致：这条链路的问题是迟到，不是时区换算
        val utcPlanned = at("2026-12-05T01:30", ZoneId.of("UTC"))
        val utcDelivered = at("2026-12-05T09:30", ZoneId.of("UTC"))
        assertTrue(ChatFreshnessPolicy.isStale(utcPlanned, utcDelivered))
        assertEquals(
            ChatFreshnessPolicy.lateness(at("2026-12-05T01:30"), at("2026-12-05T09:30")),
            ChatFreshnessPolicy.lateness(utcPlanned, utcDelivered)
        )
    }

    @Test
    fun morningLineScheduledByNightlyDreamSurvivesTheGate() {
        // 04:30 的每日整理把「早上好」排到 09:00 是合理意图，锚点必须取 deliverAt 而不是生成时刻
        val createdAt = at("2026-12-05T04:30")
        val planned = at("2026-12-05T09:00")
        val delivered = at("2026-12-05T09:05")
        assertFalse(ChatFreshnessPolicy.isStale(planned, delivered))
        // 若错误地拿生成时间当锚点，这条会被判迟到 4.5 小时而丢弃
        assertTrue(ChatFreshnessPolicy.isStale(createdAt, delivered))
    }

    @Test
    fun dndReleaseJustAfterWindowStillDelivers() {
        // 免打扰 08:00 结束，07:55 计划的消息延到 08:20 补发属正常抖动
        assertFalse(ChatFreshnessPolicy.isStale(at("2026-12-05T07:55"), at("2026-12-05T08:20")))
    }

    @Test
    fun boundaryExactlyGraceStaysDeliverable() {
        val planned = at("2026-12-05T01:00")
        assertFalse(ChatFreshnessPolicy.isStale(planned, planned + ChatFreshnessPolicy.CHAT_GRACE_MS))
        assertTrue(ChatFreshnessPolicy.isStale(planned, planned + ChatFreshnessPolicy.CHAT_GRACE_MS + 1))
    }

    @Test
    fun planStillInTheFutureIsNeverLate() {
        val planned = at("2026-12-05T18:00")
        val now = at("2026-12-05T09:30")
        assertFalse(ChatFreshnessPolicy.isStale(planned, now))
        assertEquals(0L, ChatFreshnessPolicy.lateness(planned, now))
    }

    @Test
    fun urgentGetsWiderWindowThanChat() {
        val planned = at("2026-12-05T01:00")
        val ninetyLate = at("2026-12-05T02:30")
        assertTrue("闲聊迟到 90 分钟已过期", ChatFreshnessPolicy.isStale(planned, ninetyLate))
        assertFalse(
            "紧急消息时效以小时计，90 分钟仍可补发",
            ChatFreshnessPolicy.isStale(planned, ninetyLate, ChatFreshnessPolicy.URGENT_GRACE_MS)
        )
        assertTrue(
            "超过 2 小时紧急也不再补发",
            ChatFreshnessPolicy.isStale(planned, at("2026-12-05T04:30"), ChatFreshnessPolicy.URGENT_GRACE_MS)
        )
    }

    // ───────────── 反向排除：时间上下文不是 UTC 错位 ─────────────

    @Test
    fun promptClockReportsLocalWallTimeNotUtc() {
        // 与 DreamCoordinator.timeFormat 同款格式化：北京时间的早上必须渲染成 09:30，
        // 不能是 01:30（那样才是「模型以为在凌晨」）。锁住这条，防止以后被换成 UTC 格式化。
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        assertEquals("2026-12-05 09:30", format.format(Date(at("2026-12-05T09:30"))))
    }

    @Test
    fun deliverAtParsesAgainstGivenZoneNotUtc() {
        // 模型输出的 deliver_at 是本地墙上时间，必须解析回同一个本地时刻（09:00 +08:00 = 01:00 UTC）
        val output = DreamOutputParser.parse(
            """{"chat_candidates":[{"content":"早上好","event_key":"g1","score":60,"deliver_at":"2026-12-05T09:00"}]}""",
            now = at("2026-12-05T01:00"),
            zone = shanghai
        )
        assertEquals(at("2026-12-05T09:00"), output.chatCandidates.single().deliverAt)
    }
}
