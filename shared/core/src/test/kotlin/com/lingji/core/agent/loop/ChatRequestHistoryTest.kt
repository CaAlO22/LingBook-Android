package com.lingji.core.agent.loop

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.InMemoryImageStore
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ChatResponse
import com.lingji.agent.llm.Choice
import com.lingji.agent.llm.ImageContentPart
import com.lingji.agent.llm.TextContentPart
import com.lingji.agent.llm.ToolCall
import com.lingji.agent.llm.ToolCallFunction
import com.lingji.agent.loop.AgentCallbacks
import com.lingji.agent.loop.AgentLoop
import com.lingji.agent.loop.AgentRunConfig
import com.lingji.agent.port.AgentLlm
import com.lingji.agent.port.DeviceProfile
import com.lingji.agent.port.PromptContext
import com.lingji.agent.port.PromptHabit
import com.lingji.agent.port.ToolProvider
import com.lingji.agent.prompt.SystemPromptBuilder
import com.lingji.agent.tool.Tool
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatRequestHistoryTest {
    @Test
    fun `single proactive message has a user boundary without changing its speaker`() = runBlocking {
        val llm = StrictLlm()
        runTurn(llm, listOf(ChatMessage("assistant", "晚上好，到复盘时间了。")))

        val request = llm.requests.single()
        assertEquals(listOf("system", "user", "assistant", "user"), request.map { it.role })
        assertEquals("晚上好，到复盘时间了。", request[2].content)
        assertEquals("记吧", request.last().content)
        assertTrue((request[1].content as String).contains("主动"))
    }

    @Test
    fun `several proactive messages stay in order and become one assistant turn`() = runBlocking {
        val llm = StrictLlm()
        runTurn(llm, listOf(ChatMessage("assistant", "中午记得吃鱼油"), ChatMessage("assistant", "晚上记得续火花")))

        val request = llm.requests.single()
        assertEquals(listOf("system", "user", "assistant", "user"), request.map { it.role })
        assertEquals("中午记得吃鱼油\n\n晚上记得续火花", request[2].content)
    }

    @Test
    fun `cached continuation does not add a second proactive boundary`() = runBlocking {
        val first = StrictLlm()
        val cached = runTurn(first, listOf(ChatMessage("assistant", "要记下来吗？")))
        val second = StrictLlm()
        runTurn(second, cached.filter { it.role != "system" })

        val request = second.requests.single()
        assertEquals(listOf("system", "user", "assistant", "user", "assistant", "user"), request.map { it.role })
        assertEquals(first.requests.single()[1], request[1])
    }

    @Test
    fun `ordinary and empty histories do not receive a synthetic turn`() = runBlocking {
        val empty = StrictLlm()
        runTurn(empty, emptyList())
        assertEquals(listOf("system", "user"), empty.requests.single().map { it.role })

        val ordinary = StrictLlm()
        val history = listOf(ChatMessage("user", "你好"), ChatMessage("assistant", "你好，有什么需要帮忙？"))
        runTurn(ordinary, history)
        assertEquals(history, ordinary.requests.single().drop(1).dropLast(1))
    }

    @Test
    fun `pending user context merges with the new question without losing its image`() = runBlocking {
        val llm = StrictLlm()
        runTurn(llm, listOf(ChatMessage("user", "工作流已完成")), inputImages = listOf("data:image/png;base64,eA=="))

        val request = llm.requests.single()
        assertEquals(listOf("system", "user"), request.map { it.role })
        val parts = request.last().content as List<*>
        assertEquals(listOf("工作流已完成", "记吧"), parts.filterIsInstance<TextContentPart>().map { it.text })
        assertEquals("data:image/png;base64,eA==", parts.filterIsInstance<ImageContentPart>().single().imageUrl.url)
    }

    @Test
    fun `proactive reply can complete a tool round without changing call pairing`() = runBlocking {
        val llm = StrictLlm(useTool = true)
        runTurn(llm, listOf(ChatMessage("assistant", "要查今天的待办吗？")))

        assertEquals(2, llm.requests.size)
        val toolRound = llm.requests.last().takeLast(2)
        assertEquals(listOf("assistant", "tool"), toolRound.map { it.role })
        assertEquals("call-1", toolRound[0].tool_calls!!.single().id)
        assertEquals("call-1", toolRound[1].toolCallId)
        assertEquals("今天还有一条待办", toolRound[1].content)
    }

    @Test
    fun `pruning tool images after a capped continuation preserves the new question and user image`() = runBlocking {
        for (userImages in listOf(emptyList(), listOf("data:image/png;base64,dXNlcg=="))) {
            suspend fun cappedTurn(question: String, history: List<ChatMessage>, images: List<String>, toolImages: List<String>): List<ChatMessage> {
                val store = InMemoryImageStore()
                val numbers = store.addImages(toolImages)
                var cache = emptyList<ChatMessage>()
                val errors = mutableListOf<String>()
                AgentLoop(StrictLlm(useTool = true), Prompts, store).run(
                    question = question,
                    priorMessages = history.filter { it.role != "system" },
                    inputImages = images,
                    tools = object : ToolProvider by Tools {
                        override suspend fun executeTool(name: String, params: JsonObject) =
                            "{\"image_numbers\":${numbers}}"
                    },
                    config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 1, maxTotalIterations = 1, imageInput = true),
                    callbacks = AgentCallbacks(onToken = {}, onAgentMessages = { cache = it }, onError = { errors.add(it) })
                )
                assertEquals(emptyList(), errors)
                assertEquals("user", cache.last().role)
                return cache
            }
            val first = cappedTurn("看图", emptyList(), emptyList(), listOf("data:image/png;base64,b2xk"))
            val second = cappedTurn("保留这条续问", first, userImages,
                listOf("data:image/png;base64,MQ==", "data:image/png;base64,Mg==", "data:image/png;base64,Mw=="))
            val llm = StrictLlm()
            runTurn(llm, second.filter { it.role != "system" })
            val parts = llm.requests.single().flatMap { it.content as? List<*> ?: emptyList<Any>() }
            assertTrue(parts.filterIsInstance<TextContentPart>().any { it.text.contains("保留这条续问") })
            assertEquals(userImages + listOf("data:image/png;base64,Mg==", "data:image/png;base64,Mw=="),
                parts.filterIsInstance<ImageContentPart>().map { it.imageUrl.url })
        }
    }

    private suspend fun runTurn(
        llm: StrictLlm,
        history: List<ChatMessage>,
        inputImages: List<String> = emptyList()
    ): List<ChatMessage> {
        val errors = mutableListOf<String>()
        var answer: String? = null
        var cache = emptyList<ChatMessage>()
        AgentLoop(llm, Prompts, InMemoryImageStore()).run(
            question = "记吧",
            priorMessages = history,
            inputImages = inputImages,
            tools = Tools,
            config = AgentRunConfig(SystemPromptBuilder.Scope.GLOBAL, maxIterations = 3, maxTotalIterations = 3, imageInput = true),
            callbacks = AgentCallbacks(
                onToken = {},
                onComplete = { answer = it },
                onError = { errors.add(it) },
                onAgentMessages = { cache = it }
            )
        )
        assertEquals(emptyList(), errors)
        assertEquals("已记录", answer)
        return cache
    }

    private class StrictLlm(private val useTool: Boolean = false) : AgentLlm {
        val requests = mutableListOf<List<ChatMessage>>()
        override suspend fun hasAssistant() = false
        override suspend fun keepReasoning() = false
        override suspend fun keepAssistantReasoning() = false
        override suspend fun supportsVision() = true
        override suspend fun streamChat(
            messages: List<ChatMessage>,
            tools: JsonArray,
            onToken: (String) -> Unit,
            onReasoning: (String) -> Unit
        ): ChatResponse {
            requests.add(messages.toList())
            val conversation = messages.filter { it.role != "system" }
            require(conversation.firstOrNull()?.role == "user") {
                "400: an assistant message must follow a user message"
            }
            conversation.zipWithNext().forEach { (previous, next) ->
                require(previous.role != next.role || next.role == "tool") { "400: consecutive conversation roles" }
            }
            val response = if (useTool && requests.size == 1) {
                ChatMessage("assistant", "先检查待办", tool_calls = listOf(ToolCall("call-1", function = ToolCallFunction("list_todos", "{}"))))
            } else {
                onToken("已记录")
                ChatMessage("assistant", "已记录")
            }
            return ChatResponse(listOf(Choice(message = response)))
        }
        override suspend fun chatAsAssistant(messages: List<ChatMessage>, tools: JsonArray): ChatResponse = error("unused")
        override suspend fun review(messages: List<ChatMessage>): ChatResponse = error("unused")
    }

    private object Tools : ToolProvider {
        override fun getTool(name: String): Tool? = null
        override fun schemas() = JsonArray()
        override suspend fun executeTool(name: String, params: JsonObject) = "今天还有一条待办"
    }

    private object Prompts : PromptContext {
        override val device = object : DeviceProfile {
            override val agentName = "测试"
            override val deviceLabel = "测试机"
            override val personaLine = "测试"
            override val rules = "测试规则"
            override val visualRules = "测试图示规则"
            override val nodeRules = "测试节点规则"
            override suspend fun prepare(): String? = null
        }
        override suspend fun memories(): List<Pair<String, String>> = emptyList()
        override suspend fun diaries(): List<Pair<String, String>> = emptyList()
        override suspend fun habits(): List<PromptHabit> = emptyList()
        override suspend fun workflows(): List<Pair<String, String>> = emptyList()
    }
}
