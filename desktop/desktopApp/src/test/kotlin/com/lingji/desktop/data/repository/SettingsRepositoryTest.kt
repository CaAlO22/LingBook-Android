package com.lingji.desktop.data.repository

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.core.model.AISettings
import com.lingji.core.model.APIProvider
import com.lingji.core.model.ModelConfig
import com.lingji.core.model.ThinkingLevel
import com.lingji.core.provider.ProviderRegistry
import com.lingji.core.provider.ProviderModel
import com.lingji.core.provider.RemoteModelCatalog
import com.lingji.core.sync.SyncRow
import com.lingji.core.sync.SyncTombstone
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.sync.DesktopSyncLocalStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsRepositoryTest {
    @TempDir lateinit var directory: File
    private lateinit var db: LingjiDesktopDb
    private lateinit var repo: SettingsRepository
    private val file get() = File(directory, "settings.db")
    private val gson = Gson()
    private val table = "model_configs"
    private val migrationKey = "ai_settings_models_migrated"

    @BeforeEach
    fun setUp() {
        db = LingjiDesktopDb(file)
        repo = SettingsRepository(db)
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    @Test
    fun `empty database returns domain defaults without inventing a model`() {
        assertEquals(AISettings(), repo.load())
        assertTrue(repo.modelConfigs().isEmpty())
        assertNull(meta("ai_settings"))
        restart()
        assertEquals(AISettings(), repo.load())
        assertTrue(repo.modelConfigs().isEmpty())
    }

    @Test
    fun `legacy env prefix migrates once and never revives after deletion`() = assertLegacyMigration("env:LINGJI_TEST_KEY")

    @Test
    fun `legacy dollar reference is not expanded during migration`() = assertLegacyMigration("\${LINGJI_TEST_KEY}")

    private fun assertLegacyMigration(key: String) {
        val legacy = JsonObject().apply {
            addProperty("provider", "invalid-old-provider")
            addProperty("apiKey", key)
            addProperty("baseUrl", " ")
            addProperty("modelName", "")
            addProperty("thinkingLevel", "invalid-old-level")
            addProperty("agentTemperature", 0.7)
            add("future", JsonParser.parseString("""{"nested":[null,1,"保留"]}"""))
        }
        putMeta("ai_settings", legacy.toString())
        // modelConfigs 也必须能独立触发迁移，且默认值不受远端目录影响。
        val migrated = repo.modelConfigs().single()
        val defaults = ProviderRegistry.builtInConfig(APIProvider.OPENAI)
        assertEquals(APIProvider.OPENAI, migrated.provider)
        assertEquals(defaults.defaultBaseUrl, migrated.baseUrl)
        assertEquals(defaults.defaultModelId, migrated.modelName)
        assertEquals(defaults.defaultThinkingLevel, migrated.thinkingLevel)
        assertEquals(key, migrated.apiKey)
        assertTrue(migrated.id.isNotBlank())
        assertEquals(migrated.id, repo.load().primaryModelId)
        assertEquals(0.7, repo.load().agentTemperature)
        assertEquals(legacy["future"], settingsJson()["future"])
        assertNoDerivedSettings()
        assertEquals("1", meta(migrationKey))
        val once = snapshot()
        repeat(3) {
            restart()
            assertEquals(listOf(migrated), repo.modelConfigs())
            assertEquals(key, repo.load().apiKey)
            assertEquals(once, snapshot())
        }
        repo.deleteModelConfig(migrated.id)
        restart()
        assertTrue(repo.modelConfigs().isEmpty())
        assertEquals("", repo.load().primaryModelId)
        assertEquals("", repo.load().apiKey)
        assertFailsWith<IllegalArgumentException> { repo.saveModelConfig(migrated) }
    }

    @Test
    fun `migration defaults are independent of the remote catalog`() {
        val previous = RemoteModelCatalog.snapshot
        try {
            RemoteModelCatalog.apply(mapOf("OPENAI" to listOf(ProviderModel("remote-only", "Remote"))), 999, 999)
            assertEquals("remote-only", ProviderRegistry.config(APIProvider.OPENAI).defaultModelId)
            putMeta("ai_settings", """{"apiKey":"env:LEGACY"}""")
            val defaults = ProviderRegistry.builtInConfig(APIProvider.OPENAI)
            val loaded = repo.load()
            assertEquals(defaults.defaultModelId, loaded.modelName)
            assertEquals(defaults.defaultBaseUrl, loaded.baseUrl)
            assertEquals(defaults.defaultThinkingLevel, loaded.thinkingLevel)
        } finally {
            RemoteModelCatalog.apply(previous.models, previous.version, previous.updatedAt)
        }
    }

    @Test
    fun `legacy explicit fields retain their exact contents`() {
        putMeta("ai_settings", """{"provider":"DOUBAO","baseUrl":"https://custom/v3","apiKey":" raw key ","modelName":"old-model","thinkingLevel":"HIGH"}""")
        val loaded = repo.load()
        assertEquals(APIProvider.DOUBAO, loaded.provider)
        assertEquals("https://custom/v3", loaded.baseUrl)
        assertEquals(" raw key ", loaded.apiKey)
        assertEquals("old-model", loaded.modelName)
        assertEquals(ThinkingLevel.HIGH, loaded.thinkingLevel)
        assertEquals(loaded.primaryModelId, repo.modelConfigs().single().id)
    }

    @Test
    fun `empty legacy object with unknown fields is not a valid single model`() {
        putMeta("ai_settings", """{"future":true,"apiKey":"","modelName":null}""")
        assertEquals(AISettings(), repo.load())
        assertTrue(repo.modelConfigs().isEmpty())
        assertTrue(settingsJson()["future"].asBoolean)
        assertNoDerivedSettings()
    }

    @Test
    fun `existing multi models and explicit references prevent duplicate migration`() {
        seed(model("primary"))
        seed(model("assistant"))
        putMeta("ai_settings", """{"primaryModelId":"primary","assistantModelId":"assistant","apiKey":"obsolete","future":42}""")
        assertEquals(2, repo.modelConfigs().size)
        assertEquals("primary", repo.load().primaryModelId)
        assertEquals("assistant", repo.load().assistantModel!!.id)
        assertEquals(42, settingsJson()["future"].asInt)
        assertNoDerivedSettings()
        restart()
        assertEquals(2, repo.modelConfigs().size)
    }

    @Test
    fun `synced models without references are never auto selected or duplicated`() {
        seed(model())
        putMeta("ai_settings", """{"apiKey":"obsolete"}""")
        assertEquals(AISettings(), repo.load())
        assertEquals(listOf("m"), repo.modelConfigs().map { it.id })
        assertNoDerivedSettings()
    }

    @Test
    fun `explicit empty selection and prior deletion both prevent legacy resurrection`() {
        putMeta("ai_settings", """{"primaryModelId":"","apiKey":"obsolete"}""")
        assertEquals(AISettings(), repo.load())
        assertTrue(repo.modelConfigs().isEmpty())
        sql("DELETE FROM meta WHERE key = '$migrationKey'")
        putMeta("ai_settings", """{"apiKey":"obsolete"}""")
        tombstone("deleted", 100)
        assertEquals(AISettings(), repo.load())
        assertTrue(repo.modelConfigs().isEmpty())
    }

    @Test
    fun `parallel first access commits a single migration`() = runBlocking<Unit> {
        putMeta("ai_settings", """{"apiKey":"env:CONCURRENT"}""")
        val loaded = (1..8).map {
            async(Dispatchers.IO) { SettingsRepository(db).load().primaryModelId }
        }.awaitAll()
        assertEquals(1, loaded.distinct().size)
        assertEquals(loaded.first(), repo.modelConfigs().single().id)
    }

    @Test
    fun `malformed settings are preserved and every repository entry rejects without partial writes`() {
        for (raw in listOf("{", "null", "[]", "\"string\"", "{apiKey:'not-json'}", """{"apiKey":{}}""", """{"primaryModelId":[]}""")) {
            putMeta("ai_settings", raw)
            val before = snapshot()
            val error = assertFailsWith<IllegalStateException> { repo.load() }
            assertTrue(error.message.orEmpty().contains("原始数据未修改"))
            assertFailsWith<IllegalStateException> { repo.modelConfigs() }
            assertFailsWith<IllegalStateException> { repo.saveModelConfig(model()) }
            assertFailsWith<IllegalStateException> { repo.save(AISettings(apiKey = "new")) }
            assertFailsWith<IllegalStateException> { repo.selectPrimary("") }
            assertFailsWith<IllegalStateException> { repo.selectAssistant("") }
            assertFailsWith<IllegalStateException> { repo.deleteModelConfig("m") }
            assertEquals(raw, meta("ai_settings"))
            assertNull(meta(migrationKey))
            assertEquals(before, snapshot())
        }
    }

    @Test
    fun `CRUD selection clearing deletion and tombstones survive restart without fallback`() {
        val first = repo.saveModelConfig(model("first"))
        val second = repo.saveModelConfig(model("second"))
        assertEquals(AISettings(), repo.load()) // 普通保存不选择主模型。
        repo.selectPrimary(first.id)
        repo.selectAssistant(second.id)
        restart()
        assertEquals(first.apiKey, repo.load().apiKey)
        assertEquals(second, repo.load().assistantModel)
        repo.selectPrimary("")
        assertEquals("", repo.load().modelName)
        assertEquals(second, repo.load().assistantModel)
        repo.selectPrimary(first.id)
        repo.deleteModelConfig(first.id)
        assertEquals("", repo.load().primaryModelId)
        assertEquals("", repo.load().baseUrl)
        assertEquals(second, repo.load().assistantModel)
        assertTrue(deletedAt(first.id)!! > first.updatedAt)
        assertFailsWith<IllegalArgumentException> { repo.selectPrimary(first.id) }
        assertFailsWith<IllegalArgumentException> { repo.selectAssistant("missing") }
        assertFailsWith<IllegalArgumentException> { repo.saveModelConfig(first) }
        repo.selectAssistant("")
        repo.selectPrimary(second.id)
        repo.selectAssistant(second.id)
        repo.deleteModelConfig(second.id)
        restart()
        assertEquals(AISettings(), repo.load())
        val deleted = snapshot()
        repo.deleteModelConfig(second.id)
        assertEquals(deleted, snapshot()) // 重复删除不推进墓碑。
        assertTrue(repo.modelConfigs().isEmpty())
        repo.saveModelConfig(first.copy(id = "replacement"))
        assertEquals("", repo.load().primaryModelId)
    }

    @Test
    fun `unknown JSON creation time and alias survive automation saves`() {
        val original = model().copy(alias = "用户别名", createdAt = 12)
        val json = gson.toJsonTree(original).asJsonObject.apply {
            add("future", JsonParser.parseString("""{"nested":[null,1],"flag":true}"""))
        }
        seed(original, json)
        putMeta("ai_settings", """{"primaryModelId":"m","futureSetting":{"keep":true}}""")
        repo.saveModelConfig(original.copy(alias = "新别名", createdAt = 999, apiKey = "env:NEW"))
        repo.selectAssistant("m")
        repo.save(repo.load().copy(modelName = "changed", agentTemperature = 0.45))
        restart()
        val saved = repo.modelConfigs().single()
        assertEquals("新别名", saved.alias)
        assertEquals(12L, saved.createdAt)
        assertEquals("changed", saved.modelName)
        assertEquals("env:NEW", saved.apiKey)
        assertEquals(json["future"], modelJson("m")["future"])
        assertTrue(settingsJson()["futureSetting"].asJsonObject["keep"].asBoolean)
        assertEquals(0.45, repo.load().agentTemperature)
        assertEquals(saved, repo.load().assistantModel)
        assertEquals(saved.updatedAt, modelJson("m")["updatedAt"].asLong)
        assertNoDerivedSettings()
    }

    @Test
    fun `legacy save creates or edits selected model and explicit missing references reject atomically`() {
        repo.save(AISettings(apiKey = "env:FIRST", baseUrl = "url", modelName = "initial"))
        val generated = repo.load().primaryModelId
        assertTrue(generated.isNotBlank())
        repo.save(AISettings(apiKey = "env:SECOND", modelName = "updated"))
        assertEquals(generated, repo.load().primaryModelId)
        assertEquals(1, repo.modelConfigs().size)
        val other = repo.saveModelConfig(model("other").copy(alias = "keep"))
        repo.save(AISettings(primaryModelId = other.id, assistantModelId = generated, modelName = "explicit"))
        assertEquals("other", repo.load().primaryModelId)
        assertEquals(generated, repo.load().assistantModelId)
        assertEquals("keep", repo.modelConfigs().single { it.id == "other" }.alias)
        val before = snapshot()
        assertFailsWith<IllegalArgumentException> { repo.save(repo.load().copy(primaryModelId = "missing")) }
        assertFailsWith<IllegalArgumentException> { repo.save(repo.load().copy(assistantModelId = "missing", modelName = "must rollback")) }
        assertFailsWith<IllegalArgumentException> { repo.save(repo.load().copy(agentTemperature = Double.NaN)) }
        assertEquals(before, snapshot())
        val stale = repo.load()
        repo.deleteModelConfig("other")
        val deleted = snapshot()
        assertFailsWith<IllegalArgumentException> { repo.save(stale) }
        assertEquals(deleted, snapshot())
    }

    @Test
    fun `dangling reference remains unresolved rather than choosing another model`() {
        repo.saveModelConfig(model("available"))
        putMeta("ai_settings", """{"primaryModelId":"missing","assistantModelId":"missing"}""")
        assertEquals(AISettings(primaryModelId = "missing", assistantModelId = "missing"), repo.load())
        val before = snapshot()
        assertFailsWith<IllegalArgumentException> { repo.save(AISettings(apiKey = "late")) }
        assertEquals(before, snapshot())
    }

    @Test
    fun `updates and deletes exceed future rows tombstones and model watermark`() {
        val future = System.currentTimeMillis() + 1_000_000_000L
        seed(model().copy(updatedAt = future))
        putMeta("sync_wm_models", (future + 100).toString())
        tombstone("unrelated-deleted-model", future + 200)
        val saved = repo.saveModelConfig(model())
        assertTrue(saved.updatedAt > future + 200)
        assertTrue(saved.updatedAt > model().updatedAt)
        restart()
        repo.save(AISettings(primaryModelId = "m", apiKey = "changed"))
        val next = repo.modelConfigs().single()
        assertTrue(next.updatedAt > saved.updatedAt)
        repo.deleteModelConfig("m")
        assertTrue(deletedAt("m")!! > next.updatedAt)
        val new = repo.saveModelConfig(model("new"))
        assertTrue(new.updatedAt > deletedAt("m")!!)
    }

    @Test
    fun `Long MAX in watermark row tombstone or input rejects without partial persistence`() {
        val saved = repo.saveModelConfig(model())
        repo.selectPrimary(saved.id)
        for (source in listOf("watermark", "row", "tombstone")) {
            when (source) {
                "watermark" -> putMeta("sync_wm_models", Long.MAX_VALUE.toString())
                "row" -> seed(saved.copy(updatedAt = Long.MAX_VALUE))
                else -> tombstone("max-tombstone", Long.MAX_VALUE)
            }
            val before = snapshot()
            assertFailsWith<IllegalStateException> { repo.saveModelConfig(model("new")) }
            assertFailsWith<IllegalStateException> { repo.save(repo.load().copy(apiKey = "no-write")) }
            assertFailsWith<IllegalStateException> { repo.deleteModelConfig("m") }
            assertEquals(before, snapshot())
            putMeta("sync_wm_models", "0")
            seed(saved)
            sql("DELETE FROM sync_tombstones WHERE id = 'max-tombstone'")
        }
        val before = snapshot()
        assertFailsWith<IllegalStateException> { repo.saveModelConfig(model("new").copy(updatedAt = Long.MAX_VALUE)) }
        assertEquals(before, snapshot())
    }

    @Test
    fun `migration timestamp overflow preserves original JSON and leaves no completion marker`() {
        putMeta("ai_settings", """{"apiKey":"env:LEGACY"}""")
        putMeta("sync_wm_models", Long.MAX_VALUE.toString())
        val before = snapshot()
        assertFailsWith<IllegalStateException> { repo.load() }
        assertEquals(before, snapshot())
        assertNull(meta(migrationKey))
    }

    @Test
    fun `migration rolls back inserted model settings cleanup and completion marker on trigger failures`() {
        putMeta("ai_settings", """{"apiKey":"env:LEGACY","future":true}""")
        for (trigger in listOf(
            "BEFORE UPDATE ON meta WHEN NEW.key = 'ai_settings'",
            "BEFORE INSERT ON meta WHEN NEW.key = '$migrationKey'",
        )) {
            val before = snapshot()
            failTrigger(trigger)
            assertFailsWith<SQLException> { repo.modelConfigs() }
            assertEquals(before, snapshot())
            sql("DROP TRIGGER test_failure")
        }
        restart()
        assertEquals(1, repo.modelConfigs().size)
    }

    @Test
    fun `first automation save rolls back new UUID and migration marker when settings insert fails`() {
        val before = snapshot()
        failTrigger("BEFORE INSERT ON meta WHEN NEW.key = 'ai_settings'")
        assertFailsWith<SQLException> { repo.save(AISettings(apiKey = "env:NEW")) }
        assertEquals(before, snapshot())
        assertNull(meta(migrationKey))
        sql("DROP TRIGGER test_failure")
        repo.save(AISettings(apiKey = "env:NEW"))
        assertEquals(1, repo.modelConfigs().size)
    }

    @Test
    fun `automation save and local delete roll back every intermediate write`() {
        repo.saveModelConfig(model())
        repo.selectPrimary("m")
        repo.selectAssistant("m")
        val before = snapshot()
        failTrigger("BEFORE UPDATE ON meta WHEN NEW.key = 'ai_settings'")
        assertFailsWith<SQLException> { repo.save(repo.load().copy(apiKey = "not persisted")) }
        assertEquals(before, snapshot())
        sql("DROP TRIGGER test_failure")
        for (trigger in listOf(
            "BEFORE INSERT ON sync_tombstones",
            "BEFORE DELETE ON model_configs",
            "BEFORE UPDATE ON meta WHEN NEW.key = 'ai_settings'",
        )) {
            failTrigger(trigger)
            assertFailsWith<SQLException> { repo.deleteModelConfig("m") }
            assertEquals(before, snapshot())
            sql("DROP TRIGGER test_failure")
        }
        restart()
        assertEquals(before, snapshot())
    }

    @Test
    fun `sync JSON round trip preserves unknown fields and remote deletion clears both local references`() = runBlocking<Unit> {
        val remote = model().copy(updatedAt = System.currentTimeMillis() + 100_000)
        val json = gson.toJsonTree(remote).asJsonObject.apply { add("future", JsonParser.parseString("""[null,{"key":"value"}]""")) }
        val store = DesktopSyncLocalStore(db)
        val row = SyncRow(table, remote.id, remote.updatedAt, json.toString())
        assertTrue(store.applyRow(table, row, onlyIfNewer = true))
        assertEquals(listOf(row), store.allRows(table))
        assertEquals(listOf(row), store.rowsUpdatedSince(table, remote.updatedAt - 1))
        assertTrue(store.rowsUpdatedSince(table, remote.updatedAt).isEmpty())
        assertEquals(AISettings(), repo.load())
        repo.selectPrimary(remote.id)
        repo.selectAssistant(remote.id)
        val saved = repo.saveModelConfig(remote.copy(alias = "edited"))
        val outbound = store.allRows(table).single()
        assertEquals(json["future"], JsonParser.parseString(outbound.json).asJsonObject["future"])
        val peerDb = LingjiDesktopDb(File(directory, "peer.db"))
        try {
            val peerStore = DesktopSyncLocalStore(peerDb)
            assertTrue(peerStore.applyRow(table, outbound, true))
            assertEquals(listOf(outbound), peerStore.allRows(table))
            assertEquals(AISettings(), SettingsRepository(peerDb).load()) // 选择不通过模型行传播。
        } finally {
            peerDb.close()
        }
        val before = snapshot()
        assertFalse(store.applyTombstone(table, SyncTombstone(table, remote.id, saved.updatedAt - 1), true))
        assertEquals(before, snapshot()) // LWW 跳过也不得清引用或新增墓碑。
        assertTrue(store.applyTombstone(table, SyncTombstone(table, remote.id, saved.updatedAt), true))
        assertEquals(AISettings(), repo.load())
        assertEquals(saved.updatedAt, deletedAt(remote.id))
        assertFalse(store.applyRow(table, outbound, true))
        restart()
        assertFailsWith<IllegalArgumentException> { repo.saveModelConfig(saved) }
        assertFailsWith<IllegalArgumentException> { repo.save(AISettings(primaryModelId = saved.id)) }
        // 强制恢复沿 core 覆盖语义，可恢复旧行，仍不自动选择。
        assertTrue(DesktopSyncLocalStore(db).applyRow(table, outbound, false))
        assertNull(deletedAt(saved.id))
        assertEquals("", repo.load().primaryModelId)
    }

    @Test
    fun `remote deletion of absent model still clears stale references and persists deletion evidence`() = runBlocking<Unit> {
        repo.load()
        putMeta("ai_settings", """{"primaryModelId":"missing","assistantModelId":"missing","future":true}""")
        DesktopSyncLocalStore(db).applyTombstone(table, SyncTombstone(table, "missing", 200), true)
        assertEquals(AISettings(), repo.load())
        assertTrue(settingsJson()["future"].asBoolean)
        assertEquals(200L, deletedAt("missing"))
        assertFailsWith<IllegalArgumentException> { repo.saveModelConfig(model("missing")) }
    }

    @Test
    fun `remote deletion rolls back tombstone row and reference changes on trigger failure`() = runBlocking<Unit> {
        val saved = repo.saveModelConfig(model())
        repo.selectPrimary("m")
        repo.selectAssistant("m")
        val before = snapshot()
        for (trigger in listOf(
            "BEFORE UPDATE ON meta WHEN NEW.key = 'ai_settings'",
            "BEFORE DELETE ON model_configs",
        )) {
            failTrigger(trigger)
            assertFailsWith<SQLException> {
                DesktopSyncLocalStore(db).applyTombstone(table, SyncTombstone(table, "m", saved.updatedAt + 1), true)
            }
            assertEquals(before, snapshot())
            sql("DROP TRIGGER test_failure")
        }
        putMeta("ai_settings", "{broken")
        val corrupt = snapshot()
        assertFailsWith<IllegalStateException> {
            DesktopSyncLocalStore(db).applyTombstone(table, SyncTombstone(table, "m", saved.updatedAt + 1), true)
        }
        assertEquals(corrupt, snapshot())
    }

    @Test
    fun `overwrite restore follows core wipe then selective reference cleanup order`() = runBlocking<Unit> {
        repo.saveModelConfig(model("keep"))
        repo.saveModelConfig(model("remove"))
        repo.selectPrimary("keep")
        repo.selectAssistant("remove")
        putMeta("ai_settings", settingsJson().apply { addProperty("future", "retained") }.toString())
        val store = DesktopSyncLocalStore(db)
        val cloudRows = store.allRows(table).filter { it.id == "keep" }
        val localIds = store.allRows(table).map { it.id }.toSet()
        val cloudIds = cloudRows.map { it.id }.toSet()
        tombstone("old", 100)
        store.wipe(listOf(table))
        assertEquals("keep", repo.load().primaryModelId)
        assertEquals("remove", repo.load().assistantModelId)
        assertEquals("", repo.load().apiKey)
        store.clearModelReferences(localIds - cloudIds)
        store.deleteTombstonesFor(listOf(table))
        cloudRows.forEach { store.applyRow(table, it, false) }
        restart()
        assertEquals("keep", repo.load().primaryModelId)
        assertEquals("", repo.load().assistantModelId)
        assertEquals("env:keep", repo.load().apiKey)
        assertEquals("retained", settingsJson()["future"].asString)
        assertEquals(1, repo.modelConfigs().size)
        assertNull(deletedAt("old"))
    }

    private fun model(id: String = "m") = ModelConfig(
        id = id, alias = id, baseUrl = "https://example.test/v1", apiKey = "env:$id",
        modelName = "model-$id", createdAt = 10, updatedAt = 20,
    )

    private fun restart() {
        db.close()
        db = LingjiDesktopDb(file)
        repo = SettingsRepository(db)
    }

    private fun seed(model: ModelConfig, json: JsonObject = gson.toJsonTree(model).asJsonObject) {
        db.write { c ->
            c.prepareStatement("INSERT OR REPLACE INTO model_configs(id, updatedAt, data) VALUES(?, ?, ?)").use { ps ->
                ps.setString(1, model.id)
                ps.setLong(2, model.updatedAt)
                ps.setString(3, json.toString())
                ps.executeUpdate()
            }
        }
    }

    private fun putMeta(key: String, value: String) {
        db.write { c ->
            c.prepareStatement("INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)").use { ps ->
                ps.setString(1, key)
                ps.setString(2, value)
                ps.executeUpdate()
            }
        }
    }

    private fun meta(key: String): String? = db.read { c ->
        c.prepareStatement("SELECT value FROM meta WHERE key = ?").use { ps ->
            ps.setString(1, key)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun settingsJson() = JsonParser.parseString(assertNotNull(meta("ai_settings"))).asJsonObject

    private fun modelJson(id: String): JsonObject = db.read { c ->
        c.prepareStatement("SELECT data FROM model_configs WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> assertTrue(rs.next()); JsonParser.parseString(rs.getString(1)).asJsonObject }
        }
    }

    private fun assertNoDerivedSettings() {
        for (key in listOf("provider", "baseUrl", "apiKey", "modelName", "thinkingLevel", "assistantModel")) {
            assertFalse(settingsJson().has(key), "meta 不应保留派生字段 $key")
        }
    }

    private fun tombstone(id: String, at: Long) {
        db.write { c ->
            c.prepareStatement("INSERT OR REPLACE INTO sync_tombstones(tbl, id, deletedAt) VALUES('model_configs', ?, ?)").use { ps ->
                ps.setString(1, id)
                ps.setLong(2, at)
                ps.executeUpdate()
            }
        }
    }

    private fun deletedAt(id: String): Long? = db.read { c ->
        c.prepareStatement("SELECT deletedAt FROM sync_tombstones WHERE tbl = 'model_configs' AND id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }
    }

    private fun failTrigger(condition: String) = sql(
        "CREATE TEMP TRIGGER test_failure $condition BEGIN SELECT RAISE(ABORT, 'test failure'); END"
    )

    private fun sql(statement: String) {
        db.write { c -> c.createStatement().use { it.executeUpdate(statement) } }
    }

    /** 原始值快照同时检查模型、墓碑、引用和迁移标记，避免 load 隐藏部分落库。 */
    private fun snapshot(): List<List<String>> = db.read { c ->
        listOf(
            "SELECT id, updatedAt, data FROM model_configs ORDER BY id",
            "SELECT tbl, id, deletedAt FROM sync_tombstones ORDER BY tbl, id",
            "SELECT key, value FROM meta ORDER BY key",
        ).map { query ->
            c.createStatement().use { st ->
                st.executeQuery(query).use { rs ->
                    buildList {
                        while (rs.next()) add((1..rs.metaData.columnCount).joinToString("|") { rs.getString(it).orEmpty() })
                    }
                }
            }
        }
    }
}
