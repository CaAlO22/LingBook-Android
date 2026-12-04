package com.lingji.app.ui.components

import com.lingji.app.domain.model.NotebookPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 信息岛：笔记正文落库节流的单测。
 * 这里保护的是“防抖不能吞掉编辑、也不能把旧正文晚写到新正文之后”。
 */
class PageContentAutosaveTest {

    private fun page(id: String = "p1", content: String) = NotebookPage(id = id, title = "T", content = content)

    @Test
    fun rapid_keystrokes_persist_once_with_the_newest_content() = runTest {
        val saved = mutableListOf<String>()
        val autosave = PageContentAutosave(this, idleMillis = 700L) { saved += it.content }

        repeat(20) { index -> autosave.submit(page(content = "整页正文含图片".repeat(index + 1))) }
        runCurrent()
        assertEquals("停手前不落库", emptyList<String>(), saved)

        advanceTimeBy(700)
        runCurrent()
        assertEquals(1, saved.size)
        assertEquals("整页正文含图片".repeat(20), saved.single())
    }

    @Test
    fun switching_page_saves_the_previous_one_immediately() = runTest {
        val saved = mutableListOf<Pair<String, String>>()
        val autosave = PageContentAutosave(this, idleMillis = 700L) { saved += it.id to it.content }

        autosave.submit(page(id = "p1", content = "第一页"))
        runCurrent()
        autosave.submit(page(id = "p2", content = "第二页"))
        runCurrent()

        assertEquals(listOf("p1" to "第一页"), saved)
    }

    @Test
    fun flush_writes_pending_edit() = runTest {
        val saved = mutableListOf<String>()
        val autosave = PageContentAutosave(this, idleMillis = 700L) { saved += it.content }

        autosave.submit(page(content = "手点保存"))
        autosave.flush()
        runCurrent()

        assertEquals(listOf("手点保存"), saved)
        autosave.flush()
        runCurrent()
        assertEquals("没有待保存内容时不重复落库", 1, saved.size)
    }

    @Test
    fun pending_page_is_visible_for_export_merge() = runTest {
        val autosave = PageContentAutosave(this, idleMillis = 700L) { }
        assertEquals(null, autosave.pendingPage)
        autosave.submit(page(content = "未落库的编辑"))
        assertEquals("未落库的编辑", autosave.pendingPage?.content)
        autosave.flush()
        runCurrent()
        assertEquals(null, autosave.pendingPage)
    }

    @Test
    fun flush_and_await_waits_for_the_write() = runTest {
        val gate = CompletableDeferred<Unit>()
        val saved = mutableListOf<String>()
        val autosave = PageContentAutosave(this, idleMillis = 700L) {
            gate.await()
            saved += it.content
        }
        autosave.submit(page(content = "导出用最新正文"))
        runCurrent()

        val job = launch { autosave.flushAndAwait() }
        runCurrent()
        assertEquals("写完之前不返回", emptyList<String>(), saved)

        gate.complete(Unit)
        job.join()
        runCurrent()
        assertEquals(listOf("导出用最新正文"), saved)
    }

    @Test
    fun concurrent_saves_are_serialized_so_the_newest_lands_last() = runTest {
        val gates = List(2) { CompletableDeferred<Unit>() }
        val saved = mutableListOf<String>()
        val autosave = PageContentAutosave(this, idleMillis = 100L) { page ->
            val index = if (page.content == "旧") 0 else 1
            gates[index].await()
            saved += page.content
        }

        autosave.submit(page(content = "旧"))
        advanceTimeBy(100)
        runCurrent() // 第一次保存已在跑，卡在 gates[0]
        autosave.submit(page(content = "新"))
        advanceTimeBy(100)
        runCurrent() // 第二次保存入队，卡在 gates[1]

        gates[1].complete(Unit)
        runCurrent()
        assertEquals("新的必须等旧的写完", emptyList<String>(), saved)

        gates[0].complete(Unit)
        runCurrent()
        assertEquals(listOf("旧", "新"), saved)
    }
}
