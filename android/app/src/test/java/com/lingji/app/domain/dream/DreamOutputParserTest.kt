package com.lingji.app.domain.dream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class DreamOutputParserTest {

    @Test
    fun parse_acceptsFencedJsonAndNamespacesIdeas() {
        val raw = """
            ```json
            {
              "memories": [{"content": "喜欢咖啡", "category": "preference"}],
              "confirmations": ["是否记住这件事？"],
              "passive": {"content": "今天看起来进展不错", "event_key": "p1"},
              "chat_candidates": [{"content": "晚上要不要聊聊", "event_key": "c1", "score": 80}],
              "urgent": [{"content": "十分钟后截止", "event_key": "u1"}],
              "diary": {"date": "2026-11-30", "body": "今天完成了重要改动，也保持了节奏。", "summary": "扎实推进的一天"}
            }
            ```
        """.trimIndent()
        val output = DreamOutputParser.parse(raw, now = 1_000L, zone = ZoneId.of("UTC"))
        assertEquals("喜欢咖啡", output.memories.single().content)
        assertEquals("是否记住这件事？", output.confirmations.single())
        assertEquals("passive:p1", output.passive?.eventKey)
        assertEquals("chat:c1", output.chatCandidates.single().eventKey)
        assertEquals("urgent:u1", output.urgent.single().eventKey)
        assertEquals("2026-11-30", output.diary?.date)
    }

    @Test
    fun parse_dropsEventAndFactMemories() {
        val output = DreamOutputParser.parse(
            """
            {
              "memories": [
                {"content": "用户养了一只猫", "category": "fact"},
                {"content": "用户昨天面试通过", "category": "event"},
                {"content": "喜欢清淡口味", "category": "preference"},
                {"content": "用户叫小林", "category": "profile"},
                {"content": "缺少类别的信息"}
              ]
            }
            """.trimIndent()
        )
        assertEquals(listOf("preference", "profile"), output.memories.map { it.category })
    }

    @Test
    fun parse_maintenanceOnlyRewritesToPreference() {
        val output = DreamOutputParser.parse(
            """
            {
              "memory_maintenance": {
                "delete": [{"id": "m1"}],
                "update": [
                  {"id": "m2", "content": "用户偏好在家办公", "category": "preference"},
                  {"id": "m3", "content": "用户昨天出差", "category": "event"}
                ]
              }
            }
            """.trimIndent()
        )
        assertEquals(listOf("m1"), output.memoryMaintenance.deletes.map { it.id })
        assertEquals(listOf("m2"), output.memoryMaintenance.updates.map { it.id })
        assertEquals("preference", output.memoryMaintenance.updates.single().category)
    }

    @Test
    fun parse_rejectsInvalidDiaryAndEmptyIdeas() {
        val output = DreamOutputParser.parse(
            """
            {
              "passive": {"content": ""},
              "chat_candidates": [{"content": "有效候选", "event_key": "same"}],
              "urgent": [{"content": "紧急事项", "event_key": "same"}],
              "diary": {"date": "not-a-date", "body": "足够长的正文内容", "summary": "总结"}
            }
            """.trimIndent(),
            now = 1_000L
        )
        assertNull(output.passive)
        assertNull(output.diary)
        assertEquals("chat:same", output.chatCandidates.single().eventKey)
        assertEquals("urgent:same", output.urgent.single().eventKey)
    }

    @Test
    fun parse_missingEventKey_usesStableContentHash() {
        val first = DreamOutputParser.parse("""{"passive":{"content":"同样的话"}}""", now = 1L)
        val second = DreamOutputParser.parse("""{"passive":{"content":"同样的话"}}""", now = 2L)
        assertTrue(first.passive?.eventKey?.startsWith("passive:") == true)
        assertEquals(first.passive?.eventKey, second.passive?.eventKey)
    }

    @Test
    fun parse_readsDiaryEvidenceHabitActionsAndIsolatedProposals() {
        val output = DreamOutputParser.parse(
            """
            {
              "habits": [
                {"action":"create","key":"work.report","statement":"用户工作日下午常写报告","evidence":["2026-11-28","2026-11-29","2026-11-30"]},
                {"action":"merge","key":"drink.coffee","target_key":"drink.cafe","evidence":["2026-11-30"]},
                {"action":"touch","key":"work.report","evidence":["ep1","2026-11-30"]}
              ],
              "profile_clues": [{"content":"用户近期持续在下午推进报告","evidence":["2026-11-29","2026-11-30"]}],
              "impressions": [{"text":"我注意到你最近下午常在推进报告，像是进入了自己的节奏","evidence":["2026-11-30"]}]
            }
            """.trimIndent()
        )
        assertEquals(3, output.habits.size)
        assertEquals(listOf("2026-11-28", "2026-11-29", "2026-11-30"), output.habits[0].evidence)
        assertEquals("drink.cafe", output.habits[1].targetKey)
        assertEquals(listOf("2026-11-30"), output.habits[2].evidence)
        assertEquals(2, output.profileClues.single().evidence.size)
        assertEquals("2026-11-30", output.impressions.single().evidence.single())
    }

    @Test(expected = IllegalArgumentException::class)
    fun parse_rejectsNonJsonOutput() {
        DreamOutputParser.parse("我没有按格式输出")
    }
}
