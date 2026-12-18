package com.lingji.desktop.data.db

import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * 桌面端本地库（SQLite，JDBC + 显式 SQL）。
 *
 * 表结构对齐 Android Room 实体（subjects / fragments / notebook_pages / folders /
 * todo_items 及全部列名），方便后续 .ling / 同步互通；新库直接建表，不背 Android 的
 * 36 版迁移链。老库加列走 [ensureColumns]。所有访问串行化在一把锁内，避免多线程写冲突。
 */
class LingjiDesktopDb(val dbFile: File) {

    private val lock = Any()

    private val connection: Connection by lazy {
        dbFile.parentFile?.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").also { c ->
            c.createStatement().use { st ->
                st.execute("PRAGMA journal_mode=WAL")
                st.execute("PRAGMA synchronous=NORMAL")
            }
            createSchema(c)
        }
    }

    fun <T> read(block: (Connection) -> T): T = synchronized(lock) { block(connection) }

    fun <T> write(block: (Connection) -> T): T = synchronized(lock) {
        val c = connection
        c.autoCommit = false
        try {
            val result = block(c)
            c.commit()
            result
        } catch (t: Throwable) {
            runCatching { c.rollback() }
            throw t
        } finally {
            c.autoCommit = true
        }
    }

    fun close() = synchronized(lock) { runCatching { connection.close() } }

    private fun createSchema(c: Connection) {
        c.createStatement().use { st ->
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS subjects (
                    id TEXT PRIMARY KEY NOT NULL,
                    title TEXT NOT NULL,
                    type TEXT NOT NULL,
                    aggregatedNote TEXT NOT NULL DEFAULT '',
                    prevAggregatedNote TEXT,
                    studyPlan TEXT NOT NULL DEFAULT '',
                    createdAt INTEGER NOT NULL,
                    orderIndex INTEGER NOT NULL DEFAULT 0,
                    pageIndexJson TEXT NOT NULL DEFAULT '',
                    lastOpenedPageId TEXT,
                    folderId TEXT,
                    todoRepeatType TEXT NOT NULL DEFAULT 'ONCE',
                    todoRepeatDays TEXT NOT NULL DEFAULT '',
                    todoIntervalDays INTEGER NOT NULL DEFAULT 2,
                    todoRepeatAnchorAt INTEGER NOT NULL DEFAULT 0,
                    todoLastResetAt INTEGER NOT NULL DEFAULT 0,
                    todoReminderEnabled INTEGER NOT NULL DEFAULT 0,
                    todoReminderMinutes INTEGER NOT NULL DEFAULT -1,
                    todoReminderAt INTEGER NOT NULL DEFAULT 0,
                    todoAutoSortDone INTEGER NOT NULL DEFAULT 0,
                    updatedAt INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fragments (
                    id TEXT PRIMARY KEY NOT NULL,
                    subjectId TEXT NOT NULL,
                    content TEXT NOT NULL,
                    timestamp INTEGER NOT NULL,
                    isUnmerged INTEGER NOT NULL DEFAULT 0,
                    updatedAt INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS notebook_pages (
                    id TEXT PRIMARY KEY NOT NULL,
                    subjectId TEXT NOT NULL,
                    title TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL DEFAULT '',
                    orderIndex INTEGER NOT NULL DEFAULT 0,
                    createdAt INTEGER NOT NULL,
                    updatedAt INTEGER NOT NULL,
                    indexedAt INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS folders (
                    id TEXT PRIMARY KEY NOT NULL,
                    name TEXT NOT NULL,
                    orderIndex INTEGER NOT NULL DEFAULT 0,
                    createdAt INTEGER NOT NULL,
                    updatedAt INTEGER NOT NULL DEFAULT 0,
                    parentId TEXT
                )
                """.trimIndent()
            )
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS todo_items (
                    id TEXT PRIMARY KEY NOT NULL,
                    subjectId TEXT NOT NULL,
                    content TEXT NOT NULL,
                    isDone INTEGER NOT NULL DEFAULT 0,
                    sortOrder INTEGER NOT NULL DEFAULT 0,
                    createdAt INTEGER NOT NULL,
                    updatedAt INTEGER NOT NULL DEFAULT 0,
                    reminderEnabled INTEGER NOT NULL DEFAULT 0,
                    reminderMinutes INTEGER NOT NULL DEFAULT -1,
                    reminderAt INTEGER NOT NULL DEFAULT 0,
                    completedAt INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_fragments_subject ON fragments(subjectId)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_pages_subject ON notebook_pages(subjectId, orderIndex)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_todo_subject ON todo_items(subjectId, sortOrder)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_subjects_folder ON subjects(folderId, orderIndex)")
            // 模型配置与工作流一样保存整行 JSON，保留其它端新增的未知字段。
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS model_configs (
                    id TEXT PRIMARY KEY,
                    updatedAt INTEGER NOT NULL DEFAULT 0,
                    data TEXT NOT NULL
                )
                """.trimIndent()
            )
            // v5/v6 同步新增的对话与工作流表：桌面端当前没有对应 UI，
            // 但同步落库时保留整行 JSON，保证与 Android 往返不丢字段。
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS home_conversations (
                    id TEXT PRIMARY KEY NOT NULL,
                    updatedAt INTEGER NOT NULL DEFAULT 0,
                    data TEXT NOT NULL
                )
                """.trimIndent()
            )
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS home_messages (
                    id TEXT PRIMARY KEY NOT NULL,
                    conversation_id TEXT NOT NULL DEFAULT '',
                    updatedAt INTEGER NOT NULL DEFAULT 0,
                    data TEXT NOT NULL
                )
                """.trimIndent()
            )
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS agent_workflows (
                    id TEXT PRIMARY KEY NOT NULL,
                    updatedAt INTEGER NOT NULL DEFAULT 0,
                    data TEXT NOT NULL
                )
                """.trimIndent()
            )
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS workflow_nodes (
                    id TEXT PRIMARY KEY NOT NULL,
                    workflowId TEXT NOT NULL DEFAULT '',
                    updatedAt INTEGER NOT NULL DEFAULT 0,
                    data TEXT NOT NULL
                )
                """.trimIndent()
            )
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_messages_conversation ON home_messages(conversation_id)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_nodes_workflow ON workflow_nodes(workflowId)")
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS agent_memories (
                    id TEXT PRIMARY KEY NOT NULL, content TEXT NOT NULL, category TEXT NOT NULL,
                    createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL
                )
            """.trimIndent())
            for (table in listOf("diary", "habits", "impressions", "profile_clues")) {
                val pk = if (table == "habits") "key" else "id"
                st.executeUpdate("CREATE TABLE IF NOT EXISTS $table ($pk TEXT PRIMARY KEY NOT NULL, updatedAt INTEGER NOT NULL, data TEXT NOT NULL)")
            }
            st.executeUpdate("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
            st.executeUpdate("INSERT OR IGNORE INTO meta(key, value) VALUES('schema_version', '1')")
            // M4 云同步：本地删除待传播的墓碑（与 Android 端语义一致，按 tbl+id 唯一）
            st.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS sync_tombstones (
                    tbl TEXT NOT NULL,
                    id TEXT NOT NULL,
                    deletedAt INTEGER NOT NULL,
                    PRIMARY KEY (tbl, id)
                )
                """.trimIndent()
            )
        }
        ensureColumns(c)
    }

    /**
     * 给已存在的库补上新增列。
     *
     * 本文件全靠 `CREATE TABLE IF NOT EXISTS` 建表（不背 Android 的迁移链），代价是老库
     * 不会因为某列被写进建表语句就长出这一列 —— 新增列必须在这里显式补一次。
     * SQLite 没有 `ADD COLUMN IF NOT EXISTS`，先读 table_info 再决定。
     * 历史行统一取默认值 0（= 从未完成），与 Android 端 39→40 一样不回填 updatedAt。
     */
    private fun ensureColumns(c: Connection) {
        c.createStatement().use { st ->
            val todoColumns = mutableSetOf<String>()
            st.executeQuery("PRAGMA table_info(todo_items)").use { rs ->
                while (rs.next()) todoColumns += rs.getString("name")
            }
            if ("completedAt" !in todoColumns) {
                st.executeUpdate("ALTER TABLE todo_items ADD COLUMN completedAt INTEGER NOT NULL DEFAULT 0")
            }
        }
    }
}
