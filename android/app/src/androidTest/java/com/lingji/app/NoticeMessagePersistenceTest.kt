package com.lingji.app

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lingji.app.data.db.LingjiDatabase
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.entities.AgentNoticeEntity
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import com.lingji.app.data.reminder.NoticeExecutionService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

@RunWith(AndroidJUnit4::class)
class NoticeMessagePersistenceTest {
    private lateinit var db: LingjiDatabase
    private lateinit var dao: HomeChatDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            LingjiDatabase::class.java
        ).build()
        dao = db.homeChatDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun newExecutionPersistsOnlyTheAnswerAndKeepsItsDeduplicationKey() = runBlocking {
        val now = System.currentTimeMillis()
        val conversationId = HomeChatDao.proactiveConversationId(now)
        dao.insertConversation(HomeConversationEntity(conversationId, "提醒", now, now))
        val user = row("user", "user", null, source = "").copy(conversation_id = conversationId)
        dao.insertMessageAndAdvanceLeaf(user)
        val notice = AgentNoticeEntity("night", "self", "内部任务：给自己设下一天提醒", now, "running", null, now, now)
        val service = NoticeExecutionService().apply { homeChatDao = dao }

        assertEquals(conversationId, persist(service, notice, "晚安，明天见。"))
        val saved = dao.getMessages(conversationId).first()
        assertEquals(2, saved.size)
        val answer = saved.single { it.id != user.id }
        assertEquals("assistant", answer.role)
        assertEquals("晚安，明天见。", answer.content)
        assertEquals("NOTICE", answer.proactive_type)
        assertEquals("notice:night:answer", answer.event_key)
        assertEquals(user.id, answer.parent_id)
        assertEquals(answer.id, dao.getConversationById(conversationId)?.active_leaf_id)
        assertFalse(saved.any { it.event_key?.endsWith(":due") == true || it.content.contains(notice.content) })

        val reply = row("reply", "user", null, source = "")
            .copy(conversation_id = conversationId, parent_id = answer.id)
        dao.insertMessageAndAdvanceLeaf(reply)
        persist(service, notice, "重复执行不应追加或覆盖")
        assertEquals(3, dao.getMessages(conversationId).first().size)
        assertEquals(answer, dao.getMessageByEventKey("notice:night:answer"))
        assertEquals(reply.id, dao.getConversationById(conversationId)?.active_leaf_id)
    }

    @Test
    fun unreadQueryExcludesOnlyExactInternalDueRowsAndRetainsTheTree() = runBlocking {
        dao.insertConversation(HomeConversationEntity("c", "主动会话", 1L, 1L))
        val cases = listOf(
            row("due", "system", "notice:n:due") to false,
            row("overlapping-key", "system", "notice:due") to false,
            row("source-independent", "system", "notice:other:due", "FUTURE") to false,
            row("answer", "assistant", "notice:n:answer") to true,
            row("assistant-due", "assistant", "notice:assistant:due") to true,
            row("user-due", "user", "notice:user:due") to true,
            row("confirm", "system", "confirm:day:1", "CONFIRM") to true,
            row("chat", "system", "chat:day:1", "CHAT") to true,
            row("urgent", "system", "urgent:day:1", "URGENT") to true,
            row("failed", "system", "notice:n:failed:1") to true,
            row("null-key", "system", null) to true,
            row("empty-key", "system", "") to true,
            row("prefix-case", "system", "Notice:n:due") to true,
            row("suffix-case", "system", "notice:n:Due") to true,
            row("role-case", "System", "notice:case:due") to true,
            row("wrong-prefix", "system", "other:notice:n:due") to true,
            row("wrong-suffix", "system", "notice:n:due:extra") to true,
            row("plain", "assistant", null, "") to false,
            row("read", "assistant", "notice:read:answer").copy(read_at = 1L) to false
        )
        var expectedCount = 0
        var parent: String? = null
        cases.forEach { (message, counted) ->
            dao.insertMessageAndAdvanceLeaf(message.copy(parent_id = parent))
            parent = message.id
            if (counted) expectedCount++
            assertEquals(message.id, expectedCount, withTimeout(5_000) { dao.observeUnreadProactiveCount().first() })
        }
        val all = dao.getMessages("c").first()
        assertEquals(cases.size, all.size)
        assertEquals("due", all.single { it.id == "overlapping-key" }.parent_id)
        assertTrue(all.any { it.id == "due" })
        assertEquals(parent, dao.getConversationById("c")?.active_leaf_id)

        dao.insertConversation(HomeConversationEntity("agent-notice-inbox", "旧收件箱", 1L, 1L))
        dao.insertMessage(row("old-inbox-answer", "assistant", "notice:old:answer")
            .copy(conversation_id = "agent-notice-inbox"))
        assertEquals(expectedCount, withTimeout(5_000) { dao.observeUnreadProactiveCount().first() })
    }

    private fun row(id: String, role: String, key: String?, source: String = "NOTICE") = HomeMessageEntity(
        id = id, conversation_id = "c", role = role, content = id, tool_calls_json = null,
        timestamp = 1L, updatedAt = 1L, proactive_type = source, event_key = key
    )

    private suspend fun persist(service: NoticeExecutionService, notice: AgentNoticeEntity, answer: String): String =
        suspendCoroutineUninterceptedOrReturn { continuation ->
            NoticeExecutionService::class.java.getDeclaredMethod(
                "persistToInbox", AgentNoticeEntity::class.java, String::class.java, Continuation::class.java
            ).apply { isAccessible = true }.invoke(service, notice, answer, continuation)
        }
}
