package com.lingji.app.data.db

import android.content.ContentValues
import android.content.Context
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.AgentNoticeDao
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.DiaryRevisionDao
import com.lingji.app.data.db.dao.HabitAuditDao
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.db.dao.ImpressionDao
import com.lingji.app.data.db.dao.ProfileClueDao
import com.lingji.app.data.db.dao.DreamContentDao
import com.lingji.app.data.db.dao.DreamStateDao
import com.lingji.app.data.db.dao.SayCandidateDao
import com.lingji.app.data.db.dao.FragmentDao
import com.lingji.app.data.db.dao.FolderDao
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.dao.HomeFragmentDao
import com.lingji.app.data.db.dao.ModelConfigDao
import com.lingji.app.data.db.dao.NotebookPageDao
import com.lingji.app.data.db.dao.NoteRevisionDao
import com.lingji.app.data.db.dao.SettingsDao
import com.lingji.app.data.db.dao.SubjectDao
import com.lingji.app.data.db.dao.SubjectSummaryDao
import com.lingji.app.data.db.dao.SyncTombstoneDao
import com.lingji.app.data.db.dao.TodoItemDao
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.dao.WorkflowNotebookDao
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.db.dao.McpServerDao
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.data.db.entities.AgentNoticeEntity
import com.lingji.app.data.db.entities.DiaryEntity
import com.lingji.app.data.db.entities.DiaryRevisionEntity
import com.lingji.app.data.db.entities.HabitAuditEntity
import com.lingji.app.data.db.entities.HabitEntity
import com.lingji.app.data.db.entities.ImpressionEntity
import com.lingji.app.data.db.entities.ProfileClueEntity
import com.lingji.app.data.db.entities.DreamStateEntity
import com.lingji.app.data.db.entities.SayCandidateEntity
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity
import com.lingji.app.data.db.entities.WorkflowNotebookEntryEntity
import com.lingji.app.data.db.entities.WorkflowRunEntity
import com.lingji.app.data.db.entities.WorkflowRunMessageEntity
import com.lingji.app.data.db.entities.McpServerEntity
import com.lingji.app.data.db.entities.FragmentEntity
import com.lingji.app.data.db.entities.FolderEntity
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.HomeFragmentEntity
import com.lingji.app.data.db.entities.HomeMessageEntity
import com.lingji.app.data.db.entities.ModelConfigEntity
import com.lingji.app.data.db.entities.NotebookPageEntity
import com.lingji.app.data.db.entities.NoteRevisionEntity
import com.lingji.app.data.db.entities.SettingsEntity
import com.lingji.app.data.db.entities.SubjectEntity
import com.lingji.app.data.db.entities.SubjectSummaryEntity
import com.lingji.app.data.db.entities.SyncTombstoneEntity
import com.lingji.app.data.db.entities.TodoItemEntity
import com.lingji.app.data.workflow.WorkflowAssetFiles
import java.io.File
import com.lingji.app.domain.model.APIProvider
import com.lingji.app.domain.provider.ProviderRegistry
import org.json.JSONObject

