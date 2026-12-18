package com.lingji.desktop.ui

import com.lingji.core.model.*
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.io.LibraryIo
import com.lingji.desktop.data.repository.LibraryRepository
import com.lingji.desktop.data.repository.SettingsRepository
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.*

class AndroidParityTest {
    @TempDir lateinit var dir: File
    private val monday = LocalDate.of(2026, 12, 14).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun workspace(test: suspend (LibraryStore, LingjiDesktopDb) -> Unit) = runBlocking {
        val db = LingjiDesktopDb(File(dir, "library.db"))
        try {
            val store = LibraryStore(LibraryRepository(db), this, db.dbFile.absolutePath)
            check(store.finish())
            test(store, db)
        } finally { db.close() }
    }

    @Test fun lowerCaseAndroidSubjectsAndReminderRoundTrip() = workspace { store, db ->
        store.createNote(SubjectType.TODO)
        check(store.finish())
        store.addTodo("复习单词")
        val id = store.state.value.editor!!.subject.todoItems.single().id
        store.setRepeat(TodoRepeat(TodoRepeatType.CUSTOM, setOf(1, 4, 7)))
        store.setReminder(id, ReminderTime(9 * 60))
        store.setReminder(null, ReminderTime(11 * 60))
        check(store.finish())
        db.write { it.createStatement().use { st -> st.executeUpdate("UPDATE subjects SET type='todo',todoRepeatType='custom'") } }
        val read = store.repo.load().subjects.single()
        assertEquals(SubjectType.TODO, read.type)
        assertEquals(setOf(1, 4, 7), read.todoRepeat.weekDays)
        assertEquals(TodoRepeatType.CUSTOM, read.todoRepeat.type)
        assertEquals("09:00", read.reminderFor(id).label())
        assertEquals("11:00", read.reminderFor(null).label())
        val one = read.withRepeat(TodoRepeat(), monday)
        assertFalse(one.todoReminderEnabled)
        assertFalse(one.todoItems.single().reminderEnabled)
    }

    @Test fun orderAndRemindersSurviveManualSorting() = workspace { store, _ ->
        store.createNote(SubjectType.TODO)
        check(store.finish())
        listOf("读", "写", "听").forEach(store::addTodo)
        val note = store.state.value.editor!!.subject
        val (read, write, listen) = note.todoItems
        if (!note.todoAutoSortDone) store.toggleTodoSort()
        store.toggleTodo(write.id)
        store.setReminder(listen.id, ReminderTime(at = monday + hour))
        store.moveTodo(listen.id, read.id)
        store.moveTodo(listen.id, write.id)
        check(store.finish())
        val result = store.repo.load().subjects.single()
        assertEquals(listOf("听", "读", "写"), result.todoItems.map { it.content })
        assertTrue(result.todoItems.last().isDone)
        assertEquals(monday + hour, result.todoItems.first().reminderAt)
        store.createNote(SubjectType.NOTEBOOK)
        check(store.finish())
        assertEquals("听", store.checkTimers(monday, monday + hour).single().message)
        assertFalse(store.repo.load().subjects.first { it.id == note.id }.todoItems.first().reminderEnabled)
    }

    @Test fun recurringAndResetOnlyOnMatchingDays() {
        val base = Subject(title = "每天练习", type = SubjectType.TODO,
            todoRepeat = TodoRepeat(TodoRepeatType.CUSTOM, setOf(1, 3), anchorAt = monday),
            todoLastResetAt = monday, todoReminderEnabled = true, todoReminderMinutes = 540,
            todoItems = listOf(TodoItem(content = "听写", isDone = true, completedAt = monday + hour,
                reminderEnabled = true, reminderMinutes = 540)))
        val alerts = mutableListOf<TodoAlert>()
        val tuesday = base.advanceReminders(monday + 8 * hour, monday + day + 10 * hour, alerts::add)
        assertTrue(tuesday.todoItems.single().isDone)
        assertTrue(alerts.isEmpty())
        val wed = monday + 2 * day + 9 * hour
        val current = base.advanceReminders(wed - 1, wed, alerts::add)
        assertEquals(2, alerts.size)
        assertFalse(current.todoItems.single().isDone)
        assertEquals(0L, current.todoItems.single().completedAt)
        current.advanceReminders(wed, wed + 10_000, alerts::add)
        assertEquals(2, alerts.size)
        val alreadyDone = base.copy(todoItems = listOf(base.todoItems.single().copy(completedAt = wed - hour)))
        assertTrue(alreadyDone.resetPeriod(wed).todoItems.single().isDone)
    }

