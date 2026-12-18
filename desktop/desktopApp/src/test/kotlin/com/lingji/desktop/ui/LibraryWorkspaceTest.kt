package com.lingji.desktop.ui

import com.lingji.core.codec.Codec82
import com.lingji.core.model.*
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.io.LibraryIo
import com.lingji.desktop.data.repository.LibraryRepository
import com.lingji.desktop.data.repository.LibrarySnapshot
import com.lingji.desktop.markdown.MarkdownParser
import com.lingji.desktop.markdown.MdBlock
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

class LibraryWorkspaceTest {
    @TempDir lateinit var dir: File

    private fun workspace(test: suspend (LibraryStore, LingjiDesktopDb) -> Unit) = runBlocking {
        val db = LingjiDesktopDb(File(dir, "library.db"))
        try {
            val store = LibraryStore(LibraryRepository(db), this, db.dbFile.absolutePath)
            check(store.finish())
            test(store, db)
        } finally { db.close() }
    }

    @Test fun rapidEditsSurviveExitAndReorder() = workspace { store, _ ->
        store.createNote(SubjectType.NOTEBOOK)
        check(store.finish())
        store.updateTitle("旅行")
        store.updatePageTitle("行程")
        store.updatePageContent("早班车")
        store.addPage()
        store.updatePageTitle("住宿")
        store.updatePageContent("晚到")
        store.movePage(-1)
        assertTrue(store.finish())
        val saved = store.repo.load().subjects.single()
        assertEquals("旅行", saved.title)
        assertEquals(listOf("住宿", "行程"), saved.pages!!.map { it.title })
        assertEquals(listOf("晚到", "早班车"), saved.pages!!.map { it.content })
        assertEquals(saved.pages!!.first().id, LibraryStore.EditorState(saved).pageId)
        assertFalse(store.state.value.dirty)
    }

    @Test fun deletedPageCannotReturnFromPendingSave() = workspace { store, db ->
        store.createNote(SubjectType.NOTEBOOK)
        check(store.finish())
        val first = store.state.value.editor!!.pageId!!
        store.updatePageContent("旧页")
        store.addPage()
        store.updatePageContent("新页")
        store.deletePage(first)
        check(store.finish())
        assertEquals("新页", store.repo.load().subjects.single().pages!!.single().content)
        db.read { c ->
            c.createStatement().use { sql ->
                sql.executeQuery("SELECT id FROM sync_tombstones WHERE tbl='notebook_pages'").use {
                    assertTrue(it.next())
                    assertEquals(first, it.getString(1))
                }
            }
        }
    }

    @Test fun fragmentMergeKeepsOriginalsAndPendingExport() = workspace { store, _ ->
        store.createNote(SubjectType.FRAGMENT)
        check(store.finish())
        store.addFragment("第一条")
        store.addFragment("第二条")
        check(store.flush())
        val raw = store.repo.load().subjects.single()
        assertContains(LibraryIo.noteMarkdown(raw), "第二条")
        store.mergeFragments(raw.withSources())
        check(store.finish())
        val merged = store.repo.load().subjects.single()
        assertTrue(merged.unmergedFragments.isEmpty())
        assertEquals(2, merged.fragments.size)
        assertTrue(merged.fragments.all { it.isMerged })
        assertContains(merged.aggregatedNote, "第二条 【#2】")
    }

    @Test fun editedTodoAndCompletionAreDurable() = workspace { store, _ ->
        store.createNote(SubjectType.TODO)
        check(store.finish())
        store.addTodo("清单")
        val first = store.state.value.editor!!.subject.todoItems.single().id
        store.toggleTodo(first)
        store.editTodo(first, "修订")
        store.toggleTodoSort()
        check(store.finish())
        val todo = store.repo.load().subjects.single()
        assertTrue(todo.todoAutoSortDone)
        assertEquals("修订", todo.todoItems.single().content)
        assertTrue(todo.todoItems.single().completedAt > 0)
    }

    @Test fun saveFailureRetainsUnsavedEditor() = workspace { store, _ ->
        store.createNote(SubjectType.NOTEBOOK)
        check(store.finish())
        store.repo.deleteNote(store.state.value.editor!!.subject.id)
        store.updatePageContent("先不要退出")
        assertFalse(store.finish())
        assertTrue(store.state.value.dirty)
        assertTrue(store.repo.load().subjects.isEmpty())
    }

