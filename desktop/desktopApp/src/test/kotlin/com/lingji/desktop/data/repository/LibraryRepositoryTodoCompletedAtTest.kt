package com.lingji.desktop.data.repository

import com.lingji.core.model.SubjectType
import com.lingji.core.model.TodoItem
import com.lingji.desktop.data.db.LingjiDesktopDb
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 桌面端的待办完成时间（todo_items.completedAt）。
 *
 * 桌面库没有迁移链，全靠 `CREATE TABLE IF NOT EXISTS`：老库不会因为新列被写进建表语句就长出这一列。
 * 所以这里要同时验三件事——新库建表带列、老库开库时补列且历史行读成 0、补列可重复执行。
 * 补列漏掉的话，`readTodos` 的 SELECT 会直接 `no such column` 报错，桌面端打开待办笔记就崩。
 */
class LibraryRepositoryTodoCompletedAtTest {

    @TempDir
    lateinit var directory: File

    private var db: LingjiDesktopDb? = null

    @AfterEach
    fun tearDown() {
        db?.close()
    }

    private fun open(file: File): LibraryRepository {
        val opened = LingjiDesktopDb(file).also { db = it }
        return LibraryRepository(opened)
    }

    private fun columns(c: Connection, table: String): List<String> =
        c.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info($table)").use { rs ->
                buildList { while (rs.next()) add(rs.getString("name")) }
            }
        }

    /** 升级前那种没有 completedAt 的表，手工建出来当作「已有库」。 */
    private fun legacyFile(name: String): File = File(directory, name).apply {
        DriverManager.getConnection("jdbc:sqlite:${absolutePath}").use { c ->
            c.createStatement().use { st ->
                st.executeUpdate(
                    """
                    CREATE TABLE todo_items (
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
                st.executeUpdate(
                    "INSERT INTO todo_items(id, subjectId, content, isDone, sortOrder, createdAt) " +
                        "VALUES('old-1', 's-legacy', '升级前就勾掉的待办', 1, 0, 1700000000000)"
                )
            }
        }
    }

    @Test
    fun freshDatabaseCreatesTheColumn() {
        val opened = LingjiDesktopDb(File(directory, "fresh.db")).also { db = it }

        val names = opened.read { columns(it, "todo_items") }
        assertTrue("completedAt" in names, "建表语句要带新列：$names")
    }

    @Test
    fun upsertAndLoadRoundTripKeepsTheMoment() = runBlocking {
        val repo = open(File(directory, "roundtrip.db"))
        val subject = repo.createNote(SubjectType.TODO, null, "每日委托")
        val moment = 1_764_940_440_000L

        repo.upsertTodo(subject.id, TodoItem(id = "t1", content = "买牛奶", isDone = true, completedAt = moment))
        repo.upsertTodo(subject.id, TodoItem(id = "t2", content = "买面包", isDone = false))

        val todos = repo.load().subjects.single().todoItems
        assertEquals(moment, todos.first { it.id == "t1" }.completedAt)
        assertEquals(0L, todos.first { it.id == "t2" }.completedAt)

        // 取消勾选：写回 0 就是 0，库里不保留上一次的时刻
        repo.upsertTodo(subject.id, TodoItem(id = "t1", content = "买牛奶", isDone = false, completedAt = 0L))
        val afterUncheck = repo.load().subjects.single().todoItems.first { it.id == "t1" }
        assertEquals(0L, afterUncheck.completedAt)
        assertFalse(afterUncheck.isDone)
    }

    @Test
    fun legacyDatabaseGetsTheColumnWithoutLosingRows() {
        val opened = LingjiDesktopDb(legacyFile("legacy.db")).also { db = it }
        val repo = LibraryRepository(opened)

        val row = opened.read { c ->
            c.prepareStatement("SELECT completedAt, content FROM todo_items WHERE id = 'old-1'").use { ps ->
                ps.executeQuery().use { rs ->
                    assertTrue(rs.next(), "老行还在")
                    rs.getLong("completedAt") to rs.getString("content")
                }
            }
        }
        assertEquals(0L, row.first, "历史行一律「没有完成时刻」，不拿 createdAt/updatedAt 冒充")
        assertEquals("升级前就勾掉的待办", row.second)
    }

    /** 补列之后，走 readTodos 的正常读取路径要能用（新写入的时刻读得回来）。 */
    @Test
    fun legacyDatabaseReadsBackNewlyWrittenMoments() = runBlocking {
        val repo = open(legacyFile("legacy-read.db"))
        val subject = repo.createNote(SubjectType.TODO, null, "升级后新建")

        repo.upsertTodo(subject.id, TodoItem(id = "t1", content = "买牛奶", isDone = true, completedAt = 42L))

        assertEquals(42L, repo.load().subjects.single { it.id == subject.id }.todoItems.single().completedAt)
    }

    /** 补列必须幂等：每次开库都会过一遍，第二次起列已存在不能报错。 */
    @Test
    fun reopeningALegacyDatabaseIsIdempotent() {
        val file = legacyFile("legacy-twice.db")

        repeat(3) { round ->
            val opened = LingjiDesktopDb(file).also { db = it }
            assertEquals(
                1,
                opened.read { c ->
                    c.createStatement().use { st ->
                        st.executeQuery("SELECT COUNT(*) FROM todo_items WHERE completedAt = 0").use { rs ->
                            if (rs.next()) rs.getInt(1) else 0
                        }
                    }
                },
                "第 ${round + 1} 次开库"
            )
            opened.close()
        }
    }
}
