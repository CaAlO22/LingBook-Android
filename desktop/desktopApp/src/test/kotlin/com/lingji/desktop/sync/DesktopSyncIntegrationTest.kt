package com.lingji.desktop.sync

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowNode
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.core.sync.SyncApi
import com.lingji.core.sync.SyncConfig
import com.lingji.core.sync.SyncRepository
import com.lingji.core.sync.SyncResult
import com.lingji.core.sync.WorkflowAssetFiles
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.repository.WorkflowRepository
import com.lingji.desktop.data.sync.DesktopSyncConfigStore
import com.lingji.desktop.data.sync.DesktopSyncLocalStore
import com.lingji.desktop.data.workflow.DesktopWorkflowAssets
import com.lingji.syncserver.EmbeddedSyncServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.util.Base64
import java.util.Random
import javax.imageio.ImageIO
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 桌面客户端 ↔ 进程内 v7 服务端端到端：
 * 笔记 / 工作流 / 对话往返、17 MB 分片资产上传下载、对话 read_at 归零、
 * 工作流墓碑级联删除（含资产文件）、空轮防回声。
 *
 * 这是桌面客户端真实代码路径（SyncRepository + DesktopSyncLocalStore + SyncApi），
 * 不是模拟客户端；对端为同进程启动的 Ktor 服务。
 */
class DesktopSyncIntegrationTest {

    @TempDir
    lateinit var tmp: File

    private lateinit var db: LingjiDesktopDb
    private lateinit var configStore: DesktopSyncConfigStore
    private lateinit var server: EmbeddedSyncServer
    private lateinit var assets: WorkflowAssetFiles
    private lateinit var repository: SyncRepository
    private var port = 0

    @BeforeEach
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        server = EmbeddedSyncServer(dataDir = File(tmp, "server"), port = port)
        val started = server.start()
        assertTrue(started is EmbeddedSyncServer.StartResult.Started, "内嵌服务应启动成功: $started")

