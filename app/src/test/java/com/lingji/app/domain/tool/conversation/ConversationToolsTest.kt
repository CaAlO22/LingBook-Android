package com.lingji.app.domain.tool.conversation

import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationToolsTest {

    private val dao = mockk<HomeChatDao>()

    private val message = HomeMessageEntity(
        id = "m1",
        conversation_id = "c1",
        role = "assistant",
        content = "之前说的装修方案是先去量房",
        tool_calls_json = null,
        timestamp = 1_000L
    )

    private val conversation = HomeConversationEntity(
        id = "c1",
        title = "装修讨论",
        created_at = 1L,
        updated_at = 2L
    )

    @Test
    fun search_returnsConversationTitleAndMatchedMessage() = runTest {
        coEvery { dao.searchMessages("%装修%", null, 20) } returns listOf(message)
        coEvery { dao.getConversationsOnce() } returns listOf(conversation)
        val tool = ConversationTools.create(dao).first { it.name == "search_conversations" }

        val result = tool.execute(JsonObject().apply { addProperty("keyword", "装修") })

        assertTrue(result.contains("装修讨论"))
        assertTrue(result.contains("m1"))
        assertTrue(result.contains("之前说的装修方案"))
        coVerify(exactly = 1) { dao.searchMessages("%装修%", null, 20) }
    }

    @Test
    fun search_escapesLikeWildcards() = runTest {
        coEvery { dao.searchMessages("%\\%\\_%", null, 10) } returns emptyList()
        val tool = ConversationTools.create(dao).first { it.name == "search_conversations" }

        tool.execute(
            JsonObject().apply {
                addProperty("keyword", "%_")
                addProperty("limit", 10)
            }
        )

        coVerify(exactly = 1) { dao.searchMessages("%\\%\\_%", null, 10) }
    }

    @Test
    fun search_withoutKeyword_returnsMissingParameter() = runTest {
        val tool = ConversationTools.create(dao).first { it.name == "search_conversations" }

        val result = tool.execute(JsonObject())

        assertTrue(result.contains("keyword"))
    }
}
