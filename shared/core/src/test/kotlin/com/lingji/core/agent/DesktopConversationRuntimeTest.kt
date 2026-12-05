package com.lingji.core.agent

import com.google.gson.JsonParser
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.loop.AgentCallbacks
import com.lingji.core.agent.desktop.DesktopAgentRunner
import com.lingji.core.agent.desktop.DesktopNoteStore
import com.lingji.core.agent.desktop.NoteFolder
import com.lingji.core.agent.desktop.NotePage
import com.lingji.core.agent.desktop.NoteSubject
import com.lingji.core.model.AISettings
import com.lingji.core.model.ThinkingLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopConversationRuntimeTest {
    private class Notes : DesktopNoteStore {
        var writes = 0
        override suspend fun listSubjects() = emptyList<NoteSubject>()
        override suspend fun createSubject(title: String, type: String): NoteSubject {
            writes++
            return NoteSubject("test-id", title, type)
        }
        override suspend fun createPage(subjectId: String, title: String, content: String): NotePage? = null
        override suspend fun listFolders() = emptyList<NoteFolder>()
    }

    private fun response(delta: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody("data: {\"choices\":[{\"delta\":$delta}]}\n\ndata: [DONE]\n\n")

    @Test
    fun `conversation passes history and vision inputs through real runtime`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(response("""{"content":"完成","reasoning_content":"检查历史"}"""))
            val settings = AISettings(baseUrl = server.url("/v1").toString(), apiKey = "fixture-only",
                modelName = "gpt-6-astra", thinkingLevel = ThinkingLevel.OFF)
            var completed = ""
            var reasoning = ""
            DesktopAgentRunner(settings, Notes()).runConversation("新消息", listOf(ChatMessage("user", "以前的问题"),
                ChatMessage("assistant", "以前的回答")), listOf("data:image/png;base64,aGVsbG8="),
                AgentCallbacks(onToken = {}, onReasoning = { reasoning += it }, onComplete = { completed = it }))
            val request = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
            val messages = request.getAsJsonArray("messages")
            assertEquals("以前的问题", messages[1].asJsonObject.get("content").asString)
            assertEquals("以前的回答", messages[2].asJsonObject.get("content").asString)
            assertEquals("image_url", messages[3].asJsonObject.getAsJsonArray("content")[1].asJsonObject.get("type").asString)
            assertEquals("完成", completed)
            assertEquals("检查历史", reasoning)
        }
    }

    @Test
    fun `cancelled request cannot execute late tool calls`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(response("""{"tool_calls":[{"index":0,"id":"late","type":"function","function":{"name":"create_subject","arguments":"{\"title\":\"late\",\"type\":\"notebook\"}"}}]}""")
                .setBodyDelay(400, TimeUnit.MILLISECONDS))
            val notes = Notes()
            var authorizations = 0
            val settings = AISettings(baseUrl = server.url("/v1").toString(), apiKey = "fixture-only",
                modelName = "gpt-6-astra", thinkingLevel = ThinkingLevel.OFF)
            val job = launch(Dispatchers.IO) {
                DesktopAgentRunner(settings, notes).runConversation("取消", emptyList(), emptyList(),
                    AgentCallbacks(onToken = {}), authorize = { _, _ -> authorizations++; true })
            }
            withContext(Dispatchers.IO) { checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
            job.cancelAndJoin()
            assertEquals(0, authorizations)
            assertEquals(0, notes.writes)
        }
    }

    @Test
    fun `denying tool never executes side effect and result returns to model`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(response("""{"tool_calls":[{"index":0,"id":"call-1","type":"function","function":{"name":"create_subject","arguments":"{\"title\":\"拒绝创建\",\"type\":\"notebook\"}"}}]}"""))
            server.enqueue(response("""{"content":"已停止"}"""))
            val notes = Notes()
            var trace = ""
            val settings = AISettings(baseUrl = server.url("/v1").toString(), apiKey = "fixture-only",
                modelName = "gpt-6-astra", thinkingLevel = ThinkingLevel.OFF)
            DesktopAgentRunner(settings, notes).runConversation("不要创建", emptyList(), emptyList(),
                AgentCallbacks(onToken = {}, onToolCall = { _, _, result -> trace = result }), authorize = { _, _ -> false })
            assertEquals(0, notes.writes)
            assertTrue(trace.contains("未授权"))
            server.takeRequest()
            val next = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject.getAsJsonArray("messages")
            assertTrue(next.any { it.asJsonObject.get("role").asString == "tool" && it.asJsonObject.get("content").asString.contains("未授权") })
        }
    }
}