@Database(
    entities = [
        SubjectEntity::class,
        FragmentEntity::class,
        NotebookPageEntity::class,
        SettingsEntity::class,
        SubjectSummaryEntity::class,
        HomeConversationEntity::class,
        HomeMessageEntity::class,
        HomeFragmentEntity::class,
        FolderEntity::class,
        NoteRevisionEntity::class,
        SyncTombstoneEntity::class,
        TodoItemEntity::class,
        ModelConfigEntity::class,
        AgentMemoryEntity::class,
        AgentNoticeEntity::class,
        AgentWorkflowEntity::class,
        WorkflowNodeEntity::class,
        WorkflowRunEntity::class,
        WorkflowRunMessageEntity::class,
        WorkflowNotebookEntryEntity::class,
        McpServerEntity::class,
        DreamStateEntity::class,
        SayCandidateEntity::class,
        DiaryEntity::class,
        DiaryRevisionEntity::class,
        HabitEntity::class,
        HabitAuditEntity::class,
        ImpressionEntity::class,
        ProfileClueEntity::class
    ],
    // 23→24、24→25 已在 v2.4.0/v2.5.0 发布，3.0 的新表从 25 之后继续编号
    version = 40,
    exportSchema = false
)
abstract class LingjiDatabase : RoomDatabase() {

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE subjects ADD COLUMN orderIndex INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notebook_pages ADD COLUMN indexedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE subjects ADD COLUMN pageIndexJson TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE subjects ADD COLUMN lastOpenedPageId TEXT")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE settings ADD COLUMN horizontalSwipeAction TEXT NOT NULL DEFAULT 'TOGGLE_PREVIEW'")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS subject_summaries (" +
                        "subjectId TEXT NOT NULL PRIMARY KEY, " +
                        "summary TEXT NOT NULL, " +
                        "summarizedAt INTEGER NOT NULL)"
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE settings ADD COLUMN providerApiKeys TEXT NOT NULL DEFAULT '{}'")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS home_conversations (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT NOT NULL, " +
                        "created_at INTEGER NOT NULL, " +
                        "updated_at INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS home_messages (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "conversation_id TEXT NOT NULL, " +
                        "role TEXT NOT NULL, " +
                        "content TEXT NOT NULL, " +
                        "tool_calls_json TEXT, " +
                        "timestamp INTEGER NOT NULL, " +
                        "FOREIGN KEY(conversation_id) REFERENCES home_conversations(id) ON DELETE CASCADE)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_home_messages_conversation_id ON home_messages(conversation_id)")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS home_fragments (" +
                        "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                        "position INTEGER NOT NULL, " +
                        "content TEXT NOT NULL)"
                )
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS folders (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "name TEXT NOT NULL, " +
                        "orderIndex INTEGER NOT NULL DEFAULT 0, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL("ALTER TABLE subjects ADD COLUMN folderId TEXT")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE settings ADD COLUMN liteProvider TEXT NOT NULL DEFAULT 'OPENAI'")
                db.execSQL("ALTER TABLE settings ADD COLUMN liteBaseUrl TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE settings ADD COLUMN liteApiKey TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE settings ADD COLUMN liteModelName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE settings ADD COLUMN liteEnableThinking INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE home_fragments ADD COLUMN timestamp INTEGER")
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS note_revisions (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "subjectId TEXT NOT NULL, " +
                        "pageId TEXT, " +
                        "field TEXT NOT NULL, " +
                        "prevContent TEXT NOT NULL, " +
                        "prevTitle TEXT, " +
                        "batchId TEXT, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_note_revisions_subjectId ON note_revisions(subjectId)")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 云同步：为各表补充 updatedAt 时间戳（以既有时间列回填）
                db.execSQL("ALTER TABLE subjects ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE subjects SET updatedAt = createdAt")
                db.execSQL("ALTER TABLE fragments ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE fragments SET updatedAt = timestamp")
                db.execSQL("ALTER TABLE folders ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE folders SET updatedAt = createdAt")
                db.execSQL("ALTER TABLE home_messages ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE home_messages SET updatedAt = timestamp")
                db.execSQL("ALTER TABLE subject_summaries ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE subject_summaries SET updatedAt = summarizedAt")
                // 云同步：删除墓碑表
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS sync_tombstones (" +
                        "tbl TEXT NOT NULL, " +
                        "id TEXT NOT NULL, " +
                        "deletedAt INTEGER NOT NULL, " +
                        "PRIMARY KEY(tbl, id))"
                )
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 待办列表：新增待办项表与重复设置列
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS todo_items (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "subjectId TEXT NOT NULL, " +
                        "content TEXT NOT NULL, " +
                        "isDone INTEGER NOT NULL DEFAULT 0, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_todo_items_subjectId ON todo_items(subjectId)")
                db.execSQL("ALTER TABLE subjects ADD COLUMN todoRepeatType TEXT NOT NULL DEFAULT 'ONCE'")
                db.execSQL("ALTER TABLE subjects ADD COLUMN todoRepeatDays TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE subjects ADD COLUMN todoIntervalDays INTEGER NOT NULL DEFAULT 2")
                db.execSQL("ALTER TABLE subjects ADD COLUMN todoRepeatAnchorAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE subjects ADD COLUMN todoLastResetAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Agent 工具调用温度可配置，默认 0.2
                db.execSQL("ALTER TABLE settings ADD COLUMN agentTemperature REAL NOT NULL DEFAULT 0.2")
            }
        }

        /** 1.x 设置页可一键填充的预设 Base URL（MiMo 有两种套餐）。
         *  切换供应商时也会自动填充默认 URL，因此“无 key + 预设 URL”只代表浏览过，不代表配置过。 */
        private val LEGACY_PRESET_URLS: Map<String, Set<String>> = mapOf(
            "OPENAI" to setOf("https://api.openai.com/v1"),
            "DOUBAO" to setOf("https://ark.cn-beijing.volces.com/api/v3"),
            "XIAOMI" to setOf("https://api.xiaomimimo.com/v1", "https://token-plan-cn.xiaomimimo.com/v1"),
            "BAILIAN" to setOf("https://dashscope.aliyuncs.com/compatible-mode/v1"),
            "ZHIPU" to setOf("https://open.bigmodel.cn/api/paas/v4"),
            "DEEPSEEK" to setOf("https://api.deepseek.com"),
            "KIMI" to setOf("https://api.moonshot.cn/v1")
        )

        private fun isPresetUrl(provider: String, baseUrl: String): Boolean {
            if (baseUrl.isBlank()) return false
            if (baseUrl in (LEGACY_PRESET_URLS[provider] ?: emptySet())) return true
            val p = runCatching { APIProvider.valueOf(provider) }.getOrNull() ?: return false
            return baseUrl == ProviderRegistry.builtInConfig(p).defaultBaseUrl
        }

        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 模型配置独立成表，主模型/辅助模型改为引用 model_configs.id
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS model_configs (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "provider TEXT NOT NULL, " +
                        "baseUrl TEXT NOT NULL, " +
                        "apiKey TEXT NOT NULL, " +
                        "modelName TEXT NOT NULL, " +
                        "enableThinking INTEGER NOT NULL DEFAULT 0, " +
                        "createdAt INTEGER NOT NULL)"
                )
                // 旧版 settings 单例行只反映升级前最后停留的供应商界面，
                // 真正填过 key 的供应商记录在 providerApiKeys JSON 中，需逐供应商迁移，
                // 否则已配置的模型会丢失、最后浏览的供应商反而变成幻影模型。
                var primaryId = ""
                var assistantId = ""
                db.query("SELECT * FROM settings WHERE id = 'singleton'").use { cursor ->
                    if (cursor.moveToFirst()) {
                        fun str(column: String): String {
                            val i = cursor.getColumnIndex(column)
                            return if (i >= 0) cursor.getString(i) ?: "" else ""
                        }
                        fun int(column: String): Int {
                            val i = cursor.getColumnIndex(column)
                            return if (i >= 0) cursor.getInt(i) else 0
                        }
                        val now = System.currentTimeMillis()
                        val rows = LinkedHashMap<String, ContentValues>()
                        fun putRow(id: String, provider: String, baseUrl: String, apiKey: String, modelName: String, enableThinking: Int) {
                            rows[id] = ContentValues().apply {
                                put("id", id)
                                put("provider", provider)
                                put("baseUrl", baseUrl)
                                put("apiKey", apiKey)
                                put("modelName", modelName)
                                put("enableThinking", enableThinking)
                                put("createdAt", now)
                            }
                        }
                        // 1) 每个填过 key 的供应商迁移为一条模型配置（URL/模型用当前默认值）
                        val keys = runCatching { JSONObject(str("providerApiKeys")) }.getOrNull()
                        if (keys != null) {
                            for (name in keys.keys()) {
                                val key = keys.optString(name, "")
                                val p = runCatching { APIProvider.valueOf(name) }.getOrNull() ?: continue
                                if (key.isBlank()) continue
                                val config = ProviderRegistry.builtInConfig(p)
                                putRow("migrated-$name", name, config.defaultBaseUrl, key, config.defaultModelId, 0)
                            }
                        }
                        // 2) 最后停留的主模型界面：有 key 或自定义 URL 才算配置过；
                        //    配置过则覆盖同供应商的 map 行，保留界面上改过的 URL/模型/思考开关
                        val provider = str("provider").uppercase()
                        val activeProvider = runCatching { APIProvider.valueOf(provider) }.getOrNull()
                        val apiKey = str("apiKey")
                        val baseUrl = str("baseUrl")
                        val activeConfigured = activeProvider != null &&
                            (apiKey.isNotBlank() || (baseUrl.isNotBlank() && !isPresetUrl(provider, baseUrl)))
                        if (activeProvider != null) {
                            val id = "migrated-$provider"
                            val existing = rows[id]
                            if (activeConfigured) {
                                val config = ProviderRegistry.builtInConfig(activeProvider)
                                putRow(
                                    id, provider,
                                    baseUrl.ifBlank { existing?.getAsString("baseUrl") ?: config.defaultBaseUrl },
                                    apiKey.ifBlank { existing?.getAsString("apiKey") ?: "" },
                                    str("modelName").ifBlank { existing?.getAsString("modelName") ?: config.defaultModelId },
                                    int("enableThinking")
                                )
                                primaryId = id
                            } else if (existing != null) {
                                primaryId = id
                            }
                        }
                        // 3) 轻量模型迁移为辅助模型（独立行，避免与主模型同供应商时主键冲突）
                        val liteProvider = str("liteProvider").uppercase()
                        val liteProviderEnum = runCatching { APIProvider.valueOf(liteProvider) }.getOrNull()
                        val liteApiKey = str("liteApiKey")
                        val liteBaseUrl = str("liteBaseUrl")
                        val liteConfigured = liteProviderEnum != null &&
                            (liteApiKey.isNotBlank() || (liteBaseUrl.isNotBlank() && !isPresetUrl(liteProvider, liteBaseUrl)))
                        if (liteConfigured && liteProviderEnum != null) {
                            val config = ProviderRegistry.builtInConfig(liteProviderEnum)
                            putRow(
                                "migrated-assistant", liteProvider,
                                liteBaseUrl.ifBlank { config.defaultBaseUrl },
                                liteApiKey,
                                str("liteModelName").ifBlank { config.defaultModelId },
                                int("liteEnableThinking")
                            )
                            assistantId = "migrated-assistant"
                        }
                        rows.values.forEach { db.insert("model_configs", android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE, it) }
                    }
                }
                // 重建 settings 表，移除已迁移到 model_configs 的列
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS settings_new (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "primaryModelId TEXT NOT NULL DEFAULT '', " +
                        "assistantModelId TEXT NOT NULL DEFAULT '', " +
                        "agentTemperature REAL NOT NULL DEFAULT 0.2, " +
                        "horizontalSwipeAction TEXT NOT NULL DEFAULT 'TOGGLE_PREVIEW')"
                )
                db.execSQL(
                    "INSERT INTO settings_new (id, primaryModelId, assistantModelId, agentTemperature, horizontalSwipeAction) " +
                        "SELECT id, ?, ?, agentTemperature, horizontalSwipeAction FROM settings",
                    arrayOf(primaryId, assistantId)
                )
                db.execSQL("DROP TABLE settings")
                db.execSQL("ALTER TABLE settings_new RENAME TO settings")
            }
        }

        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 模型配置新增用户自定义别名，默认与模型名称一致
                db.execSQL("ALTER TABLE model_configs ADD COLUMN alias TEXT NOT NULL DEFAULT ''")
                db.execSQL("UPDATE model_configs SET alias = modelName WHERE alias = ''")
            }
        }
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 思考开关升级为思考程度，同时补充云同步所需的 updatedAt。
                // 旧列 enableThinking 不再保留，因此重建表以与实体结构严格一致。
                db.execSQL("ALTER TABLE model_configs RENAME TO model_configs_legacy")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS model_configs (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "alias TEXT NOT NULL, " +
                        "provider TEXT NOT NULL, " +
                        "baseUrl TEXT NOT NULL, " +
                        "apiKey TEXT NOT NULL, " +
                        "modelName TEXT NOT NULL, " +
                        "thinkingLevel TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "INSERT INTO model_configs " +
                        "(id, alias, provider, baseUrl, apiKey, modelName, thinkingLevel, createdAt, updatedAt) " +
                        "SELECT id, alias, provider, baseUrl, apiKey, modelName, " +
                        "CASE WHEN enableThinking = 1 THEN 'HIGH' ELSE 'OFF' END, createdAt, createdAt " +
                        "FROM model_configs_legacy"
                )
                db.execSQL("DROP TABLE model_configs_legacy")
            }
        }

        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 旧版 16_17 只迁移了升级前停留的供应商界面：未填 key 时因切换供应商
                // 自动填充的预设 URL 会留下幻影模型行（如空 key 的 Kimi）。清除这类行并解除引用。
                val phantomIds = mutableListOf<String>()
                db.query(
                    "SELECT id, provider, baseUrl, apiKey FROM model_configs " +
                        "WHERE id IN ('migrated-primary', 'migrated-assistant')"
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        if (cursor.getString(3).isNotBlank()) continue
                        if (isPresetUrl(cursor.getString(1), cursor.getString(2))) {
                            phantomIds += cursor.getString(0)
                        }
                    }
                }
                if (phantomIds.isNotEmpty()) {
                    val placeholders = phantomIds.joinToString(", ") { "?" }
                    val args = phantomIds.toTypedArray()
                    db.execSQL("DELETE FROM model_configs WHERE id IN ($placeholders)", args)
                    db.execSQL("UPDATE settings SET primaryModelId = '' WHERE primaryModelId IN ($placeholders)", args)
                    db.execSQL("UPDATE settings SET assistantModelId = '' WHERE assistantModelId IN ($placeholders)", args)
                }
            }
        }

        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 待办支持拖动排序：新增 sortOrder，并按原有创建顺序补齐位次，
                // 避免升级后所有条目位次同为 0 导致顺序不稳定。
                db.execSQL("ALTER TABLE todo_items ADD COLUMN sortOrder INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "UPDATE todo_items SET sortOrder = (" +
                        "SELECT COUNT(*) FROM todo_items AS t " +
                        "WHERE t.subjectId = todo_items.subjectId " +
                        "AND (t.createdAt < todo_items.createdAt " +
                        "OR (t.createdAt = todo_items.createdAt AND t.id < todo_items.id)))"
                )
            }
        }

        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 首页默认落地页可配置：卡片列表 / 聚合页
                db.execSQL("ALTER TABLE settings ADD COLUMN homePageMode TEXT NOT NULL DEFAULT 'CARD_LIST'")
            }
        }

        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 信息岛：待办提醒——单条待办与整个待办列表各增加提醒设置。
                db.execSQL("ALTER TABLE todo_items ADD COLUMN reminderEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE todo_items ADD COLUMN reminderMinutes INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE todo_items ADD COLUMN reminderAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE subjects ADD COLUMN todoReminderEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE subjects ADD COLUMN todoReminderMinutes INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE subjects ADD COLUMN todoReminderAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 信息岛：待办自动排序——开启后勾选完成的条目自动移到列表末尾
                db.execSQL("ALTER TABLE subjects ADD COLUMN todoAutoSortDone INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 信息岛：文件夹嵌套——parentId 指向父文件夹，null 表示位于首页顶层
                db.execSQL("ALTER TABLE folders ADD COLUMN parentId TEXT")
            }
        }

        val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 3.0 助理：长期记忆与定时通知
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS agent_memories (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "content TEXT NOT NULL, " +
                        "category TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS agent_notices (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "target TEXT NOT NULL, " +
                        "content TEXT NOT NULL, " +
                        "triggerAt INTEGER NOT NULL, " +
                        "status TEXT NOT NULL, " +
                        "result TEXT, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
            }
        }

        val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 3.0 助理：手机操控工作流（经验沉淀 + 节点状态机执行）
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS agent_workflows (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "name TEXT NOT NULL, " +
                        "description TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS workflow_nodes (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "workflowId TEXT NOT NULL, " +
                        "orderIndex INTEGER NOT NULL, " +
                        "title TEXT NOT NULL, " +
                        "instructions TEXT NOT NULL, " +
                        "imagesJson TEXT NOT NULL, " +
                        "exitCondition TEXT NOT NULL, " +
                        "toolAllowlistJson TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_workflow_nodes_workflowId ON workflow_nodes(workflowId)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS workflow_runs (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "workflowId TEXT NOT NULL, " +
                        "currentNodeIndex INTEGER NOT NULL, " +
                        "status TEXT NOT NULL, " +
                        "handoff TEXT NOT NULL, " +
                        "pendingQuestion TEXT, " +
                        "pendingImage TEXT, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS workflow_run_messages (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "runId TEXT NOT NULL, " +
                        "nodeIndex INTEGER NOT NULL, " +
                        "role TEXT NOT NULL, " +
                        "content TEXT NOT NULL, " +
                        "imageUri TEXT, " +
                        "timestamp INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_workflow_run_messages_runId ON workflow_run_messages(runId)")
            }
        }

        val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 节点改为 Markdown 文档（四强制字段 + 命名跳转）；旧结构化节点合成 Markdown 保留
                db.execSQL("ALTER TABLE workflow_nodes RENAME TO workflow_nodes_old")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS workflow_nodes (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "workflowId TEXT NOT NULL, " +
                        "orderIndex INTEGER NOT NULL, " +
                        "name TEXT NOT NULL, " +
                        "markdown TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                // 注意：先 DROP 旧表再建索引。旧索引随 RENAME 仍挂在 workflow_nodes_old 上，
                // 若提前 CREATE INDEX IF NOT EXISTS 会因同名索引已存在而跳过，随后 DROP 旧表把索引一并删除。
                val rows = mutableListOf<Array<Any?>>()
                db.query("SELECT * FROM workflow_nodes_old ORDER BY workflowId, orderIndex").use { cursor ->
                    while (cursor.moveToNext()) {
                        rows.add(
                            arrayOf(
                                cursor.getString(0), cursor.getString(1), cursor.getInt(2),
                                cursor.getString(3), cursor.getString(4), cursor.getString(5),
                                cursor.getString(6), cursor.getLong(8), cursor.getLong(9)
                            )
                        )
                    }
                }
                rows.forEachIndexed { i, row ->
                    val workflowId = row[1] as String
                    val title = row[3] as String
                    val instructions = row[4] as String
                    val imagesJson = row[5] as String
                    val exitCondition = row[6] as String
                    val next = rows.getOrNull(i + 1)
                        ?.takeIf { it[1] == workflowId }
                        ?.let { it[3] as String }
                        ?: "结束"
                    val markdown = buildString {
                        append("#描述\n").append(title).append('\n')
                        append("#代理者\n手机操作\n")
                        append("#操作与结束条件\n").append(instructions).append('\n')
                        if (exitCondition.isNotBlank()) append("完成判据：").append(exitCondition).append('\n')
                        append("#下个节点名称\n").append(next)
                        runCatching {
                            org.json.JSONArray(imagesJson).let { arr ->
                                for (j in 0 until arr.length()) {
                                    append("\n![图示](").append(arr.getString(j)).append(')')
                                }
                            }
                        }
                    }
                    db.execSQL(
                        "INSERT INTO workflow_nodes (id, workflowId, orderIndex, name, markdown, createdAt, updatedAt) VALUES (?,?,?,?,?,?,?)",
                        arrayOf(row[0], workflowId, row[2], title, markdown, row[7], row[8])
                    )
                }
                db.execSQL("DROP TABLE workflow_nodes_old")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_workflow_nodes_workflowId ON workflow_nodes(workflowId)")
                db.execSQL("ALTER TABLE workflow_runs ADD COLUMN currentNodeName TEXT NOT NULL DEFAULT ''")
                // 旧暂停运行按已有 currentNodeIndex 回填节点名，恢复时不再从首节点重跑
                db.execSQL(
                    "UPDATE workflow_runs SET currentNodeName = COALESCE((" +
                        "SELECT name FROM workflow_nodes WHERE workflow_nodes.workflowId = workflow_runs.workflowId " +
                        "AND workflow_nodes.orderIndex = workflow_runs.currentNodeIndex), '')"
                )
            }
        }

        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 3.0 助理：工作流累计访问次数持久化，恢复暂停运行时继续累计，避免绕过循环上限
                db.execSQL("ALTER TABLE workflow_runs ADD COLUMN visitCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 3.0 分享接力：工作流运行保存外部输入与附图，暂停恢复后仍可继续处理
                db.execSQL("ALTER TABLE workflow_runs ADD COLUMN input TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE workflow_runs ADD COLUMN inputImagesJson TEXT NOT NULL DEFAULT '[]'")
            }
        }

        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 3.0 助理：MCP 服务器配置
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS mcp_servers (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "name TEXT NOT NULL, " +
                        "url TEXT NOT NULL, " +
                        "token TEXT NOT NULL, " +
                        "enabled INTEGER NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
            }
        }

        val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 兼容已安装 28~31 版的用户：这些路径不会经过 27→28，需在这里补回暂停运行的节点名。
                db.execSQL(
                    "UPDATE workflow_runs SET currentNodeName = COALESCE((" +
                        "SELECT name FROM workflow_nodes WHERE workflow_nodes.workflowId = workflow_runs.workflowId " +
                        "AND workflow_nodes.orderIndex = workflow_runs.currentNodeIndex), '') " +
                        "WHERE currentNodeName = ''"
                )
                // 消息树：parent_id 分支链 + 会话活动路径末端。
                // 存量平铺消息按会话内时间序回填为线性链，活动 leaf 取最后一条。
                db.execSQL("ALTER TABLE home_messages ADD COLUMN parent_id TEXT")
                db.execSQL("ALTER TABLE home_conversations ADD COLUMN active_leaf_id TEXT")
                db.query("SELECT id FROM home_conversations").use { convCursor ->
                    while (convCursor.moveToNext()) {
                        val convId = convCursor.getString(0)
                        var prev: String? = null
                        var last: String? = null
                        db.query(
                            "SELECT id FROM home_messages WHERE conversation_id = ? ORDER BY timestamp ASC, id ASC",
                            arrayOf(convId)
                        ).use { msgCursor ->
                            while (msgCursor.moveToNext()) {
                                val mid = msgCursor.getString(0)
                                db.execSQL("UPDATE home_messages SET parent_id = ? WHERE id = ?", arrayOf(prev, mid))
                                prev = mid
                                last = mid
                            }
                        }
                        if (last != null) {
                            db.execSQL("UPDATE home_conversations SET active_leaf_id = ? WHERE id = ?", arrayOf(last, convId))
                        }
                    }
                }
            }
        }

        val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 灵记想说：设备级 dream 状态、候选池与日记。
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS dream_state (" +
                        "id INTEGER NOT NULL PRIMARY KEY, " +
                        "watermark INTEGER NOT NULL, " +
                        "lastDreamAt INTEGER NOT NULL, " +
                        "quotaDate TEXT NOT NULL, " +
                        "chatQuota INTEGER NOT NULL, " +
                        "chatUsed INTEGER NOT NULL, " +
                        "lastImportanceAt INTEGER NOT NULL, " +
                        "lastDailyAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO dream_state (id, watermark, lastDreamAt, quotaDate, chatQuota, chatUsed, lastImportanceAt, lastDailyAt) " +
                        "VALUES (1, strftime('%s','now') * 1000, 0, '', 0, 0, 0, strftime('%s','now') * 1000)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS say_candidates (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "content TEXT NOT NULL, " +
                        "level TEXT NOT NULL, " +
                        "eventKey TEXT NOT NULL, " +
                        "score INTEGER NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "expiresAt INTEGER NOT NULL, " +
                        "deliverAt INTEGER NOT NULL, " +
                        "status TEXT NOT NULL, " +
                        "noticeId TEXT, " +
                        "blockedDay TEXT, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_say_candidates_eventKey ON say_candidates(eventKey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_say_candidates_status ON say_candidates(status)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS diary (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "date TEXT NOT NULL, " +
                        "body TEXT NOT NULL, " +
                        "summary TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_diary_date ON diary(date)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS episodes (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "date TEXT NOT NULL, " +
                        "sourceType TEXT NOT NULL, " +
                        "sourceId TEXT NOT NULL, " +
                        "summary TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_episodes_date ON episodes(date)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_episodes_source_id ON episodes(sourceId)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS habits (" +
                        "key TEXT NOT NULL PRIMARY KEY, " +
                        "statement TEXT NOT NULL, " +
                        "triggerJson TEXT NOT NULL, " +
                        "score REAL NOT NULL, " +
                        "firstSeen TEXT NOT NULL, " +
                        "lastSeen TEXT NOT NULL, " +
                        "status TEXT NOT NULL, " +
                        "evidenceJson TEXT NOT NULL, " +
                        "lastDecayDate TEXT NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_habits_status ON habits(status)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_habits_lastSeen ON habits(lastSeen)")
                db.execSQL("ALTER TABLE settings ADD COLUMN dreamEnabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE settings ADD COLUMN chatSayEnabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE settings ADD COLUMN urgentSayEnabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE settings ADD COLUMN dndEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE settings ADD COLUMN dndStartMinutes INTEGER NOT NULL DEFAULT 1320")
                db.execSQL("ALTER TABLE settings ADD COLUMN dndEndMinutes INTEGER NOT NULL DEFAULT 480")
                db.execSQL("ALTER TABLE settings ADD COLUMN dreamDebounceMinutes INTEGER NOT NULL DEFAULT 30")
                // 历史助理动态默认视为已读，避免升级后全部变成未读。
                db.execSQL("ALTER TABLE home_messages ADD COLUMN proactive_type TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE home_messages ADD COLUMN proactive_level TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE home_messages ADD COLUMN event_key TEXT")
                db.execSQL("ALTER TABLE home_messages ADD COLUMN read_at INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "UPDATE home_messages SET proactive_type = 'NOTICE', proactive_level = 'SYSTEM', read_at = updatedAt " +
                        "WHERE conversation_id = 'agent-notice-inbox' AND role != 'user'"
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_home_messages_event_key ON home_messages(event_key)")
            }
        }

        val MIGRATION_33_34 = object : Migration(33, 34) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 习惯定稿：日记日期证据、生命周期内部字段、累计证据日与修订/审计。
                db.execSQL("ALTER TABLE habits ADD COLUMN supportDays INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE habits ADD COLUMN belowSince TEXT")
                db.execSQL("ALTER TABLE habits ADD COLUMN revivedAt TEXT")
                db.execSQL("ALTER TABLE habits ADD COLUMN decayAppliedDays INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE habits ADD COLUMN needsRecheck INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE habits ADD COLUMN statementHistoryJson TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE habits ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE habits SET createdAt = updatedAt")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_habits_createdAt ON habits(createdAt)")

                // 日记用户编辑传导与摘要失效。
                db.execSQL("ALTER TABLE diary ADD COLUMN summaryStale INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE diary ADD COLUMN editedAt INTEGER")
                db.execSQL("ALTER TABLE diary ADD COLUMN revision INTEGER NOT NULL DEFAULT 0")

                // weekly deep_sleep 频率闸门。
                db.execSQL("ALTER TABLE dream_state ADD COLUMN lastDeepSleepAt INTEGER NOT NULL DEFAULT 0")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS diary_revisions (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "diaryId TEXT NOT NULL, " +
                        "diaryDate TEXT NOT NULL, " +
                        "body TEXT NOT NULL, " +
                        "summary TEXT NOT NULL, " +
                        "kind TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_diary_revisions_diaryId ON diary_revisions(diaryId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_diary_revisions_diaryDate ON diary_revisions(diaryDate)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS habit_audit (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "habitKey TEXT NOT NULL, " +
                        "action TEXT NOT NULL, " +
                        "actor TEXT NOT NULL, " +
                        "beforeScore REAL, " +
                        "afterScore REAL, " +
                        "beforeStatus TEXT, " +
                        "afterStatus TEXT, " +
                        "evidenceDate TEXT, " +
                        "detail TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_habit_audit_habitKey ON habit_audit(habitKey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_habit_audit_createdAt ON habit_audit(createdAt)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS impressions (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "text TEXT NOT NULL, " +
                        "evidenceJson TEXT NOT NULL, " +
                        "weekKey TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL, " +
                        "dismissed INTEGER NOT NULL, " +
                        "userCorrected INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_impressions_weekKey ON impressions(weekKey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_impressions_dismissed ON impressions(dismissed)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_impressions_createdAt ON impressions(createdAt)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS profile_clues (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "content TEXT NOT NULL, " +
                        "evidenceJson TEXT NOT NULL, " +
                        "status TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_profile_clues_status ON profile_clues(status)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_profile_clues_createdAt ON profile_clues(createdAt)")

                // 早期 evidence 存 episode id；先尽量还原成日记日期，再废除 episode 层。
                val episodeDateById = mutableMapOf<String, String>()
                db.query("SELECT id, date FROM episodes").use { cursor ->
                    while (cursor.moveToNext()) {
                        episodeDateById[cursor.getString(0)] = cursor.getString(1)
                    }
                }
                val dateRegex = Regex("^\\d{4}-\\d{2}-\\d{2}$")
                val habitRows = mutableListOf<Array<Any?>>()
                db.query("SELECT key, evidenceJson, firstSeen, lastSeen FROM habits").use { cursor ->
                    while (cursor.moveToNext()) {
                        habitRows.add(arrayOf(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(3)))
                    }
                }
                habitRows.forEach { row ->
                    val key = row[0] as String
                    val evidence = runCatching {
                        com.google.gson.JsonParser.parseString(row[1] as String).asJsonArray
                            .mapNotNull { element ->
                                val value = element.asString
                                if (dateRegex.matches(value)) value else episodeDateById[value]
                            }
                    }.getOrDefault(emptyList()).distinct().sorted()
                    val values = ContentValues().apply {
                        put("evidenceJson", com.google.gson.Gson().toJson(evidence))
                        put("supportDays", evidence.size)
                        put("needsRecheck", 1)
                        if (evidence.isNotEmpty()) {
                            put("firstSeen", evidence.first())
                            put("lastSeen", evidence.last())
                        }
                    }
                    db.update("habits", android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE, values, "key = ?", arrayOf(key))
                }
                db.execSQL("DROP TABLE episodes")
            }
        }

        val MIGRATION_34_35 = object : Migration(34, 35) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 免打扰新增「不定时」模式：老用户保持原有的定时时段行为。
                db.execSQL("ALTER TABLE settings ADD COLUMN dndMode TEXT NOT NULL DEFAULT 'SCHEDULED'")
            }
        }

        val MIGRATION_35_36 = object : Migration(35, 36) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 信息岛：重要通知默认使用 Android 16 灵动岛（实时动态）。
                db.execSQL("ALTER TABLE settings ADD COLUMN liveUpdateEnabled INTEGER NOT NULL DEFAULT 1")
            }
        }

        /**
         * 工作流图示由 Markdown 内嵌 base64 迁移为资产引用。
         *
         * - 迁移前把原始 markdown 备份到 `<filesDir>/workflows/_migration_backup/` 下的 jsonl 文件
         * - 单张图片写盘失败时保留原 data URI，不丢数据
         * - 幂等：没有 data:image 的节点不会被改写
         */
        fun migration36To37(context: Context): Migration = object : Migration(36, 37) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val rows = mutableListOf<Triple<String, String, String>>()
                db.query("SELECT id, workflowId, markdown FROM workflow_nodes").use { cursor ->
                    while (cursor.moveToNext()) {
                        rows += Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))
                    }
                }
                if (rows.isEmpty()) return

                val root = File(context.filesDir, WorkflowAssetFiles.ROOT_FOLDER)
                val backupDir = File(root, "_migration_backup").apply { mkdirs() }
                runCatching {
                    File(backupDir, "v36_to_v37_${System.currentTimeMillis()}.jsonl")
                        .bufferedWriter()
                        .use { writer ->
                            rows.forEach { (id, workflowId, markdown) ->
                                writer.write(
                                    "{\"id\":${JSONObject.quote(id)}," +
                                        "\"workflowId\":${JSONObject.quote(workflowId)}," +
                                        "\"markdown\":${JSONObject.quote(markdown)}}"
                                )
                                writer.newLine()
                            }
                        }
                }

                val assets = WorkflowAssetFiles(root)
                rows.forEach { (id, workflowId, markdown) ->
                    if (!markdown.contains("data:image", ignoreCase = true)) return@forEach
                    val migrated = runCatching { assets.migrateMarkdown(workflowId, markdown) }
                        .getOrDefault(markdown)
                    if (migrated != markdown) {
                        db.execSQL(
                            "UPDATE workflow_nodes SET markdown = ? WHERE id = ?",
                            arrayOf(migrated, id)
                        )
                    }
                }
            }
        }

        /**
         * 37→38：运行记事本（workflow_notebook_entries）。
         *
         * 新表，无历史数据需要搬迁；主键 (runId, entryKey) 天然幂等，
         * 老版本降级时表数据留在库里不影响其他表（Room 不会自动删）。
         */
        val MIGRATION_37_38 = object : Migration(37, 38) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS workflow_notebook_entries (" +
                        "runId TEXT NOT NULL, " +
                        "entryKey TEXT NOT NULL, " +
                        "value TEXT NOT NULL, " +
                        "workflowId TEXT NOT NULL, " +
                        "nodeName TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL, " +
                        "PRIMARY KEY(runId, entryKey))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_workflow_notebook_entries_runId ON workflow_notebook_entries(runId)")
            }
        }

        /**
         * 38→39：回答气泡的两项派生数据（引用链接、思考用时）。
         *
         * 都是「一轮回答」的展示附件，不是新的事实来源：旧行留 null/0，
         * 界面按「没有就不显示」处理，因此不需要搬迁历史数据。
         * 引用 JSON 由共享层 `WebCitations.encode` 产出，两端读同一份格式。
         */
        val MIGRATION_38_39 = object : Migration(38, 39) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE home_messages ADD COLUMN citations_json TEXT")
                db.execSQL("ALTER TABLE home_messages ADD COLUMN thinking_ms INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * 39→40：待办项记下「什么时候勾的」（todo_items.completedAt）。
         *
         * 不能复用 updatedAt：编辑正文、拖动排序、自动沉底整表重写、新周期重置都会刷它，
         * 那些时刻跟「用户什么时候完成」没有关系。
         * 历史行统一留 0（= 从未完成/无从考证），不回填 updatedAt——dream 看到 0 就不渲染时间，
         * 比编一个完成时刻更诚实。
         */
        val MIGRATION_39_40 = object : Migration(39, 40) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE todo_items ADD COLUMN completedAt INTEGER NOT NULL DEFAULT 0")
            }
        }
    }
    abstract fun subjectDao(): SubjectDao
    abstract fun fragmentDao(): FragmentDao
    abstract fun notebookPageDao(): NotebookPageDao
    abstract fun settingsDao(): SettingsDao
    abstract fun subjectSummaryDao(): SubjectSummaryDao
    abstract fun homeChatDao(): HomeChatDao
    abstract fun homeFragmentDao(): HomeFragmentDao
    abstract fun folderDao(): FolderDao
    abstract fun noteRevisionDao(): NoteRevisionDao
    abstract fun syncTombstoneDao(): SyncTombstoneDao
    abstract fun todoItemDao(): TodoItemDao
    abstract fun modelConfigDao(): ModelConfigDao
    abstract fun agentMemoryDao(): AgentMemoryDao
    abstract fun agentNoticeDao(): AgentNoticeDao
    abstract fun workflowDao(): WorkflowDao
    abstract fun workflowRunDao(): WorkflowRunDao
    abstract fun workflowNotebookDao(): WorkflowNotebookDao
    abstract fun mcpServerDao(): McpServerDao
    abstract fun dreamStateDao(): DreamStateDao
    abstract fun sayCandidateDao(): SayCandidateDao
    abstract fun diaryDao(): DiaryDao
    abstract fun diaryRevisionDao(): DiaryRevisionDao
    abstract fun habitDao(): HabitDao
    abstract fun habitAuditDao(): HabitAuditDao
    abstract fun impressionDao(): ImpressionDao
    abstract fun profileClueDao(): ProfileClueDao
    abstract fun dreamContentDao(): DreamContentDao
}