    @Test fun findSearchMatchesPageAndOtherTypes() {
        val page = NotebookPage(content = "第 12 章 Kotlin")
        val notes = listOf(
            Subject(title = "教程", type = SubjectType.NOTEBOOK, pages = listOf(NotebookPage(), page)),
            Subject(title = "想法", unmergedFragments = listOf(Fragment(content = "kotlin")), folderId = "f"),
            Subject(title = "复习", type = SubjectType.TODO, todoItems = listOf(TodoItem(content = "KOTLIN")))
        )
        assertEquals(3, findNotes(notes, null, null, " kotlin ", Ordering.TITLE).size)
        assertEquals(page.id, findNotes(notes, null, SubjectType.NOTEBOOK, "kotlin", Ordering.RECENT).single().pageId)
        assertEquals("想法", findNotes(notes, "f", null, "kotlin", Ordering.OLDEST).single().subject.title)
    }

    @Test fun importCopiesAndRemapsReferences() {
        val parent = Folder(name = "学习")
        val child = Folder(name = "笔记", parentId = parent.id)
        val page = NotebookPage(content = "正文")
        val source = Subject(title = "周记", folderId = child.id, type = SubjectType.NOTEBOOK, pages = listOf(page), lastOpenedPageId = page.id)
        val file = LibraryIo.writeJson(File(dir, "备份.json"), LibrarySnapshot(listOf(parent, child), listOf(source)))
        val copy = LibraryIo.readImport(file, "destination")
        val note = copy.subjects.single()
        assertNotEquals(source.id, note.id)
        assertNotEquals(page.id, note.pages!!.single().id)
        assertEquals(note.pages!!.single().id, note.lastOpenedPageId)
        assertEquals("destination", copy.folders.first().parentId)
        assertEquals(copy.folders.first().id, copy.folders.last().parentId)
        assertEquals(copy.folders.last().id, note.folderId)
        assertTrue(folderRows(copy.folders, exclude = copy.folders.first().id).isEmpty())
    }

    @Test fun lingSupportsBothCodecsAndLegacyJson() {
        val source = Subject(title = "笔记", unmergedFragments = listOf(Fragment(content = "想法")))
        val file = File(dir, "笔记.ling")
        LibraryIo.writeLing(file, source)
        assertTrue(file.readText().startsWith("LING64GZ:"))
        for (text in listOf(file.readText(), Codec82.encode(source))) {
            file.writeText(text)
            val copy = LibraryIo.readImport(file, null).subjects.single()
            assertEquals("想法", copy.unmergedFragments.single().content)
            assertNotEquals(source.unmergedFragments.single().id, copy.unmergedFragments.single().id)
        }
        file.writeText("""{"title":"旧笔记","aggregatedNote":"旧内容"}""")
        assertEquals("旧内容", LibraryIo.readImport(file, null).subjects.single().aggregatedNote)
    }

    @Test fun imageDisplayOffsetsKeepSurroundingTextEditable() {
        val image = "![图](data:image/png;base64,abcdefghijklmnop)"
        val source = "前$image 中$image 后"
        val result = ImageSourceDisplay.filter(androidx.compose.ui.text.AnnotatedString(source))
        assertEquals("前![图](本地图片) 中![图](本地图片) 后", result.text.text)
        for (ch in "前中后") {
            val original = source.indexOf(ch)
            val display = result.text.text.indexOf(ch)
            assertEquals(display, result.offsetMapping.originalToTransformed(original))
            assertEquals(original, result.offsetMapping.transformedToOriginal(display))
        }
    }

    @Test fun markdownKeepsExistingFilesAndRecognizesLocalImages() {
        val file = File(dir, "同名.md").apply { writeText("之前的正文") }
        LibraryIo.writeAllMarkdown(dir, LibrarySnapshot(subjects = listOf(Subject(title = "同名"))))
        assertEquals("之前的正文", file.readText())
        assertTrue(File(dir, "同名-2.md").exists())
        assertIs<MdBlock.Picture>(MarkdownParser.parse("![图片](data:image/png;base64,YQ==)").single())
        assertIs<MdBlock.Paragraph>(MarkdownParser.parse("![图片](https://example.com/image.png)").single())
    }
}
