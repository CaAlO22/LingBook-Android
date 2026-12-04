package com.lingji.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 信息岛：撤销栈的连写合并。
 * 笔记本一页可能内联整页图片的 Base64，逐键存档等于把同一份几十万字节的正文重复几十遍。
 */
class UndoManagerCoalesceTest {

    private data class State(val title: String, val content: String)

    @Test
    fun without_coalescing_every_update_is_a_separate_step() {
        val manager = UndoManager(State("T", ""))
        repeat(10) { manager.update(State("T", "第${it}次")) }

        assertEquals(10, undoSteps(manager))
        assertEquals(State("T", ""), manager.value)
    }

    @Test
    fun keystrokes_inside_the_window_collapse_into_one_step() {
        val manager = UndoManager(State("T", ""))
        var clock = 1_000L
        repeat(10) {
            clock += 40
            manager.update(State("T", "整页正文".repeat(it + 1)), coalesceMillis = 800L, nowMillis = clock)
        }

        assertEquals("一串按键只留一步", 1, undoSteps(manager))
        assertEquals(State("T", ""), manager.value)
    }

    @Test
    fun pausing_longer_than_the_window_starts_a_new_step() {
        val manager = UndoManager(State("T", ""))
        var clock = 1_000L
        repeat(6) {
            clock += 100
            manager.update(State("T", "A".repeat(it + 1)), coalesceMillis = 800L, nowMillis = clock)
        }
        clock += 5_000
        repeat(6) {
            clock += 100
            manager.update(State("T", "B".repeat(it + 1)), coalesceMillis = 800L, nowMillis = clock)
        }

        assertEquals(2, undoSteps(manager))
        assertEquals(State("T", ""), manager.value)
        manager.redo()
        assertEquals("每一步对应一次停顿前的连写", State("T", "AAAAAA"), manager.value)
    }

    @Test
    fun coalesced_history_is_still_redoable() {
        val manager = UndoManager(State("T", "起点"))
        var clock = 0L
        repeat(5) {
            clock += 20
            manager.update(State("T", "改$it"), coalesceMillis = 800L, nowMillis = clock)
        }
        manager.undo()
        assertEquals(State("T", "起点"), manager.value)

        manager.redo()
        assertEquals("重做回到合并后的最终值", State("T", "改4"), manager.value)
    }

    private fun undoSteps(manager: UndoManager<*>): Int {
        var steps = 0
        while (manager.canUndo) {
            manager.undo()
            steps++
        }
        return steps
    }
}
