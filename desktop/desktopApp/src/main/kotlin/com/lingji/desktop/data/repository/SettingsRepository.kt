package com.lingji.desktop.data.repository

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.lingji.core.model.APIProvider
import com.lingji.core.model.AISettings
import com.lingji.core.model.ModelConfig
import com.lingji.core.model.ThinkingLevel
import com.lingji.core.provider.ProviderRegistry
import com.lingji.desktop.data.db.LingjiDesktopDb
import java.sql.Connection
import java.util.UUID

/** 模型整行 JSON 可同步；主辅引用、温度仅保存在本机 meta.ai_settings。 */
class SettingsRepository(private val db: LingjiDesktopDb) {
    // 首次访问才迁移；所有入口都在同一 Connection 事务内完成，不能嵌套 db.write。
    fun load(): AISettings = db.write { c ->
        val settings = migrate(c)
        val primaryId = settings.text("primaryModelId").orEmpty()
        val assistantId = settings.text("assistantModelId").orEmpty()
        val primary = modelRow(c, primaryId)?.value()
        val assistant = modelRow(c, assistantId)?.value()
        AISettings(
            primaryModelId = primaryId,
            assistantModelId = assistantId,
            provider = primary?.provider ?: APIProvider.OPENAI,
            baseUrl = primary?.baseUrl.orEmpty(),
            apiKey = primary?.apiKey.orEmpty(),
            modelName = primary?.modelName.orEmpty(),
            thinkingLevel = primary?.thinkingLevel ?: ThinkingLevel.OFF,
            agentTemperature = settings.temperature(),
            assistantModel = assistant,
        )
    }

    fun modelConfigs(): List<ModelConfig> = db.write { c ->
        migrate(c)
        c.createStatement().use { st ->
            st.executeQuery("SELECT id, updatedAt, data FROM model_configs ORDER BY id").use { rs ->
                buildList {
                    while (rs.next()) add(ModelRow(rs.getString(1), rs.getLong(2), parse(rs.getString(3), "模型配置")).value())
                }.sortedWith(compareBy<ModelConfig> { it.createdAt }.thenBy { it.id })
            }
        }
    }

    /** 普通 CRUD 不改变主辅选择；已有墓碑的 ID 必须由调用方换成新 ID。 */
    fun saveModelConfig(config: ModelConfig): ModelConfig = db.write { c ->
        migrate(c)
        requireWritable(c, config.id)
        putModel(c, config, modelRow(c, config.id), nextTimestamp(c, config.updatedAt))
    }

    fun deleteModelConfig(id: String) {
        require(id.isNotBlank()) { "模型 ID 不能为空" }
        db.write { c ->
            migrate(c)
            // 删除不需要解析模型 JSON，损坏的模型也能显式删除。
            val exists = c.prepareStatement("SELECT 1 FROM model_configs WHERE id = ?").use { ps ->
                ps.setString(1, id)
                ps.executeQuery().use { it.next() }
            }
            if (exists) {
                val now = nextTimestamp(c)
                c.prepareStatement(
                    "INSERT INTO sync_tombstones(tbl, id, deletedAt) VALUES('model_configs', ?, ?) " +
                        "ON CONFLICT(tbl, id) DO UPDATE SET deletedAt = MAX(deletedAt, excluded.deletedAt)"
                ).use { ps ->
                    ps.setString(1, id)
                    ps.setLong(2, now)
                    ps.executeUpdate()
                }
                c.prepareStatement("DELETE FROM model_configs WHERE id = ?").use { ps ->
                    ps.setString(1, id)
                    ps.executeUpdate()
                }
            }
            clearModelReferences(c, setOf(id))
        }
    }

    fun selectPrimary(id: String) = select("primaryModelId", id)

    fun selectAssistant(id: String) = select("assistantModelId", id)

    private fun select(field: String, id: String) {
        db.write { c ->
            val settings = migrate(c)
            requireSelection(c, id)
            settings.addProperty(field, id)
            saveReferences(c, settings)
        }
    }

