package com.lingji.app.ui.viewmodel

import com.lingji.app.domain.model.Folder
import com.lingji.app.domain.model.HomeItem
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.model.TempTodo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页展示项（homeItems）的回归测试。
 *
 * 关键场景：跨设备导入的笔记会带着导出端的 folderId，
 * 而本机并不存在该文件夹。此时笔记必须回落到首页展示，
 * 否则会"既不在文件夹里、也不在首页"，表现为导入成功后笔记消失。
 */
class SubjectUiStateHomeItemsTest {

    @Test
    fun `note with dangling folderId falls back to home`() {
        val state = SubjectUiState(
            subjects = listOf(
                Subject(id = "s1", title = "英语文章阅读", type = SubjectType.NOTEBOOK, folderId = "missing")
            ),
            folders = emptyList()
        )

        val noteItems = state.homeItems.filterIsInstance<HomeItem.NoteItem>()
        assertEquals(1, noteItems.size)
        assertEquals("英语文章阅读", noteItems.first().subject.title)
    }

    @Test
    fun `note with existing folderId stays inside folder`() {
        val state = SubjectUiState(
            subjects = listOf(
                Subject(id = "s1", title = "已归档笔记", type = SubjectType.NOTEBOOK, folderId = "f1")
            ),
            folders = listOf(Folder(id = "f1", name = "英语"))
        )

        assertEquals(1, state.homeItems.filterIsInstance<HomeItem.FolderItem>().size)
        assertTrue(state.homeItems.filterIsInstance<HomeItem.NoteItem>().isEmpty())
    }

    @Test
    fun `unfiled note and orphan note are both shown on home`() {
        val state = SubjectUiState(
            subjects = listOf(
                Subject(id = "s1", title = "无归属", type = SubjectType.NOTEBOOK, folderId = null),
                Subject(id = "s2", title = "悬空归属", type = SubjectType.NOTEBOOK, folderId = "missing")
            ),
            folders = listOf(Folder(id = "f1", name = "英语"))
        )

        val titles = state.homeItems.filterIsInstance<HomeItem.NoteItem>().map { it.subject.title }
        assertEquals(setOf("无归属", "悬空归属"), titles.toSet())
    }

    // ─────────────── 聚合页临时代办的载体笔记 ───────────────

    private val stateWithTempCarrier = SubjectUiState(
        subjects = listOf(
            Subject(id = "s1", title = "购物清单", type = SubjectType.TODO),
            Subject(id = TempTodo.SUBJECT_ID, title = TempTodo.TITLE, type = SubjectType.TODO),
            Subject(id = "f1note", title = "文件夹内笔记", type = SubjectType.NOTEBOOK, folderId = "f1")
        ),
        folders = listOf(Folder(id = "f1", name = "英语"))
    )

    @Test
    fun `temp todo carrier note is hidden from home items but kept in subjects`() {
        val titles = stateWithTempCarrier.homeItems.filterIsInstance<HomeItem.NoteItem>().map { it.subject.title }
        assertTrue(titles.none { it == TempTodo.TITLE })
        // 数据层不动它：Agent 工具与提醒调度依旧能读到这篇笔记
        assertEquals(1, stateWithTempCarrier.subjects.count { it.id == TempTodo.SUBJECT_ID })
        assertEquals(2, stateWithTempCarrier.visibleSubjects.size)
    }

    @Test
    fun `temp todo carrier note is hidden from folder contents too`() {
        val state = SubjectUiState(
            subjects = listOf(
                Subject(id = "n1", title = "正常笔记", type = SubjectType.NOTEBOOK, folderId = "f1"),
                Subject(id = TempTodo.SUBJECT_ID, title = TempTodo.TITLE, type = SubjectType.TODO, folderId = "f1")
            ),
            folders = listOf(Folder(id = "f1", name = "英语"))
        )

        val titles = state.folderContents("f1").filterIsInstance<HomeItem.NoteItem>().map { it.subject.title }
        assertEquals(listOf("正常笔记"), titles)
    }
}
