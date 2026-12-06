package com.lingji.app.domain.dream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * dream 素材里待办的状态与「用户完成于 …」。
 *
 * dream 不再有能力查库（它不是 agent，只是一次 generate(prompt)），所以勾没勾、什么时候勾的
 * 只能靠组装文本带进去。这里锁三件事：
 * - 状态写明白：`（未完成）` / `（已完成）` / `（已完成，用户完成于 …）`，三种各一种写法；
 * - 该给的时刻要给准（本地时区、yyyy-MM-dd HH:mm）；
 * - 没有时刻就只写状态、不写时间——迁移前的历史行、取消过勾选的条目都是 completedAt = 0，
 *   凭空补一个时刻、或写出「未完成于」，都比留空更糟。
 *
 * 与 DreamPromptTimePrivacyTest 的分工：那边禁的是**应用跑整理的钟点**进 prompt；
 * 完成时刻是事件自己的时间，属于允许范围，最后一条用例专门把这条界线钉住。
 */
class DreamTodoCompletedAtTest {

    /** 本地时区的 2026-12-06 21:14，即用户勾选完成的那一刻。 */
    private val completedAt: Long = Calendar.getInstance().apply {
        clear()
        set(2026, Calendar.DECEMBER, 6, 21, 14, 0)
    }.timeInMillis

    /** 已完成且有完成时刻：状态与时刻一起给。 */
    @Test
    fun doneTodoWithMomentRendersStateAndCompletionTime() {
        assertEquals(
            "买牛奶（已完成，用户完成于 2026-12-06 21:14）",
            DreamInputBuilder.todoText("买牛奶", isDone = true, completedAt = completedAt)
        )
    }

    /** 未完成：写状态，但不带任何时刻。 */
    @Test
    fun undoneTodoRendersUnfinishedWithoutAnyTime() {
        val text = DreamInputBuilder.todoText("买牛奶", isDone = false, completedAt = 0L)

        assertEquals("买牛奶（未完成）", text)
        assertFalse("未完成不该出现时间文案：$text", text.contains("于"))
        assertFalse(text.contains("未完成于"))
    }

    /** 迁移前的历史行：勾过但没记时刻，只补状态，不能凭空补一个时刻。 */
    @Test
    fun legacyDoneTodoRendersStateOnly() {
        val text = DreamInputBuilder.todoText("买牛奶", isDone = true, completedAt = 0L)

        assertEquals("买牛奶（已完成）", text)
        assertFalse(text.contains("完成于"))
        assertFalse(text.contains("未完成于"))
    }

    /** 取消勾选后残留的非零时刻不作数（updateDone 会清零，这里挡住旁路写入），状态回到未完成。 */
    @Test
    fun uncheckRendersUnfinishedAndDropsTheStaleMoment() {
        val text = DreamInputBuilder.todoText("买牛奶", isDone = false, completedAt = completedAt)

        assertEquals("买牛奶（未完成）", text)
        assertFalse("残留时刻不能进素材：$text", text.contains("2026"))
    }

    @Test
    fun negativeOrZeroSentinelsRenderStateOnly() {
        listOf(0L, -1L).forEach { sentinel ->
            assertEquals(
                "买牛奶（已完成）",
                DreamInputBuilder.todoText("买牛奶", isDone = true, completedAt = sentinel)
            )
        }
    }

    /** 组装整批素材时，状态与完成时间跟着正文一起进 prompt。 */
    @Test
    fun batchCarriesTheRenderedStateAndMoment() {
        val batch = DreamInputBuilder.buildBatch(
            listOf(
                DreamInputItem(
                    type = "待办",
                    id = "todo-1",
                    updatedAt = completedAt,
                    text = DreamInputBuilder.todoText("买牛奶", isDone = true, completedAt = completedAt)
                ),
                DreamInputItem(
                    type = "待办",
                    id = "todo-2",
                    updatedAt = completedAt + 1,
                    text = DreamInputBuilder.todoText("买面包", isDone = true, completedAt = 0L)
                ),
                DreamInputItem(
                    type = "待办",
                    id = "todo-3",
                    updatedAt = completedAt + 2,
                    text = DreamInputBuilder.todoText("买鸡蛋", isDone = false, completedAt = 0L)
                )
            )
        )

        // buildBatch 末尾会 trim，所以这里直接锁整段素材：三种状态各写各的，互不串味。
        assertEquals(
            "【待办】todo-1\n买牛奶（已完成，用户完成于 2026-12-06 21:14）\n\n" +
                "【待办】todo-2\n买面包（已完成）\n\n" +
                "【待办】todo-3\n买鸡蛋（未完成）",
            batch.input
        )
        assertEquals(3, batch.itemCount)
    }

    /**
     * 界线：素材里可以出现事件自身的钟点，dream 的 prompt 仍然只拿到日期。
     * 换句话说，给素材加状态和完成时间，不等于把「现在几点」重新塞回去。
     */
    @Test
    fun materialTimeDoesNotReopenTheRunClock() {
        val input = DreamInputBuilder.buildBatch(
            listOf(
                DreamInputItem(
                    type = "待办",
                    id = "todo-1",
                    updatedAt = completedAt,
                    text = DreamInputBuilder.todoText("买牛奶", isDone = true, completedAt = completedAt)
                ),
                DreamInputItem(
                    type = "待办",
                    id = "todo-2",
                    updatedAt = completedAt + 1,
                    text = DreamInputBuilder.todoText("买鸡蛋", isDone = false, completedAt = 0L)
                )
            )
        ).input
        val prompt = DreamPrompt.user(
            input = input,
            diaryDate = "2026-12-07",
            quota = 0,
            daily = true
        )

        assertTrue(prompt, prompt.contains("已完成，用户完成于 2026-12-06 21:14"))
        assertTrue(prompt, prompt.contains("买鸡蛋（未完成）"))
        assertFalse("状态文案不许写成「未完成于」", prompt.contains("未完成于"))
        assertFalse("不能再出现「当前时间」抬头", prompt.contains("当前时间"))
        assertTrue(prompt, prompt.contains("只到日期，应用不提供具体时刻"))
        assertTrue(prompt, prompt.contains("本次日记归属日期：2026-12-07"))
    }
}
