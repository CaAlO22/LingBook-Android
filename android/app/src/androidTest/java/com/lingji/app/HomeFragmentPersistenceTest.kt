package com.lingji.app

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lingji.app.data.db.LingjiDatabase
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.domain.model.HomeFragmentPlan
import com.lingji.app.domain.model.Subject
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** 每个用例独立的文件库，关闭重开后核对实际提交结果。 */
@RunWith(AndroidJUnit4::class)
class HomeFragmentPersistenceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val phase = args.getString("restartPhase")
    private val runId = args.getString("restartId")?.let(UUID::fromString) ?: UUID.randomUUID()
    private val name = "test-home-$runId.db"
    private lateinit var db: LingjiDatabase
    private val dao get() = db.homeFragmentDao()

    @Before fun open() {
        db = Room.databaseBuilder(context, LingjiDatabase::class.java, name).build()
    }

    private fun reopen() {
        db.close()
        open()
    }

    @After fun close() {
        db.close()
        if (phase != "write") context.deleteDatabase(name)
    }

    @Test fun conversationDeletionAndListRefreshDoNotChangeIdentity() = runBlocking {
        val a = dao.append("A", 101)
        val b = dao.append("B", 102)
        val before = dao.observe().first()
        val chat = db.homeChatDao()
        listOf("one", "two").forEach {
            chat.insertConversation(HomeConversationEntity(it, it, 1, 1))
            chat.deleteConversation(it)
        }
        reopen()
        assertEquals(before, dao.observe().first())
        val c = dao.append("C", 103)
        assertEquals(1, dao.edit(b, "B", "A"))
        reopen()
        val rows = dao.observe().first()
        assertEquals(listOf(a, b, c), rows.map { it.id })
        assertEquals(listOf("A", "A", "C"), rows.map { it.content })
        assertEquals(listOf(101L, 102L, 103L), rows.map { it.timestamp })
        assertEquals(1, dao.remove(a, "A", 101))
        assertEquals(1, dao.edit(b, "A", "B2"))
        assertEquals(0, dao.edit(b, "A", "过期编辑"))
        assertEquals(listOf("B2", "C"), dao.observe().first().map { it.content })
    }

    @Test fun failedInsertAndInterruptedArchiveLeaveOriginalsIntact() = runBlocking {
        dao.append("A", 1)
        val original = dao.observe().first()
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail_add BEFORE INSERT ON home_fragments BEGIN SELECT RAISE(ABORT, 'test'); END")
        assertTrue(runCatching { dao.append("B", 2) }.isFailure)
        assertEquals(original, dao.observe().first())
        sql.execSQL("DROP TRIGGER fail_add")
        dao.append("B", 2)
        val rows = dao.observe().first()
        val plan = HomeFragmentPlan(rows, emptyList()).parse("""["甲","乙"]""")
        sql.execSQL("CREATE TRIGGER fail_remove BEFORE DELETE ON home_fragments WHEN OLD.content='B' BEGIN SELECT RAISE(ABORT,'test'); END")
        assertTrue(dao.archive(plan.first()))
        assertTrue(runCatching { dao.archive(plan.last()) }.isFailure)
        reopen()
        assertEquals(rows.takeLast(1), dao.observe().first())
        assertEquals(listOf("甲"), db.subjectDao().getAllOnce().map { it.title })
        assertEquals(listOf("A"), db.fragmentDao().getAllOnce().map { it.content })
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_remove")
        assertFalse(dao.archive(plan.first()))
        assertTrue(dao.archive(plan.last()))
        assertEquals(2, db.fragmentDao().getAllOnce().size)
    }

    @Test fun partialArchivePreservesEditsLaterRowsAndOriginalTimes() = runBlocking {
        dao.append("A", 111)
        val b = dao.append("B", 222)
        val plan = HomeFragmentPlan(dao.observe().first(), emptyList()).parse("""["主题","主题"]""")
        dao.append("C", 333)
        dao.edit(b, "B", "B2")
        assertTrue(dao.archive(plan[0]))
        assertFalse(dao.archive(plan[1]))
        reopen()
        assertFalse(dao.archive(plan[0]))
        val archived = db.fragmentDao().getAllOnce().single()
        assertEquals("A", archived.content)
        assertEquals(111L, archived.timestamp)
        assertTrue(archived.isUnmerged)
        val note = db.subjectDao().getAllOnce().single()
        assertEquals(note.id, archived.subjectId)
        assertEquals("主题", note.title)
        val remaining = dao.observe().first()
        assertEquals(listOf("B2", "C"), remaining.map { it.content })
        val next = HomeFragmentPlan(remaining, listOf(Subject(id = note.id, title = note.title))).parse("[1,1]")
        assertTrue(dao.archive(next[0]))
        db.subjectDao().rename(note.id, "改名", 444)
        assertFalse(dao.archive(next[1]))
        assertEquals("C", dao.observe().first().single().content)
    }

    /** 默认重开库。也可分两次 am instrument 传同一 restartId (UUID) 和 restartPhase=write/read。 */
    @Test fun restartKeepsOrderTimesAndExactlyOneArchive() = runBlocking {
        if (phase != "read") {
            val ids = coroutineScope {
                listOf("A", "B", "C").mapIndexed { index, text ->
                    async { dao.append(text, 100L + index) }
                }.awaitAll()
            }
            assertEquals(1, dao.edit(ids[1], "B", "B2"))
            val chat = db.homeChatDao()
            chat.insertConversation(HomeConversationEntity("test", "test", 1, 1))
            chat.deleteConversation("test")
            dao.append("归档原文", 99)
            val source = dao.observe().first().last()
            val item = HomeFragmentPlan(listOf(source), emptyList()).parse("""["归档目标"]""").single()
            assertTrue(dao.archive(item))
            assertFalse(dao.archive(item))
            if (phase == "write") return@runBlocking
            reopen()
        }
        val rows = dao.observe().first()
        assertEquals(listOf("A", "B2", "C"), rows.map { it.content })
        assertEquals(listOf(100L, 101L, 102L), rows.map { it.timestamp })
        val note = db.subjectDao().getAllOnce().single()
        assertEquals("归档目标", note.title)
        val archived = db.fragmentDao().getAllOnce().single()
        assertEquals(note.id, archived.subjectId)
        assertEquals("归档原文", archived.content)
        assertEquals(99L, archived.timestamp)
    }
}