    /**
     * 兼容自动化旧入口：提供的主模型字段写入显式 ID、当前选择或新 UUID。
     * 非空引用失效时拒绝整个事务，不能把迟到的自动化保存当成新建或复活。
     */
    fun save(settings: AISettings) {
        require(settings.agentTemperature.isFinite()) { "Agent 温度必须是有限数值" }
        db.write { c ->
            val local = migrate(c)
            val selected = settings.primaryModelId.ifEmpty { local.text("primaryModelId").orEmpty() }
            val id = selected.ifEmpty { UUID.randomUUID().toString() }
            if (selected.isNotEmpty()) requireSelection(c, selected)
            requireSelection(c, settings.assistantModelId)
            requireWritable(c, id)
            val old = modelRow(c, id)
            val config = ModelConfig(
                id = id,
                alias = old?.value()?.alias.orEmpty(),
                provider = settings.provider,
                baseUrl = settings.baseUrl,
                apiKey = settings.apiKey,
                modelName = settings.modelName,
                thinkingLevel = settings.thinkingLevel,
                createdAt = old?.value()?.createdAt ?: System.currentTimeMillis(),
                updatedAt = old?.updatedAt ?: 0L,
            )
            putModel(c, config, old, nextTimestamp(c, config.updatedAt))
            local.addProperty("primaryModelId", id)
            local.addProperty("assistantModelId", settings.assistantModelId)
            local.addProperty("agentTemperature", settings.agentTemperature)
            saveReferences(c, local)
        }
    }

    private fun requireSelection(c: Connection, id: String) {
        if (id.isEmpty()) return
        requireWritable(c, id)
        require(modelRow(c, id) != null) { "模型不存在或已删除，请重新选择" }
    }

    private fun requireWritable(c: Connection, id: String) {
        require(id.isNotBlank()) { "模型 ID 不能为空" }
        val deleted = c.prepareStatement("SELECT 1 FROM sync_tombstones WHERE tbl = 'model_configs' AND id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { it.next() }
        }
        require(!deleted) { "模型已删除，不能复用原 ID，请新建模型" }
    }

    private data class ModelRow(val id: String, val updatedAt: Long, val json: JsonObject) {
        // 不让 Gson 绕过 Kotlin 构造器，缺失字段用明确默认值；索引列是 ID/时间的准据。
        fun value() = ModelConfig(
            id = id,
            alias = json.text("alias").orEmpty(),
            provider = runCatching { APIProvider.valueOf(json.text("provider").orEmpty().uppercase()) }
                .getOrDefault(APIProvider.OPENAI),
            baseUrl = json.text("baseUrl").orEmpty(),
            apiKey = json.text("apiKey").orEmpty(),
            modelName = json.text("modelName").orEmpty(),
            thinkingLevel = runCatching { ThinkingLevel.valueOf(json.text("thinkingLevel").orEmpty()) }
                .getOrDefault(ThinkingLevel.OFF),
            createdAt = json.get("createdAt")?.takeUnless { it.isJsonNull }?.asLong ?: 0L,
            updatedAt = updatedAt,
        )
    }

