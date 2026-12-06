package com.lingji.app.domain.tool.todo

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.model.TempTodo
import com.lingji.app.domain.model.TodoItem
import com.lingji.app.domain.model.TodoRepeat
import com.lingji.app.domain.model.TodoRepeatType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Calendar

class TodoToolsTest {

    private val repo = mockk<SubjectRepository>()
    private val tools = TodoTools.create(repo)
    private val toolMap = tools.associateBy { it.name }

    private val todoSubject = Subject(
        id = "s1", title = "每日委托", type = SubjectType.TODO,
        todoItems = listOf(
            TodoItem(id = "t1", content = "买牛奶", isDone = false, sortOrder = 0),
            TodoItem(id = "t2", content = "买面包", isDone = true, sortOrder = 1),
            TodoItem(id = "t3", content = "买面包和牛奶", isDone = false, sortOrder = 2)
        )
    )
    private val dailyTodoSubject = todoSubject.copy(
        todoRepeat = TodoRepeat(type = TodoRepeatType.DAILY)
    )
    private val fragmentSubject = Subject(id = "s2", title = "碎片", type = SubjectType.FRAGMENT)
    private val notebookSubject = Subject(id = "s3", title = "笔记本", type = SubjectType.NOTEBOOK, pages = emptyList())

    private fun params(vararg pairs: Pair<String, Any>) = JsonObject().apply {
        pairs.forEach { (k, v) ->
            when (v) {
                is String -> addProperty(k, v)
                is Number -> addProperty(k, v)
                is Boolean -> addProperty(k, v)
                is List<*> -> add(k, JsonArray().apply {
                    v.filterIsInstance<Number>().forEach { add(it.toInt()) }
                })
            }
        }
    }

    @Test
    fun create_returnsFiveTools() {
        assertEquals(5, tools.size)
        assertTrue(toolMap.containsKey("list_todos"))
        assertTrue(toolMap.containsKey("add_todo"))
        assertTrue(toolMap.containsKey("update_todo"))
        assertTrue(toolMap.containsKey("delete_todo"))
        assertTrue(toolMap.containsKey("set_todo_list_reminder"))
    }