    @Test fun reminderParserAndOnceDelivery() = workspace { store, _ ->
        val time = ReminderTime.parse("2026-12-14", "08:00", true, monday)
        assertEquals(monday + hour * 8, time.at)
        assertEquals(1260, ReminderTime.parse("", "21:00", false, monday).minutes)
        assertFails { ReminderTime.parse("2026-02-30", "08:00", true, monday) }
        assertFails { ReminderTime.parse("", "24:61", false, monday) }
        assertFails { ReminderTime.parse("2026-12-14", "01:00", true, monday + hour) }
        store.createNote(SubjectType.TODO)
        check(store.finish())
        store.addTodo("练习口语")
        store.setReminder(null, time)
        check(store.finish())
        assertTrue(store.checkTimers(monday, time.at - 1).isEmpty())
        assertEquals(1, store.checkTimers(time.at - 1, time.at).size)
        assertTrue(store.checkTimers(time.at, time.at + 1).isEmpty())
        check(store.finish())
        assertFalse(store.repo.load().subjects.single().todoReminderEnabled)
    }

    @Test fun indexAndSynonymsSurviveSaveAndCopy() = workspace { store, _ ->
        store.createNote(SubjectType.NOTEBOOK)
        check(store.finish())
        store.updatePageContent("水在零度结冰")
        val page = store.state.value.editor!!.subject.pages!!.single()
        val entry = parsePageIndex(page, """{"summary":"温度对水的作用","keywords":["凝固","相变","凝固"]}""")
        assertEquals(2, entry.keywords.size)
        store.applyPageIndex(page, entry)
        check(store.finish())
        val note = store.repo.load().subjects.single()
        assertEquals(page.id, note.searchPages("相变").single().page.id)
        assertEquals(page.id, findNotes(listOf(note), null, null, "凝固", Ordering.RECENT).single().pageId)
        val file = File(dir, "笔记.ling")
        LibraryIo.writeLing(file, note)
        val copy = LibraryIo.readImport(file, null).subjects.single()
        assertNotEquals(page.id, copy.searchPages("凝固").single().page.id)
        store.updatePageContent("新内容")
        assertFails { store.applyPageIndex(page, entry) }
        check(store.finish())
        assertTrue(store.repo.load().subjects.single().searchPages("凝固").isEmpty())
        assertFails { parsePageIndex(page, "格式错误") }
    }

    @Test fun planIsIndependentFromBodyAndIncludedInExport() = workspace { store, db ->
        store.createNote(SubjectType.FRAGMENT)
        check(store.finish())
        store.updateFragmentNote("正文")
        store.updatePlan("第三天复习")
        check(store.finish())
        db.write { it.createStatement().use { st -> st.executeUpdate("UPDATE subjects SET type='fragment'") } }
        val saved = store.repo.load().subjects.single()
        assertEquals(SubjectType.FRAGMENT, saved.type)
        assertEquals("正文", saved.aggregatedNote)
        assertEquals("第三天复习", saved.studyPlan)
        assertContains(LibraryIo.noteMarkdown(saved), "第三天复习")
    }

    @Test fun imagePlaceholdersAreRestoredEvenWhenModelOmitsOne() {
        val first = "![图](data:image/png;base64,YQ==)"
        val second = "![图](data:image/png;base64,Yg==)"
        val result = restorePictures("$first\n\n$second", "示意[图片2]")
        assertContains(result, first)
        assertContains(result, second)
        assertFalse("[图片2]" in result)
    }

    @Test fun indexAndPlanUseLocalStreamingEndpoint() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val db = LingjiDesktopDb(File(dir, "model.db"))
        val responses = mutableListOf<String>()
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            responses.add(body)
            val answer = if ("keywords" in body) """{"summary":"物态变化","keywords":["凝固"]}""" else "分阶段复习"
            val delta = com.google.gson.Gson().toJson(mapOf("choices" to listOf(mapOf("delta" to mapOf("content" to answer)))))
            val bytes = "data: $delta\n\ndata: [DONE]\n\n".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val ai = AiController(SettingsRepository(db), scope = this)
            ai.applySettings(AISettings(provider = APIProvider.OPENAI, baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                apiKey = "test-key", modelName = "mock-model"))
            val index = ai.generateIndex(NotebookPage(content = "冰"), ai.settings, {}, {})
            assertEquals("物态变化", index.summary)
            assertEquals("分阶段复习", ai.studyPlan("冰", "三天", {}, {}))
            assertContains(responses.last(), "三天")
        } finally { server.stop(0); db.close() }
    }
}
