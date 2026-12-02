package com.lingji.desktop.data.db

import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * 桌面端本地库（SQLite，JDBC + 显式 SQL）。
 *
 * 表结构对齐 Android Room 实体（subjects / fragments / notebook_pages / folders /
 * todo_items 及全部列名），方便后续 .ling / 同步互通；新库直接建表，不背 Android 的
 * 36 版迁移链。所有访问串行化在一把锁内，避免多线程写冲突。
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
                    reminderAt INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_fragments_subject ON fragments(subjectId)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_pages_subject ON notebook_pages(subjectId, orderIndex)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_todo_subject ON todo_items(subjectId, sortOrder)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_subjects_folder ON subjects(folderId, orderIndex)")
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
    }
}
