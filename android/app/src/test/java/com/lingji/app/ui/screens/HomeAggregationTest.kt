package com.lingji.app.ui.screens

import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.model.TempTodo
import com.lingji.app.domain.model.TodoItem
import com.lingji.app.domain.model.TodoRepeat
import com.lingji.app.domain.model.TodoRepeatType
import com.lingji.app.data.db.entities.HomeFragmentEntity
import com.lingji.app.util.TimeFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class HomeAggregationTest {

    private val now = 1_700_000_000_000L
    private val dayMs = 24L * 60 * 60 * 1000

    private fun todoSubject(
        id: String,
        title: String,
        items: List<TodoItem>,
        repeat: TodoRepeat = TodoRepeat(),
        lastResetAt: Long = now
    ) = Subject(
        id = id, title = title, type = SubjectType.TODO,
        todoItems = items, todoRepeat = repeat, todoLastResetAt = lastResetAt
    )

    @Test
    fun mergesUndoneTodosAcrossLists_inputOrderWhenNoReminders() {
        val subjects = listOf(
            todoSubject("s1", "每日委托", listOf(
                TodoItem(id = "a", content = "旧任务", createdAt = now - 3000),
                TodoItem(id = "b", content = "已完成", isDone = true, createdAt = now)
            )),
            todoSubject("s2", "购物清单", listOf(
                TodoItem(id = "c", content = "新任务", createdAt = now - 1000)
            )),
            Subject(id = "s3", title = "碎片笔记", type = SubjectType.FRAGMENT, fragments = emptyList())
        )
        val result = buildAggregationTodos(subjects, now)
        // 都没有提醒：按录入时间升序
        assertEquals(listOf("a", "c"), result.map { it.item.id })
        assertEquals("每日委托", result[0].subjectTitle)
        assertEquals("s1", result[0].subjectId)
    }

    @Test
    fun todos_sortedByReminderTime_nearestFirst_noReminderLast() {
        val nowMinutes = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
            .toLocalTime().let { it.hour * 60 + it.minute }
        val soon = (nowMinutes + 60) % 1440
        val later = (nowMinutes + 120) % 1440
        val subject = todoSubject(
            "s1", "每日委托",
            items = listOf(
                TodoItem(
                    id = "later", content = "晚点", createdAt = now - 1000,
                    reminderEnabled = true, reminderMinutes = later
                ),
                TodoItem(
                    id = "none", content = "没提醒", createdAt = now - 5000
                ),
                TodoItem(
                    id = "soon", content = "最近的", createdAt = now - 2000,
                    reminderEnabled = true, reminderMinutes = soon
                )
            ),
            repeat = TodoRepeat(type = TodoRepeatType.DAILY),
            lastResetAt = now
        )
        val result = buildAggregationTodos(listOf(subject), now)
        assertEquals(listOf("soon", "later", "none"), result.map { it.item.id })
    }

    @Test
    fun todos_sameReminderTime_tieBrokenByInputTime() {
        val nowMinutes = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
            .toLocalTime().let { it.hour * 60 + it.minute }
        val same = (nowMinutes + 60) % 1440
        val subject = todoSubject(
            "s1", "每日委托",
            items = listOf(
                TodoItem(
                    id = "newer", content = "后录入", createdAt = now - 1000,
                    reminderEnabled = true, reminderMinutes = same
                ),
                TodoItem(
                    id = "older", content = "先录入", createdAt = now - 4000,
                    reminderEnabled = true, reminderMinutes = same
                )
            ),
            repeat = TodoRepeat(type = TodoRepeatType.DAILY),
            lastResetAt = now
        )
        val result = buildAggregationTodos(listOf(subject), now)
        assertEquals(listOf("older", "newer"), result.map { it.item.id })
    }

    @Test
    fun onceTodos_sortedByAbsoluteReminderAt() {
        val subject = todoSubject(
            "s1", "一次性清单",
            items = listOf(
                TodoItem(
                    id = "hour2", content = "两小时后", createdAt = now - 3000,
                    reminderEnabled = true, reminderAt = now + 2 * 60 * 60 * 1000
                ),
                TodoItem(
                    id = "hour1", content = "一小时后", createdAt = now - 2000,
                    reminderEnabled = true, reminderAt = now + 60 * 60 * 1000
                ),
                TodoItem(id = "none", content = "没提醒", createdAt = now - 5000)
            ),
            repeat = TodoRepeat(type = TodoRepeatType.ONCE),
            lastResetAt = 0
        )
        val result = buildAggregationTodos(listOf(subject), now)
        assertEquals(listOf("hour1", "hour2", "none"), result.map { it.item.id })
    }

    @Test
    fun repeatPeriodExpired_treatsDoneAsUndone() {
        val subject = todoSubject(
            "s1", "每日委托",
            items = listOf(TodoItem(id = "a", content = "昨日已勾选", isDone = true, createdAt = now - dayMs)),
            repeat = TodoRepeat(type = TodoRepeatType.DAILY),
            lastResetAt = now - 2 * dayMs
        )
        val result = buildAggregationTodos(listOf(subject), now)
        assertEquals(listOf("a"), result.map { it.item.id })
    }

    @Test
    fun repeatAlreadyReset_keepsDoneExcluded() {
        val subject = todoSubject(
            "s1", "每日委托",
            items = listOf(TodoItem(id = "a", content = "本周期已勾选", isDone = true, createdAt = now - 1000)),
            repeat = TodoRepeat(type = TodoRepeatType.DAILY),
            lastResetAt = now
        )
        assertEquals(emptyList<AggregationTodo>(), buildAggregationTodos(listOf(subject), now))
    }

    @Test
    fun onceRepeat_doneAlwaysExcluded() {
        val subject = todoSubject(
            "s1", "一次性清单",
            items = listOf(TodoItem(id = "a", content = "已完成", isDone = true, createdAt = now)),
            repeat = TodoRepeat(type = TodoRepeatType.ONCE),
            lastResetAt = 0
        )
        assertEquals(emptyList<AggregationTodo>(), buildAggregationTodos(listOf(subject), now))
    }

    @Test
    fun fragments_sortedNewestFirst_nullTimestampLast() {
        val fragments = listOf(
            HomeFragmentEntity(id = 1, position = 0, content = "无时间戳", timestamp = null),
            HomeFragmentEntity(id = 2, position = 1, content = "较早", timestamp = now - 5000),
            HomeFragmentEntity(id = 3, position = 2, content = "最新", timestamp = now)
        )
        val result = sortFragmentsNewestFirst(fragments)
        assertEquals(listOf("最新", "较早", "无时间戳"), result.map { it.content })
    }

    // ─────────────── 聚合页临时代办 ───────────────

    private fun tempSubject(items: List<TodoItem>) = todoSubject(
        TempTodo.SUBJECT_ID, TempTodo.TITLE, items, repeat = TodoRepeat(type = TodoRepeatType.ONCE)
    )

    @Test
    fun tempTodoCarrier_excludedFromUndoneTodoSection_andShownInTempSectionOnly() {
        val subjects = listOf(
            todoSubject("s1", "购物清单", listOf(
                TodoItem(id = "normal", content = "买米", createdAt = now - 1000)
            )),
            tempSubject(listOf(
                TodoItem(id = "temp", content = "拿快递", createdAt = now)
            ))
        )
        // 同一条待办不会在两个分区各出现一次
        assertEquals(listOf("normal"), buildAggregationTodos(subjects, now).map { it.item.id })
        assertEquals(listOf("temp"), buildTempTodos(subjects, now).map { it.item.id })
    }

    @Test
    fun tempTodos_undoneFirstByReminder_doneKeptAtBottom() {
        val subjects = listOf(tempSubject(listOf(
            TodoItem(id = "done", content = "已勾掉", isDone = true, createdAt = now,
                completedAt = localMoment(0, 12), updatedAt = localMoment(0, 12),
                reminderEnabled = true, reminderAt = now + 60 * 1000),
            TodoItem(id = "late", content = "稍后", createdAt = now - 2000,
                reminderEnabled = true, reminderAt = now + 2 * 60 * 60 * 1000),
            TodoItem(id = "soon", content = "马上", createdAt = now - 3000,
                reminderEnabled = true, reminderAt = now + 30 * 60 * 1000),
            TodoItem(id = "plain", content = "没提醒", createdAt = now - 1000)
        )))
        val result = buildTempTodos(subjects, now)
        // 当天完成的条目不删除（载体笔记不进笔记列表，勾完就再也找不回来），只沉到分区末尾
        assertEquals(listOf("soon", "late", "plain", "done"), result.map { it.item.id })
    }

    @Test
    fun tempTodos_emptyWhenCarrierNoteNotCreatedYet() {
        val subjects = listOf(todoSubject("s1", "购物清单", listOf(
            TodoItem(id = "normal", content = "买米", createdAt = now)
        )))
        assertEquals(emptyList<AggregationTodo>(), buildTempTodos(subjects, now))
        // 笔记还不存在时按一次性处理：提醒录入需要选日期 + 时刻
        assertEquals(TodoRepeatType.ONCE, tempTodoRepeat(subjects).type)
    }

    @Test
    fun tempTodoRepeat_followsCarrierNoteSetting() {
        val subjects = listOf(tempSubject(emptyList()).copy(
            todoRepeat = TodoRepeat(type = TodoRepeatType.DAILY)
        ))
        assertEquals(TodoRepeatType.DAILY, tempTodoRepeat(subjects).type)
    }

    // ─────────────── 临时代办：跨 0 点隐藏 ───────────────

    /** 本地时区里「now 所在那天」的第 hour:minute 时刻，跨天用例全部按本地日界取时间。 */
    private fun localMoment(dayOffset: Long, hour: Int, minute: Int = 0): Long =
        Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate()
            .plusDays(dayOffset).atTime(hour, minute)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test
    fun tempTodos_doneTodayStays_doneYesterdayHides() {
        val subjects = listOf(tempSubject(listOf(
            TodoItem(id = "today", content = "今天勾的", isDone = true, createdAt = localMoment(0, 9),
                completedAt = localMoment(0, 9), updatedAt = localMoment(0, 9)),
            TodoItem(id = "yesterday", content = "昨天勾的", isDone = true, createdAt = localMoment(-1, 9),
                completedAt = localMoment(-1, 9), updatedAt = localMoment(-1, 9)),
            TodoItem(id = "open", content = "没勾的", createdAt = localMoment(-3, 9))
        )))

        val visible = buildTempTodos(subjects, now).map { it.item.id }
        // 只隐藏「昨天的已勾选」：未完成的再老也留着，隐藏也不等于删除（库里条目不变）
        assertEquals(listOf("open", "today"), visible)
        assertEquals(3, subjects.single().todoItems.size)
    }

    /** 0 点边界：23:59 勾掉的条目当天 23:59 还在，跨过 00:00 立刻收起。 */
    @Test
    fun tempTodos_hidesExactlyAtMidnightNotBefore() {
        val subjects = listOf(tempSubject(listOf(
            TodoItem(id = "late", content = "深夜勾掉", isDone = true, createdAt = localMoment(0, 23, 59),
                completedAt = localMoment(0, 23, 59), updatedAt = localMoment(0, 23, 59))
        )))

        assertEquals(
            "23:59 仍在完成当天，应当显示",
            listOf("late"),
            buildTempTodos(subjects, localMoment(0, 23, 59)).map { it.item.id }
        )
        assertEquals(
            "00:00 已是新的一天，应当隐藏",
            emptyList<AggregationTodo>(),
            buildTempTodos(subjects, localMoment(1, 0, 0))
        )
    }

    /** 升级前勾掉的老条目没有 completedAt：退回 updatedAt，否则永远藏不起来。 */
    @Test
    fun tempTodos_withoutCompletedAt_fallsBackToUpdatedAt() {
        val subjects = listOf(tempSubject(listOf(
            TodoItem(id = "legacy-today", content = "今天勾的老条目", isDone = true,
                createdAt = localMoment(-200, 9), completedAt = 0L, updatedAt = localMoment(0, 9)),
            TodoItem(id = "legacy-old", content = "很久前勾的老条目", isDone = true,
                createdAt = localMoment(-200, 9), completedAt = 0L, updatedAt = localMoment(-1, 9))
        )))

        assertEquals(listOf("legacy-today"), buildTempTodos(subjects, now).map { it.item.id })
    }

    /** 两个时刻都读不出来（都是 0）时隐藏，而不是让脏数据常驻分区。 */
    @Test
    fun tempTodoVisible_withoutAnyMoment_hidesDoneItem() {
        assertFalse(tempTodoVisible(TodoItem(id = "x", content = "脏数据", isDone = true, completedAt = 0L, updatedAt = 0L), now))
        assertTrue(tempTodoVisible(TodoItem(id = "y", content = "没勾", isDone = false, completedAt = 0L, updatedAt = 0L), now))
    }

    /** 跨 0 点自动重算靠的就是这个睡醒时刻：必须落在下一个本地 0 点之后、且始终为正。 */
    @Test
    fun millisUntilNextLocalDay_wakesOnTheFollowingLocalDay() {
        val before = localMoment(0, 23, 30)
        val wait = TimeFormat.millisUntilNextLocalDay(before)

        assertTrue("必须为正，否则 delay 会变成忙等：$wait", wait > 0)
        assertEquals(
            "醒来就该是新的一天",
            TimeFormat.localDay(before) + 1,
            TimeFormat.localDay(before + wait)
        )
        // 刚过 0 点时也要拿到下一天的等待时长（时钟回拨等异常不许给出非正值）
        assertTrue(TimeFormat.millisUntilNextLocalDay(localMoment(1, 0, 0)) >= 1_000L)
    }

    // ─────────────── 临时代办：打开载体笔记的入口 ───────────────

    @Test
    fun tempTodoNoteTarget_resolvesCarrierNoteIdWhenItExists() {
        val subjects = listOf(
            todoSubject("s1", "购物清单", listOf(TodoItem(id = "n", content = "买米", createdAt = now))),
            tempSubject(listOf(TodoItem(id = "temp", content = "拿快递", createdAt = now)))
        )
        val target = tempTodoNoteTarget(subjects)

        assertEquals(TempTodo.SUBJECT_ID, target)
        assertEquals("temp-todos", target)
    }

    /** 载体笔记是惰性创建的，还没建时不给出入口：那条路由找不到笔记会渲染一个没有返回键的空白页。 */
    @Test
    fun tempTodoNoteTarget_nullBeforeCarrierNoteIsCreated() {
        val subjects = listOf(todoSubject("s1", "购物清单", listOf(
            TodoItem(id = "n", content = "买米", createdAt = now)
        )))

        assertNull("笔记还不存在，图标不该出现", tempTodoNoteTarget(subjects))
        // 分区仍然常驻（还能继续记一条），只是没有打开笔记的落点
        assertEquals(emptyList<AggregationTodo>(), buildTempTodos(subjects, now))
    }

    /**
     * 图标点击只做一件事：把载体笔记 id 交给既有的「打开笔记」回调（宿主那条 subject/{id} 路由）。
     * Compose 的渲染与点击在 JVM 单测里跑不起来，这里锁住回调入参，免得路由 id 只写在界面里。
     */
    @Test
    fun tempTodoNoteTarget_opensThroughTheExistingNoteCallback() {
        val subjects = listOf(tempSubject(listOf(TodoItem(id = "temp", content = "拿快递", createdAt = now))))
        val opened = mutableListOf<String>()
        val onTodoClick: (String) -> Unit = { opened += it }

        tempTodoNoteTarget(subjects)?.let(onTodoClick)

        assertEquals(listOf(TempTodo.SUBJECT_ID), opened)
    }

    private fun aggTodo(subjectId: String, itemId: String, reminder: Boolean = false) =
        AggregationTodo(
            subjectId = subjectId,
            subjectTitle = subjectId,
            item = TodoItem(
                id = itemId,
                content = itemId,
                createdAt = now,
                reminderEnabled = reminder
            )
        )

    @Test
    fun aggregationHasReminder_onlyLooksAtShownTodos() {
        val withReminder = aggregationHasReminder(
            subjects = listOf(tempSubject(listOf(TodoItem(id = "t1", content = "拿快递", createdAt = now)))),
            todos = emptyList(),
            tempTodos = listOf(aggTodo(TempTodo.SUBJECT_ID, "t1", reminder = true))
        )
        assertEquals(true, withReminder)
        // 条目都没设提醒、来源笔记也没整表提醒——不该出现权限提示条
        val none = aggregationHasReminder(
            subjects = listOf(
                tempSubject(listOf(TodoItem(id = "t1", content = "拿快递", createdAt = now))),
                todoSubject("s1", "购物清单", listOf(TodoItem(id = "n1", content = "买米", createdAt = now)))
            ),
            todos = listOf(aggTodo("s1", "n1")),
            tempTodos = listOf(aggTodo(TempTodo.SUBJECT_ID, "t1"))
        )
        assertEquals(false, none)
    }

    @Test
    fun aggregationHasReminder_sourceNoteListReminderCounts() {
        val subject = todoSubject(
            "s1", "购物清单",
            items = listOf(TodoItem(id = "n1", content = "买米", createdAt = now))
        ).copy(todoReminderEnabled = true)
        assertEquals(
            true,
            aggregationHasReminder(listOf(subject), listOf(aggTodo("s1", "n1")), emptyList())
        )
        // 提醒设在没展示出来的笔记上（例如整表已完成），不必提示
        assertEquals(
            false,
            aggregationHasReminder(listOf(subject), emptyList(), emptyList())
        )
    }

    @Test
    fun aggregationFocusIndex_tempSection() {
        val tempIds = listOf("t1", "t2")
        assertEquals(1, aggregationFocusIndex("temp", "t1", tempIds, listOf("n1")))
        assertEquals(2, aggregationFocusIndex("temp", "t2", tempIds, listOf("n1")))
        // 条目已不在页面上（被完成/删除）→ 落到分区标题，不瞎跳
        assertEquals(0, aggregationFocusIndex("temp", "gone", tempIds, listOf("n1")))
        // 顶部有 2 条权限提示 + 输入框展开：整体再往后挪 3 行
        assertEquals(
            2 + 1 + 1,
            aggregationFocusIndex("temp", "t1", tempIds, listOf("n1"), leadingItems = 2, inputOpen = true)
        )
    }

    @Test
    fun aggregationFocusIndex_todoSectionSitsBelowTempTodos() {
        val tempIds = listOf("t1")
        val todoIds = listOf("n1", "n2")
        // 顺序：临时代办标题(0) → t1(1) → 未完成待办标题(2) → n1(3) → n2(4)
        assertEquals(2, aggregationFocusIndex("todo", null, tempIds, todoIds))
        assertEquals(3, aggregationFocusIndex("todo", "n1", tempIds, todoIds))
        assertEquals(4, aggregationFocusIndex("todo", "n2", tempIds, todoIds))
        assertEquals(2, aggregationFocusIndex("todo", "gone", tempIds, todoIds))
        // 未完成待办为空时退回页首（临时代办标题）
        assertEquals(0, aggregationFocusIndex("todo", "n1", tempIds, emptyList()))
    }
}