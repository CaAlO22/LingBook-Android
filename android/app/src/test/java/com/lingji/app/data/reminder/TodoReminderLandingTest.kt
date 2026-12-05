package com.lingji.app.data.reminder

import com.lingji.app.domain.model.TempTodo
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 信息岛：待办提醒通知的落点判定——载体笔记（临时代办）进「临时代办」分区，
 * 其余待办笔记进「未完成待办」分区；调度本身的改动不应影响这条映射。
 */
class TodoReminderLandingTest {

    @Test
    fun tapSection_carrierNoteLandsOnTempSection() {
        assertEquals(
            TodoReminderScheduler.SECTION_TEMP,
            TodoReminderScheduler.reminderTapSection(TempTodo.SUBJECT_ID)
        )
    }

    @Test
    fun tapSection_normalTodoNoteLandsOnUndoneSection() {
        assertEquals(
            TodoReminderScheduler.SECTION_TODO,
            TodoReminderScheduler.reminderTapSection("56a6b4af-7e71-4b33-b261-a7b47079f04d")
        )
    }
}
