package com.lingji.app.data.sync

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.FragmentDao
import com.lingji.app.data.db.dao.FolderDao
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.dao.ModelConfigDao
import com.lingji.app.data.db.dao.NotebookPageDao
import com.lingji.app.data.db.dao.SettingsDao
import com.lingji.app.data.db.dao.SubjectDao
import com.lingji.app.data.db.dao.SubjectSummaryDao
import com.lingji.app.data.db.dao.SyncTombstoneDao
import com.lingji.app.data.db.dao.TodoItemDao
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import com.lingji.app.data.db.entities.SubjectEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity
import com.lingji.app.data.remote.UpdateChecker
import com.lingji.app.data.remote.sync.AssetUploadPlan
import com.lingji.app.data.remote.sync.SyncApi
import com.lingji.app.data.remote.sync.SyncServerInfo
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 云同步分类开关的客户端门控：
 * 关掉工作流 / 对话记录时既不收集也不应用对应表；打开时正常往返；互不影响。
 */
class SyncCategoryGatingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var configStore: SyncConfigStore
    private lateinit var agentRows: AgentSyncRows
    private lateinit var api: SyncApi
    private lateinit var subjectDao: SubjectDao
    private lateinit var fragmentDao: FragmentDao
    private lateinit var pageDao: NotebookPageDao
    private lateinit var folderDao: FolderDao
    private lateinit var homeChatDao: HomeChatDao
    private lateinit var diaryDao: DiaryDao
    private lateinit var summaryDao: SubjectSummaryDao
    private lateinit var tombstoneDao: SyncTombstoneDao
    private lateinit var todoItemDao: TodoItemDao
    private lateinit var modelConfigDao: ModelConfigDao
    private lateinit var settingsDao: SettingsDao
    private lateinit var workflowDao: WorkflowDao
    private lateinit var updateChecker: UpdateChecker
    private lateinit var repository: SyncRepository

    private lateinit var filesDir: File
    private val payloads = mutableListOf<JsonObject>()
    private var response: JsonObject = JsonObject()

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Before
    fun setUp() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.w(any(), any<String>()) } returns 0
        filesDir = tmp.newFolder("files")
        configStore = SyncConfigStore(contextWithFakePrefs())
        configStore.deviceId = "LJ-TEST-0001"
        configStore.host = "127.0.0.1"
        configStore.port = 8765
        configStore.token = ""
        // 老版本升级上来的典型状态：笔记类已同步到 50，工作流/对话尚未单独记录
        configStore.watermarkNotes = 50
        configStore.watermarkModels = 50
        configStore.watermarkTokens = 50
        configStore.workflowBaselineDone = true

        api = mockk()
        every { api.serverInfo(any(), any()) } returns
            SyncServerInfo(serverTime = 0, schemaVersion = SyncProtocol.SCHEMA_VERSION)
        every { api.sync(any(), any(), any()) } answers {
            payloads += thirdArg<JsonObject>()
            response
        }
        // v6：资产分片接口。未涉及资产的用例不会调用；工作流开时用空 missing 直接 complete。
        every { api.initAssetUpload(any(), any(), any(), any(), any()) } returns
            AssetUploadPlan(uploadId = "u", chunkSize = 4 * 1024 * 1024, missing = emptyList())
        every { api.uploadAssetChunk(any(), any(), any(), any(), any(), any(), any()) } just Runs
        every { api.completeAssetUpload(any(), any(), any()) } just Runs

        subjectDao = mockk(relaxed = true)
        fragmentDao = mockk(relaxed = true)
        pageDao = mockk(relaxed = true)
        folderDao = mockk(relaxed = true)
        homeChatDao = mockk(relaxed = true)
        diaryDao = mockk(relaxed = true)
        summaryDao = mockk(relaxed = true)
        tombstoneDao = mockk(relaxed = true)
        todoItemDao = mockk(relaxed = true)
        modelConfigDao = mockk(relaxed = true)
        settingsDao = mockk(relaxed = true)
        workflowDao = mockk(relaxed = true)
        updateChecker = mockk(relaxed = true)
        every { updateChecker.getTokenSnapshot() } returns UpdateChecker.TokenSnapshot()
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns filesDir

        agentRows = mockk(relaxed = true)
        repository = SyncRepository(
            configStore = configStore,
            api = api,
            subjectDao = subjectDao,
            fragmentDao = fragmentDao,
            pageDao = pageDao,
            folderDao = folderDao,
            homeChatDao = homeChatDao,
            diaryDao = diaryDao,
            agentRows = agentRows,
            summaryDao = summaryDao,
            tombstoneDao = tombstoneDao,
            todoItemDao = todoItemDao,
            modelConfigDao = modelConfigDao,
            settingsDao = settingsDao,
            workflowDao = workflowDao,
            context = context,
            updateChecker = updateChecker,
            reminderScheduler = mockk(relaxed = true)
        )
    }

    // ── 开关关：不传不拉 ──

    @Test
    fun `workflow switch off neither pushes nor pulls`() = runTest {
        configStore.syncNotes = true
        configStore.syncWorkflows = false
        configStore.syncChat = false
        response = responseWith(
            "agent_workflows" to listOf(workflowJson("w1", 900)),
            "workflow_nodes" to listOf(nodeJson("n1", "w1", 900)),
            tombstones = listOf(tombstoneJson("agent_workflows", "w2", 950))
        )

        val result = repository.syncNow()

        assertTrue("result=$result", result is SyncResult.Success)
        val sent = payloads.single().getAsJsonObject("changes")
        assertFalse(sent.has("agent_workflows"))
        assertFalse(sent.has("workflow_nodes"))
        assertFalse(sent.has("workflow_assets"))
        assertFalse(payloads.single().getAsJsonArray("tombstones").any { it.asJsonObject.get("tbl").asString == "agent_workflows" })

        coVerify(exactly = 0) { workflowDao.getAllOnce() }
        coVerify(exactly = 0) { workflowDao.insert(any()) }
        coVerify(exactly = 0) { workflowDao.insertNode(any()) }
        coVerify(exactly = 0) { workflowDao.deleteById(any()) }
        coVerify(exactly = 0) { workflowDao.deleteNodesByWorkflow(any()) }
        assertEquals(0L, configStore.watermarkWorkflows)
    }

    @Test
    fun `chat switch off neither pushes nor pulls lingent conversations`() = runTest {
        configStore.syncNotes = true
        configStore.syncWorkflows = false
        configStore.syncChat = false
        response = responseWith(
            "home_conversations" to listOf(conversationJson("c1", 900)),
            "home_messages" to listOf(messageJson("m1", "c1", 900)),
            tombstones = listOf(tombstoneJson("home_conversations", "c2", 950))
        )

        val result = repository.syncNow()

        assertTrue("result=$result", result is SyncResult.Success)
        val sent = payloads.single().getAsJsonObject("changes")
        assertFalse(sent.has("home_conversations"))
        assertFalse(sent.has("home_messages"))

        coVerify(exactly = 0) { homeChatDao.getConversationsUpdatedSince(any()) }
        coVerify(exactly = 0) { homeChatDao.getMessagesUpdatedSince(any()) }
        coVerify(exactly = 0) { homeChatDao.insertConversation(any()) }
        coVerify(exactly = 0) { homeChatDao.insertMessage(any()) }
        coVerify(exactly = 0) { homeChatDao.deleteConversation(any()) }
        assertEquals(50L, configStore.watermarkChat)
    }

    // ── 开关开：往返一致 ──

    @Test
    fun `workflow switch on round trips workflows nodes and assets`() = runTest {
        configStore.syncNotes = false
        configStore.syncWorkflows = true
        configStore.syncChat = false
        configStore.watermarkWorkflows = 0

        val assetDir = File(filesDir, "workflows/w1/assets").apply { mkdirs() }
        val now = System.currentTimeMillis() - 10_000
        File(assetDir, "a.png").writeBytes(byteArrayOf(1, 2, 3))
        coEvery { workflowDao.getAllOnce() } returns listOf(
            AgentWorkflowEntity("w1", "流程", "desc", now, now)
        )
        coEvery { workflowDao.getNodesOnce("w1") } returns listOf(
            WorkflowNodeEntity("n1", "w1", 0, "开始", "# 开始", now, now)
        )

        response = responseWith(
            "agent_workflows" to listOf(workflowJson("w2", 800)),
            "workflow_nodes" to listOf(nodeJson("n2", "w2", 800)),
            "workflow_assets" to listOf(assetJson("w2/b.png", "w2", "b.png", 800, "AQID"))
        )

        val result = repository.syncNow()

        assertTrue("result=$result", result is SyncResult.Success)
        val sent = payloads.single().getAsJsonObject("changes")
        assertEquals("w1", sent.getAsJsonArray("agent_workflows")[0].asJsonObject.get("id").asString)
        assertEquals("n1", sent.getAsJsonArray("workflow_nodes")[0].asJsonObject.get("id").asString)
        assertEquals(1, sent.getAsJsonArray("workflow_assets").size())
        val assetRow = sent.getAsJsonArray("workflow_assets")[0].asJsonObject
        assertEquals("w1/a.png", assetRow.get("id").asString)
        // v6：不再内嵌 base64，只带大小与整张 sha256（[1,2,3] 的 SHA-256）
        assertEquals(3L, assetRow.get("size").asLong)
        assertEquals("chunked", assetRow.get("storage").asString)
        assertEquals(
            "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81",
            assetRow.get("sha256").asString
        )

        coVerify { workflowDao.insert(any()) }
        assertTrue(configStore.watermarkWorkflows >= now)
    }

    @Test
    fun `chat switch on round trips conversations and messages`() = runTest {
        configStore.syncNotes = false
        configStore.syncWorkflows = false
        configStore.syncChat = true
        configStore.watermarkChat = 0

        val now = System.currentTimeMillis() - 10_000
        coEvery { homeChatDao.getConversationsUpdatedSince(0) } returns listOf(
            HomeConversationEntity("c1", "对话", now, now)
        )
        coEvery { homeChatDao.getMessagesUpdatedSince(0) } returns listOf(
            HomeMessageEntity("m1", "c1", "user", "你好", null, now, now)
        )
        coEvery { homeChatDao.getConversationById("c2") } returns HomeConversationEntity("c2", "远端", 800, 800)
        coEvery { homeChatDao.updateConversationFull(any(), any(), any(), any(), any()) } returns 0

        response = responseWith(
            "home_conversations" to listOf(conversationJson("c2", 800)),
            "home_messages" to listOf(messageJson("m2", "c2", 800))
        )

        val result = repository.syncNow()

        assertTrue("result=$result", result is SyncResult.Success)
        val sent = payloads.single().getAsJsonObject("changes")
        assertEquals("c1", sent.getAsJsonArray("home_conversations")[0].asJsonObject.get("id").asString)
        assertEquals("m1", sent.getAsJsonArray("home_messages")[0].asJsonObject.get("id").asString)
        // 已读时间不随同步上行
        assertEquals(0L, sent.getAsJsonArray("home_messages")[0].asJsonObject.get("read_at").asLong)

        coVerify { homeChatDao.insertConversation(any()) }
        coVerify { homeChatDao.insertMessage(any()) }
        assertTrue(configStore.watermarkChat >= now)
        coVerify(exactly = 0) { subjectDao.getUpdatedSince(any()) }
    }

    // ── 互不影响 ──

    @Test
    fun `workflow switch off does not affect note sync`() = runTest {
        configStore.syncNotes = true
        configStore.syncWorkflows = false
        configStore.syncChat = false
        val now = System.currentTimeMillis() - 10_000
        coEvery { subjectDao.getUpdatedSince(50) } returns listOf(
            SubjectEntity(
                id = "s1",
                title = "笔记",
                type = "fragment",
                aggregatedNote = "",
                prevAggregatedNote = null,
                studyPlan = "",
                createdAt = now,
                updatedAt = now
            )
        )

        response = responseWith(
            "subjects" to listOf(subjectJson("s2", 700))
        )

        val result = repository.syncNow()

        assertTrue("result=$result", result is SyncResult.Success)
        assertEquals("pushed=${(result as SyncResult.Success).pushed} pulled=${(result as SyncResult.Success).pulled}", 1, (result as SyncResult.Success).pulled)
        val sent = payloads.single().getAsJsonObject("changes")
        assertEquals("s1", sent.getAsJsonArray("subjects")[0].asJsonObject.get("id").asString)
        assertFalse(sent.has("agent_workflows"))
        coVerify { subjectDao.insert(any()) }
        assertTrue(configStore.watermarkNotes >= now)
    }

    @Test
    fun agentLeaseAndPreUpgradeMemoriesTravelWithNotes() = runTest {
        configStore.syncNotes = true
        configStore.lastRev = 9
        val memory = com.lingji.app.data.db.entities.AgentMemoryEntity("m", "old", "fact", 4, 4)
        coEvery { agentRows.rows(-1) } returns listOf(AgentSyncRows.Row("agent_memories", "m", 4, memory))
        val lease = JsonObject().apply { addProperty("op", "begin") }
        response = responseWith().apply {
            add("agent", JsonObject().apply { addProperty("active", false) })
        }
        val result = repository.syncNow(lease) as SyncResult.Success
        assertFalse(result.agent!!["active"].asBoolean)
        val sent = payloads.single()
        assertEquals(lease, sent["agent"])
        assertEquals(0L, sent["lastRev"].asLong)
        assertEquals("m", sent["changes"].asJsonObject["agent_memories"].asJsonArray[0].asJsonObject["id"].asString)
        assertTrue(configStore.agentMigrated)
        repository.syncNow()
        assertEquals(10L, payloads.last()["lastRev"].asLong)
        assertFalse(payloads.last()["changes"].asJsonObject.has("agent_memories"))
    }

    @Test
    fun disabledNotesDoNotLeakAgentMemoriesOrApplyRemoteDeletions() = runTest {
        configStore.syncNotes = false
        configStore.syncChat = true
        response = responseWith("agent_memories" to listOf(JsonObject()),
            tombstones = listOf(tombstoneJson("agent_memories", "m", 20)))
        assertTrue(repository.syncNow() is SyncResult.Success)
        coVerify(exactly = 0) { agentRows.rows(any()) }
        coVerify(exactly = 0) { agentRows.apply(any()) }
        coVerify(exactly = 0) { agentRows.delete(any(), any()) }
    }

    // ── 辅助 ──

    private fun responseWith(
        vararg tables: Pair<String, List<JsonObject>>,
        tombstones: List<JsonObject> = emptyList()
    ): JsonObject = JsonObject().apply {
        addProperty("rev", 10)
        add("changes", JsonObject().apply {
            tables.forEach { (tbl, rows) ->
                add(tbl, JsonArray().apply { rows.forEach { add(it) } })
            }
        })
        add("tombstones", JsonArray().apply { tombstones.forEach { add(it) } })
    }

    private fun workflowJson(id: String, updatedAt: Long) = JsonObject().apply {
        addProperty("id", id)
        addProperty("name", "流程")
        addProperty("description", "")
        addProperty("createdAt", updatedAt)
        addProperty("updatedAt", updatedAt)
    }

    private fun nodeJson(id: String, workflowId: String, updatedAt: Long) = JsonObject().apply {
        addProperty("id", id)
        addProperty("workflowId", workflowId)
        addProperty("orderIndex", 0)
        addProperty("name", "节点")
        addProperty("markdown", "# 节点")
        addProperty("createdAt", updatedAt)
        addProperty("updatedAt", updatedAt)
    }

    private fun assetJson(key: String, workflowId: String, name: String, updatedAt: Long, base64: String) =
        JsonObject().apply {
            addProperty("id", key)
            addProperty("workflowId", workflowId)
            addProperty("name", name)
            addProperty("updatedAt", updatedAt)
            addProperty("base64", base64)
        }

    private fun conversationJson(id: String, updatedAt: Long) = JsonObject().apply {
        addProperty("id", id)
        addProperty("title", "对话")
        addProperty("created_at", updatedAt)
        addProperty("updated_at", updatedAt)
    }

    private fun messageJson(id: String, conversationId: String, updatedAt: Long) = JsonObject().apply {
        addProperty("id", id)
        addProperty("conversation_id", conversationId)
        addProperty("role", "user")
        addProperty("content", "你好")
        addProperty("tool_calls_json", null as String?)
        addProperty("timestamp", updatedAt)
        addProperty("updatedAt", updatedAt)
    }

    private fun subjectJson(id: String, updatedAt: Long) = JsonObject().apply {
        addProperty("id", id)
        addProperty("title", "笔记")
        addProperty("type", "fragment")
        addProperty("aggregatedNote", "")
        addProperty("pageIndexJson", "")
        addProperty("studyPlan", "")
        addProperty("todoRepeatType", "ONCE")
        addProperty("todoRepeatDays", "")
        addProperty("createdAt", updatedAt)
        addProperty("updatedAt", updatedAt)
    }

    private fun tombstoneJson(tbl: String, id: String, deletedAt: Long) = JsonObject().apply {
        addProperty("tbl", tbl)
        addProperty("id", id)
        addProperty("deletedAt", deletedAt)
    }

    /** 用内存 Map 模拟 SharedPreferences，避免依赖 Robolectric。 */
    private fun contextWithFakePrefs(): Context {
        val map = mutableMapOf<String, Any?>()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putBoolean(any(), any()) } answers {
            map[firstArg<String>()] = secondArg<Boolean>()
            editor
        }
        every { editor.putString(any(), any()) } answers {
            map[firstArg<String>()] = secondArg<String?>()
            editor
        }
        every { editor.putLong(any(), any()) } answers {
            map[firstArg<String>()] = secondArg<Long>()
            editor
        }
        every { editor.putInt(any(), any()) } answers {
            map[firstArg<String>()] = secondArg<Int>()
            editor
        }
        every { editor.putStringSet(any(), any()) } answers {
            map[firstArg<String>()] = secondArg<Set<String>?>()
            editor
        }
        every { editor.remove(any()) } answers {
            map.remove(firstArg<String>())
            editor
        }
        every { editor.apply() } just Runs

        val prefs = mockk<SharedPreferences>()
        every { prefs.getBoolean(any(), any()) } answers {
            (map[firstArg<String>()] as? Boolean) ?: secondArg()
        }
        every { prefs.getString(any(), any()) } answers {
            (map[firstArg<String>()] as? String) ?: secondArg()
        }
        every { prefs.getLong(any(), any()) } answers {
            (map[firstArg<String>()] as? Long) ?: secondArg()
        }
        every { prefs.getInt(any(), any()) } answers {
            (map[firstArg<String>()] as? Int) ?: secondArg()
        }
        every { prefs.getStringSet(any(), any()) } answers {
            ((map[firstArg<String>()] as? Set<String>) ?: secondArg<Set<String>?>()).orEmpty().toMutableSet()
        }
        every { prefs.edit() } returns editor

        return mockk<Context>(relaxed = true).also {
            every { it.getSharedPreferences(any(), any()) } returns prefs
        }
    }
}