    private fun modelRow(c: Connection, id: String): ModelRow? {
        if (id.isEmpty()) return null
        return c.prepareStatement("SELECT updatedAt, data FROM model_configs WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs ->
                if (rs.next()) ModelRow(id, rs.getLong(1), parse(rs.getString(2), "模型配置")) else null
            }
        }
    }

    private fun putModel(c: Connection, value: ModelConfig, old: ModelRow?, now: Long): ModelConfig {
        val saved = value.copy(createdAt = old?.value()?.createdAt ?: value.createdAt, updatedAt = now)
        val json = old?.json ?: JsonObject()
        gson.toJsonTree(saved).asJsonObject.entrySet().forEach { (key, field) -> json.add(key, field) }
        c.prepareStatement(
            "INSERT INTO model_configs(id, updatedAt, data) VALUES(?, ?, ?) " +
                "ON CONFLICT(id) DO UPDATE SET updatedAt = excluded.updatedAt, data = excluded.data"
        ).use { ps ->
            ps.setString(1, saved.id)
            ps.setLong(2, now)
            ps.setString(3, json.toString())
            ps.executeUpdate()
        }
        return saved
    }

    /** 越过模型行、模型墓碑、模型水位及调用方时间；溢出时整个事务回滚。 */
    private fun nextTimestamp(c: Connection, floor: Long = 0L): Long {
        val previous = c.createStatement().use { st ->
            st.executeQuery(
                """
                SELECT MAX(t) FROM (
                    SELECT MAX(updatedAt) AS t FROM model_configs
                    UNION ALL SELECT MAX(deletedAt) FROM sync_tombstones WHERE tbl = 'model_configs'
                    UNION ALL SELECT CAST(value AS INTEGER) FROM meta WHERE key = 'sync_wm_models'
                )
                """.trimIndent()
            ).use { rs -> rs.next(); rs.getLong(1) }
        }
        val maximum = maxOf(previous, floor, 0L)
        check(maximum < Long.MAX_VALUE) { "模型时间戳已达上限，无法安全保存或删除" }
        return maxOf(System.currentTimeMillis(), maximum + 1L)
    }

    private fun migrate(c: Connection): JsonObject {
        val raw = meta(c, SETTINGS_KEY)
        val settings = raw?.let { parse(it, "AI 设置") } ?: JsonObject()
        // 损坏的已知字段也不能被静默当作空引用而覆盖。
        settings.text("primaryModelId")
        settings.text("assistantModelId")
        settings.temperature()
        if (meta(c, MIGRATION_KEY) == "1") return settings

        val hasLegacy = legacyFields.map { settings.text(it) }.any { !it.isNullOrBlank() }
        val hasNewReferences = settings.has("primaryModelId") || settings.has("assistantModelId")
        val hasModelsOrDeletions = c.createStatement().use { st ->
            st.executeQuery(
                "SELECT 1 FROM model_configs UNION ALL SELECT 1 FROM sync_tombstones WHERE tbl = 'model_configs' LIMIT 1"
            ).use { it.next() }
        }
        // 已有多模型（包括显式清空的引用）表示新结构已生效，不复制过时的单套配置。
        if (hasLegacy && !hasNewReferences && !hasModelsOrDeletions) {
            val provider = runCatching { APIProvider.valueOf(settings.text("provider").orEmpty()) }
                .getOrDefault(APIProvider.OPENAI)
            val defaults = ProviderRegistry.builtInConfig(provider)
            val value = ModelConfig(
                provider = provider,
                baseUrl = settings.text("baseUrl")?.takeIf { it.isNotBlank() } ?: defaults.defaultBaseUrl,
                apiKey = settings.text("apiKey").orEmpty(), // env:NAME / ${NAME} 原样保留，不在存储层解析。
                modelName = settings.text("modelName")?.takeIf { it.isNotBlank() } ?: defaults.defaultModelId,
                thinkingLevel = runCatching { ThinkingLevel.valueOf(settings.text("thinkingLevel").orEmpty()) }
                    .getOrDefault(defaults.defaultThinkingLevel),
            )
            putModel(c, value, null, nextTimestamp(c, value.updatedAt))
            settings.addProperty("primaryModelId", value.id)
        }
        if (raw != null) saveReferences(c, settings)
        putMeta(c, MIGRATION_KEY, "1")
        return settings
    }

    companion object {
        private const val SETTINGS_KEY = "ai_settings"
        private const val MIGRATION_KEY = "ai_settings_models_migrated"
        private val legacyFields = listOf("provider", "baseUrl", "apiKey", "modelName", "thinkingLevel")
        private val gson = GsonBuilder().setStrictness(Strictness.STRICT).create()

        /** 供同步删除/覆盖恢复复用：只使用调用方的 Connection，不建库、不迁移、不嵌套事务。 */
        internal fun clearModelReferences(c: Connection, removedIds: Set<String>) {
            if (removedIds.isEmpty()) return
            val raw = meta(c, SETTINGS_KEY) ?: return
            val settings = parse(raw, "AI 设置")
            var changed = false
            for (field in listOf("primaryModelId", "assistantModelId")) {
                val id = settings.text(field).orEmpty()
                if (id.isNotEmpty() && id in removedIds) {
                    settings.addProperty(field, "")
                    changed = true
                }
            }
            if (changed) saveReferences(c, settings)
        }

        private fun saveReferences(c: Connection, settings: JsonObject) {
            // 删除派生字段及旧明文密钥副本；其余未知字段保留。
            legacyFields.forEach { settings.remove(it) }
            settings.remove("assistantModel")
            putMeta(c, SETTINGS_KEY, settings.toString())
        }

        private fun parse(raw: String, label: String): JsonObject = try {
            requireNotNull(gson.fromJson(raw, JsonObject::class.java))
        } catch (_: Exception) {
            throw IllegalStateException("$label JSON 无效，原始数据未修改，请修复后重试")
        }

        private fun JsonObject.text(key: String): String? {
            val value = get(key)?.takeUnless { it.isJsonNull } ?: return null
            check(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "设置字段 $key 无效，原始数据未修改" }
            return value.asString
        }

        private fun JsonObject.temperature(): Double {
            val value = get("agentTemperature")?.takeUnless { it.isJsonNull } ?: return 0.2
            val temperature = runCatching { value.asDouble }.getOrNull()
            check(temperature != null && temperature.isFinite()) { "Agent 温度无效，原始数据未修改" }
            return temperature
        }

        private fun meta(c: Connection, key: String): String? =
            c.prepareStatement("SELECT value FROM meta WHERE key = ?").use { ps ->
                ps.setString(1, key)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }

        private fun putMeta(c: Connection, key: String, value: String) {
            c.prepareStatement(
                "INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value"
            ).use { ps ->
                ps.setString(1, key)
                ps.setString(2, value)
                ps.executeUpdate()
            }
        }
    }
}