        db = LingjiDesktopDb(File(tmp, "client/lingji.db"))
        configStore = DesktopSyncConfigStore(db)
        configStore.saveConfig(
            SyncConfig(
                syncNotes = true,
                syncWorkflows = true,
                syncChat = true,
                syncModels = false,
                syncTokens = false,
                host = "127.0.0.1",
                port = port,
                token = "",
            )
        )
        assets = WorkflowAssetFiles(File(tmp, "client/workflow_assets"))
        repository = SyncRepository(
            configStore = configStore,
            api = SyncApi(),
            store = DesktopSyncLocalStore(db),
            assetFiles = assets,
        )
    }

    @Test
    fun agentMemoryRoundtripAndDeletion() = runBlocking {
        val clientA = com.lingji.desktop.data.repository.AgentExtrasRepository(db)
        val secondDb = LingjiDesktopDb(File(tmp, "other/lingji.db"))
        try {
            val clientB = com.lingji.desktop.data.repository.AgentExtrasRepository(secondDb)
            val settingsB = DesktopSyncConfigStore(secondDb)
            settingsB.saveConfig(configStore.loadConfig())
            val b = SyncRepository(settingsB, SyncApi(), DesktopSyncLocalStore(secondDb),
                assetFiles = WorkflowAssetFiles(File(tmp, "other/assets")))
            clientA.saveMemory(content = "测试偏好", category = "preference")
            assertTrue(repository.syncNow() is SyncResult.Success)
            assertTrue(b.syncNow() is SyncResult.Success)
            clientB.reload()
            assertEquals(clientA.memories.value, clientB.memories.value)
            assertEquals(0, (b.syncNow() as SyncResult.Success).pushed)
            clientB.deleteMemory(clientB.memories.value.single().id)
            assertTrue(b.syncNow() is SyncResult.Success)
            assertTrue(repository.syncNow() is SyncResult.Success)
            clientA.reload()
            assertTrue(clientA.memories.value.isEmpty())
        } finally {
            secondDb.close()
        }
    }

    @AfterEach
    fun tearDown() {
        server.stop()
        db.close()
    }

    @Test
    fun `notes workflows chat and 17MB asset roundtrip through embedded server`() = runBlocking {
        val now = System.currentTimeMillis()
        seedNote(now)
        seedWorkflow("wf1", now)
        seedConversation("c1", now)

        // 17 MB + 123 字节：覆盖 5 个分片（4 MB/片），验证 >16 MB 分片路径
        val big = ByteArray(17 * 1024 * 1024 + 123).also { Random(7).nextBytes(it) }
        assertTrue(assets.put("wf1", "big.png", big, now))
        val expectedSha = WorkflowAssetFiles.sha256(File(assets.assetsDir("wf1"), "big.png"))!!

        val first = repository.syncNow()
        assertTrue(first is SyncResult.Success, "sync: $first")
        assertTrue(first.pushed >= 3, "pushed=${first.pushed}")

        // ── 另一台设备视角：全量拉取应看到笔记 / 工作流 / 对话 / 分片资产元数据 ──
        val peer = SyncApi()
        val base = "http://127.0.0.1:$port"
        val snapshot = peer.sync(base, "", pullPayload())
        val changes = snapshot.getAsJsonObject("changes")
        assertNotNull(findRow(changes, "agent_workflows", "wf1"))
        assertNotNull(findRow(changes, "workflow_nodes", "n1"))
        assertNotNull(findRow(changes, "home_conversations", "c1"))
        assertNotNull(findRow(changes, "home_messages", "m1"))
        val assetRow = findRow(changes, "workflow_assets", "wf1/big.png")
        assertNotNull(assetRow)
        assertEquals("chunked", assetRow.get("storage").asString)
        assertEquals(expectedSha, assetRow.get("sha256").asString)
        assertEquals(big.size.toLong(), assetRow.get("size").asLong)

        // 对话消息的 read_at 推送时必须归零（设备级状态不跨端）
        assertEquals(0, findRow(changes, "home_messages", "m1")!!.get("read_at").asInt)

        // ── 分片下载整张校验 ──
        val downloaded = File(tmp, "download/big.png")
        downloaded.parentFile.mkdirs()
        val actualSha = peer.downloadAsset(base, "", "wf1/big.png", expectedSha, big.size.toLong(), downloaded)
        assertEquals(expectedSha, actualSha)
        assertEquals(big.size.toLong(), downloaded.length())
        assertTrue(downloaded.readBytes().contentEquals(big))

        // ── 对端推送工作流墓碑：本机级联删节点与资产文件 ──
        val deletion = System.currentTimeMillis() + 10
        peer.sync(
            base,
            "",
            JsonObject().apply {
                addProperty("deviceId", "LJ-PEER")
                addProperty("schemaVersion", 6)
                addProperty("lastRev", configStore.lastRev)
                add("changes", JsonObject())
                add("tombstones", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("tbl", "agent_workflows")
                        addProperty("id", "wf1")
                        addProperty("deletedAt", deletion)
                    })
                })
            }
        )
        val afterDelete = repository.syncNow()
        assertTrue(afterDelete is SyncResult.Success, "sync after delete: $afterDelete")
        assertNull(DesktopSyncLocalStore(db).localUpdatedAt("agent_workflows", "wf1"))
        assertNull(DesktopSyncLocalStore(db).localUpdatedAt("workflow_nodes", "n1"))
        assertNull(assets.updatedAt("wf1", "big.png"), "工作流删除后资产文件应被清理")

        // ── 空轮防回声 ──
        val rev = configStore.lastRev
        val idle = repository.syncNow()
        assertTrue(idle is SyncResult.Success, "idle: $idle")
        assertEquals(0, idle.pushed, "空轮不应再上传")
        assertEquals(0, idle.pulled, "空轮不应再下载")
        assertEquals(rev, configStore.lastRev)
    }

    @Test
    fun `repository workflow and PNG assets sync between independent clients and cascade delete`() = runBlocking {
        val workflowId = "wf-editor"
        val nodeId = "node-editor"
        val now = System.currentTimeMillis()
        val workflowsA = WorkflowRepository(db)
        val imagesA = DesktopWorkflowAssets(File(tmp, "client/workflow_assets"))
        // 同机默认设备 ID 相同，显式区分 A/B，避免服务端把对端变更当成本机回声。
        configStore.deviceId = "LJ-WORKFLOW-A"

        // 真正的 PNG 经编辑器资产 API 保存，不能用任意字节冒充图片或绕过 save 写文件。
        val image = BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB).apply {
            setRGB(0, 0, 0xffff0000.toInt())
            setRGB(1, 0, 0xff00ff00.toInt())
            setRGB(0, 1, 0xff0000ff.toInt())
            setRGB(1, 1, 0xffffffff.toInt())
        }
        val png = ByteArrayOutputStream().use { output ->
            assertTrue(ImageIO.write(image, "png", output))
            output.toByteArray()
        }
        val dataUri = "data:image/png;base64,${Base64.getEncoder().encodeToString(png)}"
        val imageRef = assertNotNull(imagesA.save(workflowId, dataUri))
        assertTrue(imageRef.startsWith("lingji://img/"))
        val imageName = assertNotNull(DesktopWorkflowAssets.fileNameOf(imageRef))
        assertContentEquals(png, assertNotNull(assets.read(workflowId, imageName)))

        val markdown = """
            #描述
            核对图示
            ![操作图示]($imageRef)
            #代理者
            手机操作
            #操作与结束条件
            查看图示并确认后结束。
            #下个节点名称
            结束
        """.trimIndent()
        val workflow = Workflow(workflowId, "图示工作流", "桌面编辑器同步测试", now, now)
        val node = WorkflowNode(nodeId, workflowId, 0, "检查图示", markdown, now, now)
        val savedWorkflow = workflowsA.save(workflow, listOf(node))
        val savedNode = assertNotNull(workflowsA.nodeById(nodeId))
        assertEquals(workflow.copy(updatedAt = savedWorkflow.updatedAt), savedWorkflow)
        assertEquals(node.copy(updatedAt = savedWorkflow.updatedAt), savedNode)

        val pushA = repository.syncNow()
        assertTrue(pushA is SyncResult.Success, "A push: $pushA")
        assertEquals(7, pushA.serverSchemaVersion)
        assertTrue(pushA.pushed >= 3, "应上传工作流、节点和图片元数据: $pushA")

        // B 有独立数据库与磁盘目录；编辑器和同步层共用 B 的 dataDir/workflow_assets。
        val clientBDir = File(tmp, "client-b")
        val dbB = LingjiDesktopDb(File(clientBDir, "lingji.db"))
        try {
            val configB = DesktopSyncConfigStore(dbB).apply {
                saveConfig(configStore.loadConfig())
                deviceId = "LJ-WORKFLOW-B"
            }
            val assetRootB = File(clientBDir, "workflow_assets")
            val assetFilesB = WorkflowAssetFiles(assetRootB)
            val imagesB = DesktopWorkflowAssets(assetRootB)
            val workflowsB = WorkflowRepository(dbB)
            val syncB = SyncRepository(
                configStore = configB,
                api = SyncApi(),
                store = DesktopSyncLocalStore(dbB),
                assetFiles = assetFilesB,
            )
            assertTrue(configStore.deviceId != configB.deviceId)
            assertEquals(0L, configB.lastRev)
            assertNull(workflowsB.byId(workflowId))
            assertNull(imagesB.read(workflowId, imageRef))

            val pullB = syncB.restoreFromCloud(mergeLocal = false)
            assertTrue(pullB is SyncResult.Success, "B full pull: $pullB")
            assertEquals(7, pullB.serverSchemaVersion)
            assertEquals(0, pullB.pushed)
            assertTrue(pullB.pulled >= 3, "应拉取工作流、节点及图片: $pullB")
            val restoredWorkflow = assertNotNull(workflowsB.byId(workflowId))
            assertEquals(savedWorkflow, restoredWorkflow)
            assertEquals(listOf(savedNode), workflowsB.nodes(workflowId))
            val restoredNode = assertNotNull(workflowsB.nodeById(nodeId))
            assertEquals(markdown, restoredNode.markdown, "Android 四字段 Markdown 必须原样往返")
            val parsed = WorkflowMarkdown.parse(restoredNode.markdown)
            assertEquals("核对图示", parsed.description)
            assertEquals("手机操作", parsed.agent)
            assertEquals("查看图示并确认后结束。", parsed.operations)
            assertEquals(listOf("结束"), parsed.nextTargets)
            assertEquals(listOf(imageRef), parsed.images)
            assertEquals(dataUri, imagesB.read(workflowId, imageRef))
            assertContentEquals(png, assertNotNull(assetFilesB.read(workflowId, imageName)))
            val imageFileB = File(assetRootB, "$workflowId/assets/$imageName")
            assertTrue(imageFileB.isFile, "图片应落在同步与编辑器共用的目录")

            // 复用 B 拉取的节点 ID 编辑；save 自行越过同步水位，不依赖 sleep 或手工改时间。
            val editedNode = restoredNode.copy(
                name = "复核图示",
                markdown = markdown.replace("查看图示并确认后结束。", "再次查看图示，确认手机操作完成后结束。"),
            )
            val editedWorkflow = workflowsB.save(restoredWorkflow, listOf(editedNode))
            val expectedNode = editedNode.copy(updatedAt = editedWorkflow.updatedAt)
            assertEquals(listOf(expectedNode), workflowsB.nodes(workflowId))
            assertTrue(editedWorkflow.updatedAt > configB.watermarkWorkflows)
            val pushB = syncB.syncNow()
            assertTrue(pushB is SyncResult.Success, "B edit push: $pushB")
            assertTrue(pushB.pushed >= 2, "应上传编辑后的工作流和原 ID 节点: $pushB")
            val pullA = repository.syncNow()
            assertTrue(pullA is SyncResult.Success, "A edit pull: $pullA")
            assertEquals(editedWorkflow, workflowsA.byId(workflowId))
            assertEquals(listOf(expectedNode), workflowsA.nodes(workflowId))
            assertEquals(expectedNode, workflowsA.nodeById(nodeId))
            assertEquals(dataUri, imagesA.read(workflowId, imageRef))

            // A 通过正式删除入口产生墓碑；B 不调用本地删除 API，只靠真实同步级联清理。
            workflowsA.delete(workflowId)
            imagesA.deleteWorkflow(workflowId)
            val tombstones = DesktopSyncLocalStore(db).tombstonesSince(-1)
            assertTrue(tombstones.any { it.table == "agent_workflows" && it.id == workflowId })
            assertTrue(tombstones.any { it.table == "workflow_nodes" && it.id == nodeId })
            val deleteA = repository.syncNow()
            assertTrue(deleteA is SyncResult.Success, "A delete push: $deleteA")
            assertTrue(deleteA.pushed >= 2, "应上传工作流及节点墓碑: $deleteA")
            val deleteB = syncB.syncNow()
            assertTrue(deleteB is SyncResult.Success, "B delete pull: $deleteB")
            assertTrue(deleteB.deleted >= 1, "应应用远端工作流墓碑: $deleteB")
            assertNull(workflowsB.byId(workflowId))
            assertTrue(workflowsB.nodes(workflowId).isEmpty())
            assertNull(workflowsB.nodeById(nodeId))
            assertNull(imagesB.read(workflowId, imageRef))
            assertNull(assetFilesB.updatedAt(workflowId, imageName))
            assertFalse(imageFileB.exists(), "墓碑必须删除实际图片文件，而非仅隐藏引用")
            assertFalse(File(assetRootB, workflowId).exists(), "工作流资产目录应级联清理")
        } finally {
            dbB.close()
        }
    }

    @Test
    fun `model configs use existing v6 category while selections and environment values remain local`() = runBlocking {
        val settingsA = com.lingji.desktop.data.repository.SettingsRepository(db)
        val model = settingsA.saveModelConfig(com.lingji.core.model.ModelConfig(alias = "主模型",
            baseUrl = "http://127.0.0.1/v1", modelName = "fixture-model", apiKey = "env:LOCAL_MODEL_KEY"))
        settingsA.selectPrimary(model.id)
        configStore.deviceId = "111111111111"
        assertTrue(repository.syncNow() is SyncResult.Success)
        val api = SyncApi()
        assertNull(findRow(api.sync(configStore.loadConfig().baseUrl, "", pullPayload()).getAsJsonObject("changes"), "model_configs", model.id))
        configStore.saveConfig(configStore.loadConfig().copy(syncModels = true))
        assertTrue(repository.syncNow() is SyncResult.Success)
        val dbB = LingjiDesktopDb(File(tmp, "model-peer/lingji.db"))
        try {
            val cfgB = DesktopSyncConfigStore(dbB)
            cfgB.deviceId = "222222222222"
            cfgB.saveConfig(cfgB.loadConfig().copy(syncModels = true, host = "127.0.0.1", port = port))
            val settingsB = com.lingji.desktop.data.repository.SettingsRepository(dbB)
            val peer = SyncRepository(cfgB, SyncApi(), DesktopSyncLocalStore(dbB))
            assertTrue(peer.restoreFromCloud(mergeLocal = false) is SyncResult.Success)
            assertEquals("env:LOCAL_MODEL_KEY", settingsB.modelConfigs().single().apiKey)
            assertEquals("", settingsB.load().primaryModelId)
            settingsB.selectPrimary(model.id)
            settingsB.selectAssistant(model.id)
            configStore.saveConfig(configStore.loadConfig().copy(syncModels = false))
            settingsB.saveModelConfig(settingsB.modelConfigs().single().copy(alias = "对端已编辑"))
            assertTrue(peer.syncNow() is SyncResult.Success)
            assertTrue(repository.syncNow() is SyncResult.Success)
            assertEquals("主模型", settingsA.modelConfigs().single().alias)
            val advanced = configStore.lastRev
            assertTrue(advanced > 0)
            configStore.saveConfig(configStore.loadConfig().copy(syncModels = true))
            assertEquals(0L, configStore.lastRev)
            assertTrue(repository.syncNow() is SyncResult.Success)
            assertEquals("对端已编辑", settingsA.modelConfigs().single().alias)
            assertEquals(model.id, settingsA.load().primaryModelId)
            settingsA.deleteModelConfig(model.id)
            assertTrue(repository.syncNow() is SyncResult.Success)
            assertTrue(peer.syncNow() is SyncResult.Success)
            assertTrue(settingsB.modelConfigs().isEmpty())
            assertEquals("", settingsB.load().primaryModelId)
            assertEquals("", settingsB.load().assistantModelId)
            assertEquals("", settingsB.load().apiKey)
        } finally { dbB.close() }
    }

    @Test
    fun `upgrade of previously enabled model sync rewinds once without touching category watermarks`() {
        configStore.saveConfig(configStore.loadConfig().copy(syncModels = true))
        configStore.lastRev = 88
        configStore.watermarkModels = 44
        configStore.watermarkNotes = 55
        db.write { c -> c.createStatement().use { it.executeUpdate("DELETE FROM meta WHERE key = 'sync_models_local_storage_v1'") } }
        val upgraded = DesktopSyncConfigStore(db)
        assertEquals(0L, upgraded.lastRev)
        assertEquals(44L, upgraded.watermarkModels)
        assertEquals(55L, upgraded.watermarkNotes)
        upgraded.lastRev = 99
        assertEquals(99L, DesktopSyncConfigStore(db).lastRev)
        upgraded.saveConfig(upgraded.loadConfig())
        assertEquals(99L, upgraded.lastRev)
    }

    private fun pullPayload() = JsonObject().apply {
        addProperty("deviceId", "LJ-PEER")
        addProperty("schemaVersion", 6)
        addProperty("lastRev", 0)
        add("changes", JsonObject())
        add("tombstones", JsonArray())
    }

    private fun findRow(changes: JsonObject, table: String, id: String): JsonObject? =
        changes.getAsJsonArray(table)?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { it.get("id")?.asString == id }

    private fun seedNote(now: Long) = db.write { c ->
        c.createStatement().use { st ->
            st.executeUpdate(
                "INSERT INTO subjects(id, title, type, createdAt, orderIndex, updatedAt) " +
                    "VALUES('s1', '桌面笔记', 'NOTEBOOK', $now, 0, $now)"
            )
            st.executeUpdate(
                "INSERT INTO notebook_pages(id, subjectId, title, content, orderIndex, createdAt, updatedAt) " +
                    "VALUES('p1', 's1', '页面', '# 内容', 0, $now, $now)"
            )
        }
        Unit
    }

    private fun seedWorkflow(id: String, now: Long) = db.write { c ->
        val workflow = JsonObject().apply {
            addProperty("id", id)
            addProperty("name", "工作流 $id")
            addProperty("description", "测试")
            addProperty("createdAt", now)
            addProperty("updatedAt", now)
        }
        val node = JsonObject().apply {
            addProperty("id", "n1")
            addProperty("workflowId", id)
            addProperty("orderIndex", 0)
            addProperty("name", "节点一")
            addProperty("markdown", "步骤")
            addProperty("createdAt", now)
            addProperty("updatedAt", now)
        }
        c.prepareStatement("INSERT INTO agent_workflows(id, updatedAt, data) VALUES(?, ?, ?)").use { ps ->
            ps.setString(1, id)
            ps.setLong(2, now)
            ps.setString(3, workflow.toString())
            ps.executeUpdate()
        }
        c.prepareStatement("INSERT INTO workflow_nodes(id, workflowId, updatedAt, data) VALUES(?, ?, ?, ?)").use { ps ->
            ps.setString(1, "n1")
            ps.setString(2, id)
            ps.setLong(3, now)
            ps.setString(4, node.toString())
            ps.executeUpdate()
        }
        Unit
    }

    private fun seedConversation(id: String, now: Long) = db.write { c ->
        val conversation = JsonObject().apply {
            addProperty("id", id)
            addProperty("title", "对话")
            addProperty("created_at", now)
            addProperty("updated_at", now)
        }
        val message = JsonObject().apply {
            addProperty("id", "m1")
            addProperty("conversation_id", id)
            addProperty("role", "user")
            addProperty("content", "你好")
            addProperty("timestamp", now)
            addProperty("updatedAt", now)
            addProperty("read_at", 12345)
        }
        c.prepareStatement("INSERT INTO home_conversations(id, updatedAt, data) VALUES(?, ?, ?)").use { ps ->
            ps.setString(1, id)
            ps.setLong(2, now)
            ps.setString(3, conversation.toString())
            ps.executeUpdate()
        }
        c.prepareStatement(
            "INSERT INTO home_messages(id, conversation_id, updatedAt, data) VALUES(?, ?, ?, ?)"
        ).use { ps ->
            ps.setString(1, "m1")
            ps.setString(2, id)
            ps.setLong(3, now)
            ps.setString(4, message.toString())
            ps.executeUpdate()
        }
        Unit
    }
}
