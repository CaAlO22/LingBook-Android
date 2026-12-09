package com.lingji.desktop.data.repository

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.lingji.agent.conversation.ChatInterruption
import com.lingji.agent.search.WebCitation
import com.lingji.agent.search.WebCitations
import com.lingji.agent.workflow.WorkflowCompletionReport
import com.lingji.core.sync.SyncRow
import com.lingji.core.sync.SyncTombstone
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.sync.DesktopSyncConfigStore
import com.lingji.desktop.data.sync.DesktopSyncLocalStore
import com.lingji.desktop.ui.LingentController
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConversationRepositoryTest {
    @TempDir
    lateinit var directory: File
    private lateinit var db: LingjiDesktopDb
    private lateinit var repo: ConversationRepository
    private val file: File get() = File(directory, "conversations.db")

    @BeforeEach
    fun setUp() {
        db = LingjiDesktopDb(file)
        repo = ConversationRepository(db)
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    @Test
    fun `conversation and messages persist across database restart`() {
        val first = repo.create("第一段对话")
        val second = repo.create("第二段对话")
        assertTrue(second.updatedAt > first.updatedAt)
        assertEquals(listOf(second.id, first.id), repo.conversations().map { it.id })
        val user = repo.append(first.id, "user", "问题", null)
        val toolCalls = """[{"id":"call-1","type":"function","function":{"name":"list_subjects","arguments":"{}"}}]"""
        val assistant = repo.append(first.id, "assistant", "回答", user.id, toolCalls)
        repo.rename(first.id, "改名")
        val expected = repo.conversation(first.id)!!
        assertEquals(assistant.id, expected.activeLeafId)
        assertEquals(first.createdAt, expected.createdAt)
        assertEquals(first.id, repo.conversations().first().id)
        assertTrue(expected.updatedAt > assistant.timestamp)
        restart()
        assertEquals(expected, repo.conversation(first.id))
        assertEquals(listOf(user, assistant), repo.messages(first.id))
        assertEquals(listOf(user, assistant), ConversationRepository.path(repo.messages(first.id), expected.activeLeafId))
        val json = raw("home_messages", assistant.id)!!.second
        assertEquals(toolCalls, JsonParser.parseString(json).asJsonObject["tool_calls_json"].asString)
        assertNull(repo.conversation("missing"))
        assertEquals(emptyList(), repo.messages("missing"))
    }

    /**
     * 引用链接与思考用时随消息一起持久化。
     *
     * JSON 键名刻意与安卓 Room 实体字段同名（citations_json / thinking_ms），
     * 云端同步过去的行两端都能直接读出来，不需要额外映射。
     */
    @Test
    fun `citations and thinking time round trip through the message json`() {
        val conv = repo.create("引用")
        val user = repo.append(conv.id, "user", "查一下", null)
        val links = listOf(
            WebCitation("来源一", "https://one.example/a", 1),
            WebCitation("来源二", "https://two.example/b", 2)
        )
        val turn = repo.appendTurn(
            conv.id, user.id,
            listOf("tool" to "搜索结果", "assistant" to "回答 [1]"),
            assistantCitationsJson = WebCitations.encode(links),
            assistantThinkingMs = 4_200L
        )
        // 回合中途的工具行不带这两项，只有末条回答带
        assertEquals(emptyList(), turn.first().citations)
        assertEquals(0L, turn.first().thinkingMs)
        assertEquals(links, turn.last().citations)
        assertEquals(4_200L, turn.last().thinkingMs)

        restart()
        assertEquals(links, repo.messages(conv.id).last().citations)
        assertEquals(4_200L, repo.messages(conv.id).last().thinkingMs)

        val single = repo.append(
            conv.id, "assistant", "另一条回答", user.id,
            citationsJson = WebCitations.encode(links.take(1)), thinkingMs = 900L
        )
        assertEquals(links.take(1), repo.messages(conv.id).first { it.id == single.id }.citations)
        val json = JsonParser.parseString(raw("home_messages", single.id)!!.second).asJsonObject
        assertEquals(900L, json["thinking_ms"].asLong)
        assertEquals(links.first().url, WebCitations.decode(json["citations_json"].asString).first().url)

        // 没搜索的普通回答与旧数据同形：不写这两项，读回来是空/0
        val plain = repo.append(conv.id, "assistant", "普通回答", user.id)
        restart()
        val reloaded = repo.messages(conv.id).first { it.id == plain.id }
        assertEquals(emptyList(), reloaded.citations)
        assertEquals(0L, reloaded.thinkingMs)
    }

    @Test
    fun `edit branches users and retry branches entire tool note assistant turns`() {
        val conv = repo.create("分支")
        val user = repo.append(conv.id, "user", "原问题", null)
        val original = repo.appendTurn(conv.id, user.id, listOf("tool" to "查询", "note" to "笔记", "assistant" to "原答案"))
        val followUp = repo.append(conv.id, "user", "追问", original.last().id)
        val followAnswer = repo.append(conv.id, "assistant", "追问回答", followUp.id)
        val retry = repo.appendTurn(conv.id, user.id, listOf("note" to "新笔记", "assistant" to "新答案"))
        assertEquals(user.id, retry.first().parentId)
        assertEquals(original[0].id, ConversationRepository.turnStart(repo.messages(conv.id), original.last().id)?.id)
        assertEquals(listOf(original.first(), retry.first()), ConversationRepository.siblings(repo.messages(conv.id), retry.last().id))
        assertEquals(listOf(user) + retry, ConversationRepository.path(repo.messages(conv.id), retry.last().id))
        repo.switchVersion(conv.id, retry.last().id, -1)
        assertEquals(followAnswer.id, repo.conversation(conv.id)!!.activeLeafId)
        repo.switchVersion(conv.id, original[1].id, 1)
        assertEquals(retry.last().id, repo.conversation(conv.id)!!.activeLeafId)

        val edited = repo.append(conv.id, "user", "修改问题", user.parentId)
        val editedAnswer = repo.append(conv.id, "assistant", "修改回答", edited.id)
        assertEquals(listOf(user, edited), ConversationRepository.siblings(repo.messages(conv.id), edited.id))
        repo.switchVersion(conv.id, edited.id, -1)
        assertEquals(retry.last().id, repo.conversation(conv.id)!!.activeLeafId)
        repo.switchVersion(conv.id, user.id, 1)
        assertEquals(editedAnswer.id, repo.conversation(conv.id)!!.activeLeafId)
        assertEquals(10, repo.messages(conv.id).size)
        restart()
        assertEquals(editedAnswer.id, repo.conversation(conv.id)!!.activeLeafId)
        assertEquals(10, repo.messages(conv.id).size)
    }

    @Test
    fun `context only workflow receipt stays out of visible timeline and version siblings`() {
        val conv = repo.create("回执")
        val user = repo.append(conv.id, "user", "帮我签到", null)
        // 回执可能在回答生成期间先落库，因此位于用户与回答之间。
        val receipt = repo.append(
            conv.id,
            WorkflowCompletionReport.CONTEXT_ONLY_ROLE,
            WorkflowCompletionReport.HEADER + "\n运行：r1\n结束状态：已完成",
            user.id
        )
        val answer = repo.append(conv.id, "assistant", "签到完成", receipt.id)
        val alternate = repo.append(conv.id, "assistant", "备选回答", user.id)
        val all = repo.messages(conv.id)

        assertEquals(answer.id, ConversationRepository.turnStart(all, answer.id)?.id)
        assertEquals(listOf(answer, alternate), ConversationRepository.siblings(all, answer.id))
        assertTrue(WorkflowCompletionReport.isContextMessage(receipt.role, receipt.content))

        val visible = ConversationRepository.path(all, answer.id)
            .filter { ConversationRepository.isVisibleMessage(it) }
        assertEquals(listOf(user.id, answer.id), visible.map { it.id })
        assertTrue(ConversationRepository.path(all, answer.id).any { it.id == receipt.id })

        repo.switchVersion(conv.id, answer.id, 1)
        assertEquals(alternate.id, repo.conversation(conv.id)!!.activeLeafId)
    }

    @Test
    fun `version boundaries zero and stale messages are no ops`() {
        val conv = repo.create("边界")
        val user = repo.append(conv.id, "user", "问题", null)
        val before = raw("home_conversations", conv.id)
        repo.switchVersion(conv.id, user.id, -1)
        repo.switchVersion(conv.id, user.id, 1)
        repo.switchVersion(conv.id, user.id, Int.MAX_VALUE)
        repo.switchVersion(conv.id, user.id, Int.MIN_VALUE)
        repo.switchVersion(conv.id, user.id, 0)
        repo.switchVersion(conv.id, "missing", 1)
        repo.switchVersion("missing", user.id, 1)
        assertEquals(before, raw("home_conversations", conv.id))
        assertEquals(emptyList(), repo.appendTurn(conv.id, user.id, emptyList()))
        assertEquals(before, raw("home_conversations", conv.id))
    }

    @Test
    fun `subtree deletion tombstones every descendant and falls back to surviving branch`() {
        val conv = repo.create("删除分支")
        val user = repo.append(conv.id, "user", "问题", null)
        val old = repo.appendTurn(conv.id, user.id, listOf("tool" to "旧工具", "assistant" to "旧答案"))
        val branch = repo.appendTurn(conv.id, user.id, listOf("tool" to "新工具", "note" to "新笔记", "assistant" to "新答案"))
        val child = repo.append(conv.id, "user", "后续", branch.last().id)
        val childA = repo.append(conv.id, "assistant", "分支 A", child.id)
        val childB = repo.append(conv.id, "assistant", "分支 B", child.id)
        sql("INSERT INTO notebook_pages(id, subjectId, title, content, createdAt, updatedAt) VALUES('note', 'subject', '笔记', '不得回滚工具副作用', 1, 1)")
        val beforeTime = repo.conversation(conv.id)!!.updatedAt
        repo.deleteSubtree(conv.id, branch.first().id)
        val deleted = (branch + listOf(child, childA, childB)).map { it.id }.toSet()
        assertEquals(deleted, tombstones().filter { it.table == "home_messages" }.map { it.id }.toSet())
        assertTrue(tombstones().all { it.deletedAt > beforeTime })
        assertEquals(listOf(user) + old, repo.messages(conv.id))
        assertEquals(old.last().id, repo.conversation(conv.id)!!.activeLeafId)
        assertEquals(1L, scalar("SELECT COUNT(*) FROM notebook_pages WHERE id = 'note' AND content = '不得回滚工具副作用'"))
        restart()
        assertEquals(old.last().id, repo.conversation(conv.id)!!.activeLeafId)
        assertEquals(deleted.size, tombstones().size)
        repo.deleteSubtree(conv.id, old.first().id)
        assertEquals(user.id, repo.conversation(conv.id)!!.activeLeafId)
        repo.deleteSubtree(conv.id, user.id)
        assertNull(repo.conversation(conv.id)!!.activeLeafId)
        assertTrue(repo.messages(conv.id).isEmpty())
    }

    @Test
    fun `deleting inactive branch preserves leaf and deleting conversation tombstones all versions`() {
        val conv = repo.create("全部版本")
        val other = repo.create("其它会话")
        val root = repo.append(conv.id, "user", "旧问题", null)
        val old = repo.append(conv.id, "assistant", "旧答案", root.id)
        val edited = repo.append(conv.id, "user", "新问题", null)
        val active = repo.append(conv.id, "assistant", "新答案", edited.id)
        val foreign = repo.append(other.id, "user", "不删除", null)
        repo.deleteSubtree(conv.id, root.id)
        assertEquals(active.id, repo.conversation(conv.id)!!.activeLeafId)
        repo.deleteConversation(conv.id)
        assertNull(repo.conversation(conv.id))
        assertTrue(repo.messages(conv.id).isEmpty())
        assertEquals(listOf(foreign), repo.messages(other.id))
        assertEquals(setOf(root.id, old.id, edited.id, active.id), tombstones().filter { it.table == "home_messages" }.map { it.id }.toSet())
        assertEquals(listOf(conv.id), tombstones().filter { it.table == "home_conversations" }.map { it.id })
        val before = tombstones()
        repo.deleteConversation(conv.id)
        repo.deleteSubtree(conv.id, root.id)
        assertEquals(before, tombstones())
        restart()
        assertNull(repo.conversation(conv.id))
        assertEquals(before, tombstones())
    }

    @Test
    fun `Android snake case JSON is read and message ordering has stable id tie break`() {
        seedConversation("android", 90, """, "active_leaf_id":"b"""")
        seedMessage("b", "android", "assistant", "a", 100, """, "tool_calls_json":"[]", "proactive_type":"NOTICE", "read_at":47""")
        seedMessage("a", "android", "user", null, 100)
        seedMessage("legacy", "android", "system", null, 50)
        val conv = repo.conversation("android")!!
        assertEquals(DesktopConversation("android", "安卓对话", 12, 90, "b"), conv)
        val all = repo.messages("android")
        assertEquals(listOf("legacy", "a", "b"), all.map { it.id })
        assertEquals("[]", all.last().toolCallsJson)
        assertNull(all.first().toolCallsJson)
        assertEquals(listOf("a", "b"), ConversationRepository.path(all, conv.activeLeafId).map { it.id })
        assertEquals("b", ConversationRepository.latestLeaf(all, "a"))
        assertEquals("b", ConversationRepository.latestLeaf(all, null))
        assertEquals("b", ConversationRepository.path(all, null).last().id)
        assertEquals("b", ConversationRepository.path(all, "stale").last().id)
        assertNull(ConversationRepository.latestLeaf(all, "stale"))
    }

    @Test
    fun `mutations preserve unknown conversation and message JSON fields`() {
        seedConversation("android", 100, """, "active_leaf_id":"user", "future":{"nested":[1,null,{"key":"值"}]}, "flag":true""")
        seedMessage("user", "android", "user", null, 101, """, "future_message":{"keep":true}, "read_at":42""")
        val original = raw("home_messages", "user")
        val unknown = json("home_conversations", "android")["future"].deepCopy()
        fun checkPreserved() {
            val row = raw("home_conversations", "android")!!
            val value = JsonParser.parseString(row.second).asJsonObject
            assertEquals(unknown, value["future"])
            assertTrue(value["flag"].asBoolean)
            assertEquals(12L, value["created_at"].asLong)
            assertEquals(row.first, value["updated_at"].asLong)
            assertEquals(original, raw("home_messages", "user"))
        }
        repo.rename("android", "桌面改名")
        checkPreserved()
        repo.setLeaf("android", null)
        assertTrue(json("home_conversations", "android")["active_leaf_id"].isJsonNull)
        checkPreserved()
        val first = repo.append("android", "assistant", "原答案", "user")
        checkPreserved()
        val turn = repo.appendTurn("android", "user", listOf("tool" to "查询", "assistant" to "重试"))
        checkPreserved()
        repo.switchVersion("android", turn.last().id, -1)
        assertEquals(first.id, repo.conversation("android")!!.activeLeafId)
        checkPreserved()
        repo.deleteSubtree("android", turn.first().id)
        checkPreserved()
        restart()
        checkPreserved()
    }

    @Test
    fun `missing or sync deleted conversations never receive writes or resurrect`() {
        val conv = repo.create("将被同步删除")
        repo.append(conv.id, "user", "问题", null)
        runBlocking {
            DesktopSyncLocalStore(db).applyTombstone("home_conversations", SyncTombstone("home_conversations", conv.id, Long.MAX_VALUE), false)
        }
        for (id in listOf(conv.id, "never-existed")) {
            assertFailsWith<IllegalArgumentException> { repo.append(id, "assistant", "迟到回复", null) }
            assertFailsWith<IllegalArgumentException> { repo.appendTurn(id, null, listOf("tool" to "迟到工具", "assistant" to "迟到回复")) }
            assertFailsWith<IllegalArgumentException> { repo.appendTurn(id, null, emptyList()) }
            assertFailsWith<IllegalArgumentException> { repo.rename(id, "不得复活") }
            assertFailsWith<IllegalArgumentException> { repo.setLeaf(id, null) }
            repo.switchVersion(id, "missing", 1)
            repo.deleteSubtree(id, "missing")
            repo.deleteConversation(id)
            assertNull(repo.conversation(id))
            assertTrue(repo.messages(id).isEmpty())
        }
        assertTrue(repo.conversations().isEmpty())
        assertTrue(tombstones().isEmpty())
    }

    @Test
    fun `cross conversation and invalid ancestry writes fail without partial changes`() {
        val conv = repo.create("本会话")
        val other = repo.create("其它")
        val foreign = repo.append(other.id, "user", "其它根", null)
        val before = raw("home_conversations", conv.id)
        for (parent in listOf(foreign.id, "missing")) {
            assertFailsWith<IllegalArgumentException> { repo.append(conv.id, "user", "非法", parent) }
            assertFailsWith<IllegalArgumentException> { repo.appendTurn(conv.id, parent, listOf("tool" to "非法")) }
            assertFailsWith<IllegalArgumentException> { repo.setLeaf(conv.id, parent) }
        }
        repo.deleteSubtree(conv.id, foreign.id)
        repo.switchVersion(conv.id, foreign.id, 1)
        assertEquals(before, raw("home_conversations", conv.id))
        assertTrue(repo.messages(conv.id).isEmpty())
        assertEquals(listOf(foreign), repo.messages(other.id))
        seedMessage("dangling", conv.id, "assistant", foreign.id, 10)
        assertFailsWith<IllegalArgumentException> { repo.append(conv.id, "user", "非法祖先", "dangling") }
        assertFailsWith<IllegalArgumentException> { repo.setLeaf(conv.id, "dangling") }
        seedMessage("cycle-a", conv.id, "tool", "cycle-b", 11)
        seedMessage("cycle-b", conv.id, "assistant", "cycle-a", 12)
        assertFailsWith<IllegalArgumentException> { repo.appendTurn(conv.id, "cycle-a", listOf("assistant" to "非法环")) }
        assertFailsWith<IllegalArgumentException> { repo.setLeaf(conv.id, "cycle-b") }
        assertEquals(before, raw("home_conversations", conv.id))
        assertTrue(tombstones().isEmpty())
    }

    @Test
    fun `pure tree helpers terminate on cycles and do not cross conversation boundaries`() {
        fun message(id: String, parent: String?, role: String = "assistant", conv: String = "c", time: Long = 1) =
            DesktopMessage(id, conv, role, id, time, parent)
        val user = message("user", null, "user")
        val tool = message("tool", user.id, "tool", time = 2)
        val answer = message("answer", tool.id, time = 3)
        val foreignChild = message("foreign", answer.id, conv = "other", time = 100)
        val foreignSibling = message("foreign-sibling", user.id, conv = "other", time = 101)
        val all = listOf(foreignChild, answer, user, foreignSibling, tool)
        assertEquals(listOf(user, tool, answer), ConversationRepository.path(all, answer.id))
        assertEquals(answer.id, ConversationRepository.latestLeaf(all, user.id))
        assertEquals(tool, ConversationRepository.turnStart(all, answer.id))
        assertEquals(listOf(tool), ConversationRepository.siblings(all, answer.id))
        assertEquals(listOf(foreignChild), ConversationRepository.path(all, foreignChild.id))
        assertTrue(ConversationRepository.path(all, null).isEmpty())
        assertTrue(ConversationRepository.path(all, "missing").isEmpty())
        assertNull(ConversationRepository.latestLeaf(all, null))
        val cycle = listOf(message("a", "b"), message("b", "a"))
        assertEquals(2, ConversationRepository.path(cycle, "a").size)
        assertEquals("b", ConversationRepository.latestLeaf(cycle, "a"))
        assertNull(ConversationRepository.turnStart(cycle, "a"))
        assertTrue(ConversationRepository.siblings(cycle, "a").isEmpty())
        assertTrue(ConversationRepository.path(emptyList(), null).isEmpty())
        assertNull(ConversationRepository.turnStart(all, "missing"))
        assertTrue(ConversationRepository.siblings(all, "missing").isEmpty())
    }

    @Test
    fun `deletion handles null stale and cyclic active paths safely`() {
        val conv = repo.create("回退")
        val first = repo.append(conv.id, "user", "保留", null)
        val second = repo.append(conv.id, "user", "删除", null)
        repo.setLeaf(conv.id, null)
        repo.deleteSubtree(conv.id, second.id)
        assertEquals(first.id, repo.conversation(conv.id)!!.activeLeafId)
        seedConversation(conv.id, repo.conversation(conv.id)!!.updatedAt, """, "active_leaf_id":"missing"""")
        val extra = repo.append(conv.id, "assistant", "将删除", first.id)
        seedConversation(conv.id, repo.conversation(conv.id)!!.updatedAt, """, "active_leaf_id":"missing"""")
        repo.deleteSubtree(conv.id, extra.id)
        assertEquals(first.id, repo.conversation(conv.id)!!.activeLeafId)
        seedMessage("cycle-a", conv.id, "tool", "cycle-b", 100)
        seedMessage("cycle-b", conv.id, "assistant", "cycle-a", 101)
        seedConversation(conv.id, repo.conversation(conv.id)!!.updatedAt, """, "active_leaf_id":"cycle-b"""")
        repo.deleteSubtree(conv.id, "cycle-a")
        assertEquals(listOf(first), repo.messages(conv.id))
        assertEquals(first.id, repo.conversation(conv.id)!!.activeLeafId)
        assertTrue(tombstones().map { it.id }.containsAll(listOf("cycle-a", "cycle-b")))
    }

    @Test
    fun `appendTurn advances leaf once and failed message insert rolls back entire turn`() {
        val conv = repo.create("事务")
        val user = repo.append(conv.id, "user", "问题", null)
        sql("CREATE TEMP TABLE leaf_updates(n INTEGER)")
        sql("INSERT INTO leaf_updates VALUES(0)")
        sql("CREATE TEMP TRIGGER count_leaf AFTER UPDATE ON home_conversations BEGIN UPDATE leaf_updates SET n = n + 1; END")
        val turn = repo.appendTurn(conv.id, user.id, listOf("tool" to "调用", "note" to "记录", "assistant" to "回答"))
        assertEquals(1L, scalar("SELECT n FROM leaf_updates"))
        assertEquals(listOf(user.id, turn[0].id, turn[1].id), turn.map { it.parentId })
        assertTrue(turn.zipWithNext().all { (a, b) -> b.timestamp > a.timestamp })
        assertEquals(turn.last().id, repo.conversation(conv.id)!!.activeLeafId)
        val before = raw("home_conversations", conv.id)
        sql("CREATE TEMP TRIGGER fail_insert BEFORE INSERT ON home_messages WHEN instr(NEW.data, 'ROLLBACK_ME') > 0 BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        assertFailsWith<SQLException> {
            repo.appendTurn(conv.id, user.id, listOf("tool" to "先写入", "assistant" to "ROLLBACK_ME"))
        }
        assertEquals(listOf(user) + turn, repo.messages(conv.id))
        assertEquals(before, raw("home_conversations", conv.id))
        assertEquals(1L, scalar("SELECT n FROM leaf_updates"))
        assertFailsWith<SQLException> { repo.append(conv.id, "assistant", "ROLLBACK_ME", user.id) }
        assertEquals(before, raw("home_conversations", conv.id))
    }

    @Test
    fun `failed leaf update or delete rolls back messages and tombstones`() {
        val conv = repo.create("事务回滚")
        val user = repo.append(conv.id, "user", "问题", null)
        val answer = repo.append(conv.id, "assistant", "回答", user.id)
        val before = raw("home_conversations", conv.id)
        sql("CREATE TEMP TRIGGER fail_update BEFORE UPDATE ON home_conversations BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        assertFailsWith<SQLException> { repo.append(conv.id, "assistant", "不得残留", user.id) }
        assertFailsWith<SQLException> { repo.appendTurn(conv.id, user.id, listOf("tool" to "不得残留", "assistant" to "不得残留")) }
        assertFailsWith<SQLException> { repo.deleteSubtree(conv.id, answer.id) }
        assertEquals(listOf(user, answer), repo.messages(conv.id))
        assertEquals(before, raw("home_conversations", conv.id))
        assertTrue(tombstones().isEmpty())
        sql("CREATE TEMP TRIGGER fail_delete BEFORE DELETE ON home_conversations BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        assertFailsWith<SQLException> { repo.deleteConversation(conv.id) }
        assertEquals(listOf(user, answer), repo.messages(conv.id))
        assertEquals(before, raw("home_conversations", conv.id))
        assertTrue(tombstones().isEmpty())
    }

    @Test
    fun `timestamps exceed sync watermark future rows and tombstones even after restart`() {
        val future = System.currentTimeMillis() + 60_000
        DesktopSyncConfigStore(db).watermarkChat = future
        val conv = repo.create("时钟")
        assertTrue(conv.updatedAt > future)
        var previous = conv.updatedAt
        repeat(30) {
            repo.rename(conv.id, "同毫秒写入 $it")
            val current = repo.conversation(conv.id)!!.updatedAt
            assertTrue(current > previous)
            previous = current
        }
        restart()
        val user = repo.append(conv.id, "user", "重启继续递增", null)
        assertTrue(user.timestamp > previous)
        val rows = runBlocking { DesktopSyncLocalStore(db).rowsUpdatedSince("home_messages", previous) }
        assertEquals(listOf(user.id), rows.map { it.id })
        assertEquals(user.timestamp, rows.single().updatedAt)
        assertEquals(user.timestamp, json("home_messages", user.id)["updatedAt"].asLong)
        previous = repo.conversation(conv.id)!!.updatedAt
        repo.deleteConversation(conv.id)
        assertTrue(tombstones().all { it.deletedAt > previous })
        val deletedAt = tombstones().maxOf { it.deletedAt }
        restart()
        val afterDelete = repo.create("墓碑后写入")
        assertTrue(afterDelete.updatedAt > deletedAt)
        DesktopSyncConfigStore(db).watermarkChat = future + 1_000
        repo.setLeaf(afterDelete.id, null)
        assertTrue(repo.conversation(afterDelete.id)!!.updatedAt > future + 1_000)
    }

    @Test
    fun `chat rows branches images and tombstones round trip through existing sync store`() = runBlocking {
        val conversation = repo.create("同步对话")
        val user = repo.append(conversation.id, "user", "![图](data:image/png;base64,dGVzdA==)", null)
        val first = repo.appendTurn(conversation.id, user.id, listOf("tool" to "工具轨迹", "assistant" to "旧回答"))
        val retry = repo.appendTurn(conversation.id, user.id, listOf("assistant" to "新回答"))
        val local = DesktopSyncLocalStore(db)
        val peerDb = LingjiDesktopDb(File(directory, "simulated-peer.db"))
        try {
            val peer = DesktopSyncLocalStore(peerDb)
            val peerRepo = ConversationRepository(peerDb)
            for (table in listOf("home_conversations", "home_messages")) {
                local.allRows(table).forEach { assertTrue(peer.applyRow(table, it, true)) }
            }
            assertEquals(repo.conversation(conversation.id), peerRepo.conversation(conversation.id))
            assertEquals(repo.messages(conversation.id), peerRepo.messages(conversation.id))
            val watermark = repo.conversation(conversation.id)!!.updatedAt
            repo.deleteSubtree(conversation.id, retry.first().id)
            local.rowsUpdatedSince("home_conversations", watermark).forEach { peer.applyRow(it.table, it, true) }
            local.tombstonesSince(watermark).forEach { peer.applyTombstone(it.table, it, true) }
            assertEquals(first.last().id, peerRepo.conversation(conversation.id)!!.activeLeafId)
            assertEquals(repo.messages(conversation.id), peerRepo.messages(conversation.id))
            repo.deleteConversation(conversation.id)
            local.tombstonesSince(watermark).forEach { peer.applyTombstone(it.table, it, true) }
            assertNull(peerRepo.conversation(conversation.id))
            assertTrue(peerRepo.messages(conversation.id).isEmpty())
        } finally { peerDb.close() }
    }

    /**
     * 中断落库的半截回答：和完整回答走同一条写入路径，因此结构上与旧数据同形。
     *
     * 回归的是「再发一句，那半截从屏幕上消失、也没进上下文」。桌面没有专门的中断分支：
     * [LingentController] 在 onInterrupted 里把带标记的正文交给 `appendTurn`，
     * 所以这里验的是「这条行留在活动路径上 → 下一轮挂在它后面 → 内容原样进历史」。
     */
    @Test
    fun `interrupted half answer stays on the active path and feeds the next turn`() {
        val conv = repo.create("中断")
        val user = repo.append(conv.id, "user", "讲讲灵记的版本", null)
        val partial = ChatInterruption.mark("灵记的历史可以追溯到三个版本，第一个", "已停止生成")
        val turn = repo.appendTurn(
            conv.id, user.id,
            listOf("tool" to "查询版本表", "assistant" to partial),
            assistantThinkingMs = 1_200L
        )
        val half = turn.last()
        val rawBefore = raw("home_messages", half.id)

        assertEquals(half.id, repo.conversation(conv.id)!!.activeLeafId)
        assertEquals(listOf(user.id, turn[0].id, half.id), ConversationRepository.path(repo.messages(conv.id), half.id).map { it.id })
        assertTrue(ChatInterruption.isInterrupted(half.content))
        // 思考用时照旧落库：半截和完整回答共用同一套派生字段
        assertEquals(1_200L, half.thinkingMs)

        // 再发一句：新问题挂在半截后面，半截既不被覆盖也不被丢弃
        val followUp = repo.append(conv.id, "user", "接着说", half.id)
        assertEquals(rawBefore, raw("home_messages", half.id))
        val history = ConversationRepository.path(repo.messages(conv.id), followUp.id)
        assertEquals(listOf(user.id, turn[0].id, half.id, followUp.id), history.map { it.id })
        assertTrue(ChatInterruption.isInterrupted(history[2].content))
        assertEquals("灵记的历史可以追溯到三个版本，第一个", ChatInterruption.strip(history[2].content))
        // 中间行不进模型上下文，半截进：不会和过程记录重复一遍
        assertEquals(
            listOf("user", "assistant", "user"),
            LingentController.modelHistory(history).map { it.role }
        )

        restart()
        assertEquals(half.id, ConversationRepository.path(repo.messages(conv.id), repo.conversation(conv.id)!!.activeLeafId!!)[2].id)
    }

    /** 重试那半截：新版是同一回合的兄弟版本，活动路径只有一条回答，不会半截与全文平铺。 */
    @Test
    fun `retry after an interruption versions the answer instead of appending a second half`() {
        val conv = repo.create("中断重试")
        val user = repo.append(conv.id, "user", "讲讲版本", null)
        val half = repo.append(conv.id, "assistant", ChatInterruption.mark("说到第二个版本", "连接被重置"), user.id)
        val retried = repo.appendTurn(conv.id, user.id, listOf("assistant" to "这次写完了，一共三个版本。")).single()

        assertEquals(listOf(half.id, retried.id), ConversationRepository.siblings(repo.messages(conv.id), retried.id).map { it.id })
        assertEquals(retried.id, repo.conversation(conv.id)!!.activeLeafId)
        assertEquals(listOf(user.id, retried.id), ConversationRepository.path(repo.messages(conv.id), retried.id).map { it.id })
        assertTrue(repo.messages(conv.id).any { it.id == half.id && ChatInterruption.isInterrupted(it.content) })

        // 切回上一版时半截仍然完整可见，不会重排或丢失
        repo.switchVersion(conv.id, half.id, 1)
        assertEquals(retried.id, repo.conversation(conv.id)!!.activeLeafId)
        repo.switchVersion(conv.id, retried.id, -1)
        assertEquals(half.id, repo.conversation(conv.id)!!.activeLeafId)
        assertEquals(2, repo.messages(conv.id).count { it.role == "assistant" })
    }

    @Test
    fun `synced due is hidden from display export and model without rewriting its ancestry`() {
        seedConversation("notice", 100, """, "active_leaf_id":"urgent"""")
        seedMessage("due", "notice", "system", null, 101,
            """, "proactive_type":"NOTICE", "event_key":"notice:n:due", "future":{"keep":true}""",
            content = "内部任务：给自己设下一天提醒")
        seedMessage("answer", "notice", "assistant", "due", 102,
            """, "proactive_type":"NOTICE", "event_key":"notice:n:answer"""", content = "晚安，明天见。")
        seedMessage("confirm", "notice", "system", "answer", 103,
            """, "proactive_type":"CONFIRM", "event_key":"confirm:day:1"""", content = "记下这个习惯吗？")
        seedMessage("chat", "notice", "system", "confirm", 104,
            """, "proactive_type":"CHAT", "event_key":"chat:day:1"""", content = "今天过得怎么样？")
        seedMessage("urgent", "notice", "system", "chat", 105,
            """, "proactive_type":"URGENT", "event_key":"urgent:day:1"""", content = "快到出发时间了。")
        val original = repo.messages("notice").associate { it.id to raw("home_messages", it.id) }
        val originalConversation = raw("home_conversations", "notice")
        restart()

        val all = repo.messages("notice")
        val path = ConversationRepository.path(all, repo.conversation("notice")!!.activeLeafId)
        assertEquals(listOf("due", "answer", "confirm", "chat", "urgent"), path.map { it.id })
        assertEquals("NOTICE", all.first().proactiveSource)
        assertEquals("notice:n:due", all.first().eventKey)
        val visible = path.filter { ConversationRepository.isVisibleMessage(it) }
        assertEquals(listOf("answer", "confirm", "chat", "urgent"), visible.map { it.id })
        val history = LingentController.modelHistory(path)
        assertEquals(List(4) { "assistant" }, history.map { it.role })
        assertEquals(visible.map { it.content }, history.map { it.content })
        assertEquals("# 提醒\n\n" + visible.joinToString("\n\n---\n\n") { "## ${it.role}\n\n${it.content}" },
            LingentController.exportMarkdown("提醒", path))
        assertEquals(originalConversation, raw("home_conversations", "notice"))
        assertEquals(original, all.associate { it.id to raw("home_messages", it.id) })
        assertTrue(tombstones().isEmpty())

        val user = repo.append("notice", "user", "记吧", repo.conversation("notice")!!.activeLeafId)
        val reply = repo.append("notice", "assistant", "已记下。", user.id)
        assertEquals("urgent", user.parentId)
        val continued = ConversationRepository.path(repo.messages("notice"), reply.id)
        assertEquals(path.map { it.id } + listOf(user.id, reply.id), continued.map { it.id })
        assertEquals(listOf("assistant", "assistant", "assistant", "assistant", "user", "assistant"),
            LingentController.modelHistory(continued).map { it.role })
        assertEquals(original, all.associate { it.id to raw("home_messages", it.id) })
    }

    @Test
    fun `due nodes are skipped by turn and version navigation while descendants stay reachable`() {
        seedConversation("versions", 100, """, "active_leaf_id":"answer"""")
        seedMessage("user", "versions", "user", null, 101)
        seedMessage("due", "versions", "system", "user", 102,
            """, "proactive_type":"NOTICE", "event_key":"notice:n:due"""")
        seedMessage("answer", "versions", "assistant", "due", 103,
            """, "proactive_type":"NOTICE", "event_key":"notice:n:answer"""")
        val followUp = repo.append("versions", "user", "继续", "answer")
        val followAnswer = repo.append("versions", "assistant", "继续回答", followUp.id)
        val alternate = repo.append("versions", "assistant", "另一版本", "user")
        val originalDue = raw("home_messages", "due")
        val all = repo.messages("versions")
        assertEquals("answer", ConversationRepository.turnStart(all, "answer")?.id)
        assertEquals(listOf("answer", alternate.id), ConversationRepository.siblings(all, "answer").map { it.id })
        repo.switchVersion("versions", alternate.id, -1)
        assertEquals(followAnswer.id, repo.conversation("versions")!!.activeLeafId)
        assertEquals(listOf("user", "answer", followUp.id, followAnswer.id),
            ConversationRepository.path(repo.messages("versions"), followAnswer.id)
                .filter { ConversationRepository.isVisibleMessage(it) }.map { it.id })
        repo.switchVersion("versions", "answer", 1)
        assertEquals(alternate.id, repo.conversation("versions")!!.activeLeafId)
        assertEquals(originalDue, raw("home_messages", "due"))
        assertTrue(tombstones().isEmpty())
    }

    @Test
    fun `visibility uses exact role and event key and keeps workflow model context`() {
        val base = DesktopMessage("m", "c", "system", "普通提醒", 1L, null, proactiveSource = "NOTICE")
        val cases = listOf(
            base.copy(eventKey = "notice:x:due") to false,
            base.copy(eventKey = "notice:due") to false,
            base.copy(eventKey = "notice:x:due", proactiveSource = "") to false,
            base.copy(role = "assistant", eventKey = "notice:x:due") to true,
            base.copy(role = "user", eventKey = "notice:x:due") to true,
            base.copy(role = "System", eventKey = "notice:x:due") to true,
            base.copy(eventKey = "Notice:x:due") to true,
            base.copy(eventKey = "notice:x:Due") to true,
            base.copy(eventKey = "notice:x:due:extra") to true,
            base.copy(eventKey = "other:notice:x:due") to true,
            base.copy(eventKey = "notice:x:answer") to true,
            base.copy(eventKey = "notice:x:failed:1") to true,
            base.copy(eventKey = "confirm:x:due", proactiveSource = "CONFIRM") to true,
            base.copy(eventKey = "") to true,
            base to true
        )
        cases.forEach { (message, expected) ->
            assertEquals(expected, ConversationRepository.isVisibleMessage(message), "${message.role} / ${message.eventKey}")
            assertEquals(expected, LingentController.modelHistory(listOf(message)).isNotEmpty())
        }
        val receipt = base.copy(role = WorkflowCompletionReport.CONTEXT_ONLY_ROLE, content = "工作流回执")
        val legacyReceipt = base.copy(content = WorkflowCompletionReport.HEADER + "\n运行结束")
        listOf(receipt, legacyReceipt).forEach {
            assertTrue(!ConversationRepository.isVisibleMessage(it))
            assertEquals("user", LingentController.modelHistory(listOf(it)).single().role)
            assertEquals("# 回执\n\n", LingentController.exportMarkdown("回执", listOf(it)))
        }
    }

    private fun restart() {
        db.close()
        db = LingjiDesktopDb(file)
        repo = ConversationRepository(db)
    }

    private fun seedConversation(id: String, updated: Long, extra: String = "") {
        val payload = """{"id":"$id","title":"安卓对话","created_at":12,"updated_at":$updated$extra}"""
        runBlocking { DesktopSyncLocalStore(db).applyRow("home_conversations", SyncRow("home_conversations", id, updated, payload), false) }
    }

    private fun seedMessage(
        id: String, conv: String, role: String, parent: String?, time: Long,
        extra: String = "", content: String = "安卓内容"
    ) {
        val parentJson = if (parent == null) "null" else "\"$parent\""
        val payload = """{"id":"$id","conversation_id":"$conv","role":"$role","content":${JsonPrimitive(content)},"timestamp":$time,"updatedAt":$time,"parent_id":$parentJson$extra}"""
        runBlocking { DesktopSyncLocalStore(db).applyRow("home_messages", SyncRow("home_messages", id, time, payload), false) }
    }

    private fun tombstones(): List<SyncTombstone> = runBlocking {
        DesktopSyncLocalStore(db).tombstonesSince(-1).sortedWith(compareBy<SyncTombstone> { it.table }.thenBy { it.id })
    }

    private fun raw(table: String, id: String): Pair<Long, String>? = db.read { c ->
        c.prepareStatement("SELECT updatedAt, data FROM $table WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) to rs.getString(2) else null }
        }
    }

    private fun json(table: String, id: String): JsonObject =
        JsonParser.parseString(assertNotNull(raw(table, id)).second).asJsonObject

    private fun sql(statement: String) = db.write { c -> c.createStatement().use { it.execute(statement) }; Unit }

    private fun scalar(statement: String): Long = db.read { c ->
        c.createStatement().use { st -> st.executeQuery(statement).use { rs -> rs.next(); rs.getLong(1) } }
    }
}