    @Test
    fun list_todos_returnsIndexedItemsAndRepeat() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        val result = toolMap["list_todos"]!!.execute(params("subject_id" to "s1"))
        assertTrue(result.contains("\"index\":0"))
        assertTrue(result.contains("\"id\":\"t1\""))
        assertTrue(result.contains("\"content\":\"买牛奶\""))
        assertTrue(result.contains("\"is_done\":true"))
        // repeat 是整篇待办列表的设置，只出现在顶层一份，不复制到每条 item
        assertTrue(result.contains("\"repeat\""))
        assertTrue(result.contains("\"type\":\"ONCE\""))
        assertTrue(result.contains("\"scope\":\"subject\""))
        assertTrue(result.contains("\"auto_reset\":false"))
        assertTrue(result.contains("\"count\":3"))
    }

    @Test
    fun list_todos_showsReminderFields() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns dailyTodoSubject.copy(
            todoItems = listOf(
                TodoItem(
                    id = "t1", content = "吃药", sortOrder = 0,
                    reminderEnabled = true, reminderMinutes = 480
                ),
                TodoItem(id = "t2", content = "没提醒", sortOrder = 1)
            )
        )
        val result = toolMap["list_todos"]!!.execute(params("subject_id" to "s1"))
        assertTrue(result, result.contains("\"reminder_time\":\"08:00\""))
        // 未设提醒的条目不输出提醒字段
        val t2Part = result.substringAfter("\"id\":\"t2\"")
        assertTrue(t2Part, !t2Part.contains("reminder_"))
    }

    @Test
    fun list_todos_dailyWithStaleChecks_reportsResetPending() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject.copy(
            todoRepeat = TodoRepeat(type = TodoRepeatType.DAILY, anchorAt = System.currentTimeMillis()),
            todoLastResetAt = 0
        )
        val result = toolMap["list_todos"]!!.execute(params("subject_id" to "s1"))
        assertTrue(result.contains("\"type\":\"DAILY\""))
        assertTrue(result.contains("\"label\":\"每日委托\""))
        assertTrue(result.contains("\"auto_reset\":true"))
        assertTrue(result.contains("\"current_period_start\""))
        // t2 已完成且 lastResetAt=0，早于今天 0 点 → 上一周期遗留的勾选尚未清空
        assertTrue(result, result.contains("\"reset_pending\":true"))
    }

    /** 六档重复都要有可判别的输出：auto_reset、week_days、interval_days 只在对应档位出现。 */
    @Test
    fun list_todos_reportsAllSixRepeatTiers() = runTest {
        val cases = listOf(
            TodoRepeat(type = TodoRepeatType.ONCE) to "\"auto_reset\":false",
            TodoRepeat(type = TodoRepeatType.DAILY) to "\"label\":\"每日委托\"",
            TodoRepeat(type = TodoRepeatType.WEEKDAYS) to "\"label\":\"仅工作日重复\"",
            TodoRepeat(type = TodoRepeatType.WEEKENDS) to "\"label\":\"仅休息日重复\"",
            TodoRepeat(type = TodoRepeatType.INTERVAL, intervalDays = 4) to "\"interval_days\":4",
            TodoRepeat(type = TodoRepeatType.CUSTOM, weekDays = setOf(1, 3)) to "\"week_days\":[1,3]"
        )
        for ((repeat, expected) in cases) {
            coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject.copy(
                todoRepeat = repeat,
                todoLastResetAt = 0
            )
            val result = toolMap["list_todos"]!!.execute(params("subject_id" to "s1"))
            assertTrue("${repeat.type} 的输出缺少 $expected：$result", result.contains(expected))
            assertTrue("${repeat.type} 必须标明作用域：$result", result.contains("\"scope\":\"subject\""))
        }
    }

    @Test
    fun list_todos_rejectsNonTodoWithStructuredError() = runTest {
        coEvery { repo.getSubjectByIdOnce("s2") } returns fragmentSubject
        val result = toolMap["list_todos"]!!.execute(params("subject_id" to "s2"))
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("\"code\":\"UNSUPPORTED_FOR_SUBJECT_TYPE\""))
        assertTrue(result.contains("\"subject_type\":\"FRAGMENT\""))
        assertTrue(result.contains("add_fragment"))
    }

    @Test
    fun add_todo_callsRepoAndReturnsNewId() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        coEvery {
            repo.addTodoItem("s1", "交作业", false, -1, 0)
        } returns TodoItem(id = "t4", content = "交作业", sortOrder = 3)
        val result = toolMap["add_todo"]!!.execute(params("subject_id" to "s1", "content" to "交作业"))
        assertTrue(result.contains("\"id\":\"t4\""))
        assertTrue(result.contains("\"index\":3"))
        assertTrue(result.contains("\"is_done\":false"))
        coVerify(exactly = 1) { repo.addTodoItem("s1", "交作业", false, -1, 0) }
        coVerify(exactly = 0) { repo.setTodoItemDone(any(), any()) }
    }

    @Test
    fun add_todo_withDoneTrue_checksIt() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        coEvery {
            repo.addTodoItem("s1", "已完成项", false, -1, 0)
        } returns TodoItem(id = "t5", content = "已完成项", sortOrder = 3)
        coEvery { repo.setTodoItemDone("t5", true) } returns Unit
        val result = toolMap["add_todo"]!!.execute(params("subject_id" to "s1", "content" to "已完成项", "done" to true))
        assertTrue(result.contains("\"is_done\":true"))
        coVerify(exactly = 1) { repo.setTodoItemDone("t5", true) }
    }

    @Test
    fun add_todo_toNotebook_isRejectedAndNothingWritten() = runTest {
        coEvery { repo.getSubjectByIdOnce("s3") } returns notebookSubject
        val result = toolMap["add_todo"]!!.execute(params("subject_id" to "s3", "content" to "不该写入"))
        assertTrue(result.contains("\"code\":\"UNSUPPORTED_FOR_SUBJECT_TYPE\""))
        coVerify(exactly = 0) { repo.addTodoItem(any(), any(), any(), any(), any()) }
    }

    @Test
    fun update_todo_byIndex_changesContentAndDone() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        coEvery { repo.updateTodoItem("t1", "买酸奶", false, -1, 0) } returns Unit
        coEvery { repo.setTodoItemDone("t1", true) } returns Unit
        val result = toolMap["update_todo"]!!.execute(
            params("subject_id" to "s1", "todo_index" to 0, "content" to "买酸奶", "done" to true)
        )
        assertTrue(result.contains("\"success\":true"))
        assertTrue(result.contains("\"index\":0"))
        coVerify(exactly = 1) { repo.updateTodoItem("t1", "买酸奶", false, -1, 0) }
        coVerify(exactly = 1) { repo.setTodoItemDone("t1", true) }
    }

    @Test
    fun update_todo_byText_ambiguousReturnsCandidates() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        val result = toolMap["update_todo"]!!.execute(
            params("subject_id" to "s1", "todo_text" to "买", "done" to true)
        )
        assertTrue(result.contains("\"code\":\"AMBIGUOUS_MATCH\""))
        assertTrue(result.contains("\"candidates\""))
        coVerify(exactly = 0) { repo.setTodoItemDone(any(), any()) }
    }

    @Test
    fun update_todo_exactTextMatch_winsOverContains() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        coEvery { repo.setTodoItemDone("t2", false) } returns Unit
        val result = toolMap["update_todo"]!!.execute(
            params("subject_id" to "s1", "todo_text" to "买面包", "done" to false, "todo_id" to "t2")
        )
        assertTrue(result.contains("\"success\":true"))
        coVerify(exactly = 1) { repo.setTodoItemDone("t2", false) }
    }

    @Test
    fun update_todo_rejectsForeignTodoId() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        val result = toolMap["update_todo"]!!.execute(
            params("subject_id" to "s1", "todo_id" to "foreign-id", "done" to true)
        )
        assertTrue(result.contains("\"code\":\"OBJECT_NOT_FOUND\""))
        coVerify(exactly = 0) { repo.setTodoItemDone(any(), any()) }
    }

    @Test
    fun update_todo_withoutAnyField_isRejected() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        val result = toolMap["update_todo"]!!.execute(params("subject_id" to "s1"))
        assertTrue(result.startsWith("Error:"))
        assertTrue(result.contains("\"code\":\"MISSING_PARAMETER\""))
        coVerify(exactly = 0) { repo.setTodoItemDone(any(), any()) }
    }

    @Test
    fun update_todo_clearReminder_callsRepo() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns dailyTodoSubject.copy(
            todoItems = listOf(
                TodoItem(
                    id = "t1", content = "吃药", sortOrder = 0,
                    reminderEnabled = true, reminderMinutes = 480
                )
            )
        )
        coEvery { repo.updateTodoItem("t1", "吃药", false, -1, 0) } returns Unit
        val result = toolMap["update_todo"]!!.execute(
            params("subject_id" to "s1", "todo_index" to 0, "clear_reminder" to true)
        )
        assertTrue(result.contains("\"reminder\":\"none\""))
        coVerify(exactly = 1) { repo.updateTodoItem("t1", "吃药", false, -1, 0) }
    }

    @Test
    fun delete_todo_byId_callsRepo() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        coEvery { repo.deleteTodoItem("t1") } returns Unit
        val result = toolMap["delete_todo"]!!.execute(params("subject_id" to "s1", "todo_id" to "t1"))
        assertTrue(result.contains("\"success\":true"))
        assertTrue(result.contains("\"deleted_content\":\"买牛奶\""))
        coVerify(exactly = 1) { repo.deleteTodoItem("t1") }
    }

    @Test
    fun delete_todo_byText_callsRepo() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        coEvery { repo.deleteTodoItem("t1") } returns Unit
        val result = toolMap["delete_todo"]!!.execute(params("subject_id" to "s1", "todo_text" to "买牛奶"))
        assertTrue(result.contains("\"success\":true"))
        coVerify(exactly = 1) { repo.deleteTodoItem("t1") }
    }

    @Test
    fun add_todo_withReminderOnDailyList_setsMinutes() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns dailyTodoSubject
        coEvery {
            repo.addTodoItem("s1", "吃药", true, 480, 0)
        } returns TodoItem(id = "t6", content = "吃药", reminderEnabled = true, reminderMinutes = 480)
        val result = toolMap["add_todo"]!!.execute(
            params("subject_id" to "s1", "content" to "吃药", "reminder_time" to "08:00")
        )
        assertTrue(result.contains("\"reminder\":\"08:00\""))
        coVerify(exactly = 1) { repo.addTodoItem("s1", "吃药", true, 480, 0) }
    }

    @Test
    fun add_todo_oneShotWithoutDate_returnsInvalid() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        val result = toolMap["add_todo"]!!.execute(
            params("subject_id" to "s1", "content" to "x", "reminder_time" to "08:00")
        )
        assertTrue(result.contains("\"code\":\"INVALID_PARAMETER\""))
        coVerify(exactly = 0) { repo.addTodoItem(any(), any(), any(), any(), any()) }
    }

    @Test
    fun set_list_reminder_onDailyList_callsRepo() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns dailyTodoSubject
        coEvery { repo.updateTodoReminder("s1", true, 1260, 0) } returns Unit
        val result = toolMap["set_todo_list_reminder"]!!.execute(
            params("subject_id" to "s1", "reminder_time" to "21:00")
        )
        assertTrue(result.contains("\"reminder\":\"21:00\""))
        coVerify(exactly = 1) { repo.updateTodoReminder("s1", true, 1260, 0) }
    }

    // ─────────────── 聚合页临时代办：Agent 侧的读写 ───────────────

    /**
     * 临时代办的载体笔记在数据层就是一篇普通待办笔记（只是 id 固定、笔记列表里不展示），
     * 所以 agent 用同一套待办工具必须能正常读、写、删。隐藏只发生在展示层。
     */
    private val tempTodoCarrier = Subject(
        id = TempTodo.SUBJECT_ID, title = TempTodo.TITLE, type = SubjectType.TODO,
        todoItems = listOf(TodoItem(id = "x1", content = "拿快递", sortOrder = 0)),
        todoRepeat = TodoRepeat(type = TodoRepeatType.ONCE)
    )

    @Test
    fun temp_todo_carrier_readsLikeNormalTodoList() = runTest {
        coEvery { repo.getSubjectByIdOnce(TempTodo.SUBJECT_ID) } returns tempTodoCarrier
        val result = toolMap["list_todos"]!!.execute(params("subject_id" to TempTodo.SUBJECT_ID))
        assertTrue(result, result.contains("\"id\":\"x1\""))
        assertTrue(result, result.contains("\"content\":\"拿快递\""))
        assertTrue(result, result.contains("\"count\":1"))
    }

    @Test
    fun temp_todo_carrier_acceptsAddUpdateDelete() = runTest {
        coEvery { repo.getSubjectByIdOnce(TempTodo.SUBJECT_ID) } returns tempTodoCarrier
        coEvery {
            repo.addTodoItem(TempTodo.SUBJECT_ID, "交水电费", true, -1, any())
        } returns TodoItem(id = "x2", content = "交水电费", reminderEnabled = true)
        coEvery { repo.updateTodoItem("x1", "拿快递（下午）", false, -1, 0) } returns Unit
        coEvery { repo.deleteTodoItem("x1") } returns Unit

        // 载体笔记默认是一次性清单，所以提醒沿用「日期 + 时刻」的既有口径，不新增参数
        val tomorrow = LocalDate.now().plusDays(1).format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
        val added = toolMap["add_todo"]!!.execute(
            params(
                "subject_id" to TempTodo.SUBJECT_ID,
                "content" to "交水电费",
                "reminder_date" to tomorrow,
                "reminder_time" to "17:00"
            )
        )
        assertTrue(added, added.contains("\"id\":\"x2\""))
        assertTrue(added, added.contains("\"reminder\":\"$tomorrow 17:00\""))
        coVerify(exactly = 1) { repo.addTodoItem(TempTodo.SUBJECT_ID, "交水电费", true, -1, withArg { assertTrue(it > System.currentTimeMillis()) }) }

        val updated = toolMap["update_todo"]!!.execute(
            params("subject_id" to TempTodo.SUBJECT_ID, "todo_index" to 0, "content" to "拿快递（下午）")
        )
        assertTrue(updated, updated.contains("\"success\":true"))
        coVerify(exactly = 1) { repo.updateTodoItem("x1", "拿快递（下午）", false, -1, 0) }

        val deleted = toolMap["delete_todo"]!!.execute(
            params("subject_id" to TempTodo.SUBJECT_ID, "todo_id" to "x1")
        )
        assertTrue(deleted, deleted.contains("\"success\":true"))
        coVerify(exactly = 1) { repo.deleteTodoItem("x1") }
    }

    // ── 完成时间 ──

    /** 有完成时刻才输出 completed_at；格式与 reminder_at 同源（本地时区 yyyy-MM-dd HH:mm）。 */
    @Test
    fun list_todos_returnsCompletedAtForCheckedTodo() = runTest {
        val moment = Calendar.getInstance().apply {
            clear()
            set(2026, Calendar.DECEMBER, 6, 21, 14, 0)
        }.timeInMillis
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject.copy(
            todoItems = listOf(TodoItem(id = "t1", content = "买牛奶", isDone = true, completedAt = moment))
        )

        val result = toolMap["list_todos"]!!.execute(params("subject_id" to "s1"))

        assertTrue(result, result.contains("\"completed_at\":\"2026-12-06 21:14\""))
    }

    /** 升级前勾上的老条目（isDone=true、completedAt=0）不输出这个键，免得模型把 0 当成时刻。 */
    @Test
    fun list_todos_omitsCompletedAtWithoutAMoment() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject

        val result = toolMap["list_todos"]!!.execute(params("subject_id" to "s1"))

        assertTrue("fixture 里 t2 是已完成项", result.contains("\"is_done\":true"))
        assertFalse("没有完成时刻就不该出现这个字段", result.contains("completed_at"))
    }

    /** 勾选/取消都只有 repository 一层知道时刻，工具层不自己写、也不旁路。 */
    @Test
    fun update_todo_routesEveryCheckThroughTheRepository() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns todoSubject
        coEvery { repo.setTodoItemDone(any(), any()) } returns Unit

        toolMap["update_todo"]!!.execute(params("subject_id" to "s1", "todo_id" to "t1", "done" to true))
        toolMap["update_todo"]!!.execute(params("subject_id" to "s1", "todo_id" to "t2", "done" to false))

        coVerify(exactly = 1) { repo.setTodoItemDone("t1", true) }
        coVerify(exactly = 1) { repo.setTodoItemDone("t2", false) }
    }

    /** 工具说明要告诉模型「没有这个字段意味着什么」，否则它会拿 is_done 反推时间。 */
    @Test
    fun list_todos_descriptionMentionsCompletedAt() {
        val description = toolMap["list_todos"]!!.description

        assertTrue(description, description.contains("completed_at"))
        assertTrue(description, description.contains("别据此推断完成时间"))
    }
}
