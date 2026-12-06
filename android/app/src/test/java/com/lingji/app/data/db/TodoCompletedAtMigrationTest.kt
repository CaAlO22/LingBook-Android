package com.lingji.app.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 39→40 迁移（todo_items.completedAt）的 DDL 回归。
 *
 * JVM 单测里跑不了真 SQLite，所以这里锁的是「迁移到底发出了哪条语句」：
 * 语句本身决定了老用户升级后会发生什么——列名写错、漏 NOT NULL、漏 DEFAULT，
 * 后果是打开库就崩或历史行读成 null。真机上的执行结果仍需一次安装验证。
 */
class TodoCompletedAtMigrationTest {

    /** 把 migrate() 发出来的 SQL 逐条收下来，顺序即执行顺序。 */
    private fun executedSql(migration: Migration): List<String> {
        val statements = mutableListOf<String>()
        val db = mockk<SupportSQLiteDatabase>()
        every { db.execSQL(capture(statements)) } answers { }
        migration.migrate(db)
        return statements
    }

    @Test
    fun migration_isThe39To40Step() {
        val migration = LingjiDatabase.MIGRATION_39_40
        assertEquals(39, migration.startVersion)
        assertEquals(40, migration.endVersion)
    }

    @Test
    fun migration_onlyAddsTheTodoColumnAndDefaultsHistoricalRowsToZero() {
        assertEquals(
            "这一步只加一列，不多做事",
            listOf("ALTER TABLE todo_items ADD COLUMN completedAt INTEGER NOT NULL DEFAULT 0"),
            executedSql(LingjiDatabase.MIGRATION_39_40)
        )
    }

    /**
     * 默认 0 = 迁移前的老待办一律「没有完成时刻」，dream 于是不会渲染时间。
     * 刻意不把 updatedAt 回填进去：那是编辑时间，不是完成时间，回填等于给用户编历史。
     */
    @Test
    fun migration_doesNotBackfillFromUpdatedAt() {
        val sql = executedSql(LingjiDatabase.MIGRATION_39_40).single()

        assertFalse("回填旧值会出现在 SQL 里，实际：$sql", sql.contains("updatedAt"))
        assertFalse(sql.contains("UPDATE "))
        assertTrue("必须 NOT NULL DEFAULT 0，否则历史行读出来是 null", sql.contains("NOT NULL DEFAULT 0"))
    }
}
