package com.lingji.desktop.data.repository

import com.lingji.core.model.SubjectType
import com.lingji.desktop.data.db.LingjiDesktopDb
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 移动落到真实 SQLite 的行为契约（:core 的 DesktopMoveAndImageTest 用的是假仓储，测的是返回体）。
 *
 * 这里守的是三条「写坏就回不去」的底线：
 * 1. 移动只改归属/排序/updatedAt，行不删不建、正文与页面原样保留；
 * 2. **不写墓碑**——墓碑只代表删除，写了就会把笔记从别的设备上抹掉；
 * 3. 非法目标（不存在、自己、自己的子孙）在写库之前返回 false，库里保持原状。
 */
class LibraryRepositoryMoveTest {

    @TempDir
    lateinit var directory: File

    private lateinit var db: LingjiDesktopDb
    private lateinit var repo: LibraryRepository

    @BeforeEach
    fun setUp() {
        db = LingjiDesktopDb(File(directory, "move.db"))
        repo = LibraryRepository(db)
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    private fun tombstones(): Int = db.read { c ->
        c.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM sync_tombstones").use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }
    }

    private fun subjectRow(id: String): Triple<String?, Int, Long> = db.read { c ->
        c.prepareStatement("SELECT folderId, orderIndex, updatedAt FROM subjects WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs ->
                assertTrue(rs.next(), "subjects 行不该被删掉")
                Triple(rs.getString("folderId"), rs.getInt("orderIndex"), rs.getLong("updatedAt"))
            }
        }
    }

    private fun folderRow(id: String): Triple<String?, Int, Long> = db.read { c ->
        c.prepareStatement("SELECT parentId, orderIndex, updatedAt FROM folders WHERE id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs ->
                assertTrue(rs.next(), "folders 行不该被删掉")
                Triple(rs.getString("parentId"), rs.getInt("orderIndex"), rs.getLong("updatedAt"))
            }
        }
    }

    @Test
    fun `move note into folder keeps body and writes no tombstone`() = runBlocking {
        val school = repo.createFolder("学校")
        val math = repo.createFolder("数学", school.id)
        val note = repo.createNote(SubjectType.NOTEBOOK, null, "几何")
        val page = note.pages!!.first()
        repo.savePage(note.id, page.copy(content = "看图\n![图示](data:image/png;base64,AAAA)"))
        repo.createNote(SubjectType.NOTEBOOK, null, "代数") // 根目录里排在前面的邻居

        val before = subjectRow(note.id)
        val beforeSnapshot = repo.load()

        assertTrue(repo.moveSubjectToFolder(note.id, math.id))

        val after = subjectRow(note.id)
        assertEquals(math.id, after.first, "归属没写进去")
        // 与安卓同口径：先改归属再取容器内最大序号，移动行自己被数进去，所以空容器落点是 1。
        // 序号只决定容器内相对顺序，留空洞不影响展示，两端一致比「好看」更重要。
        assertEquals(1, after.second)
        assertTrue(after.third > before.third, "updatedAt 必须前推，云同步按它上推")
        assertEquals(tombstones(), 0, "移动不是删除，一颗墓碑都不该写")

        val moved = repo.load().subjects.first { it.id == note.id }
        assertEquals(math.id, moved.folderId)
        assertEquals(
            beforeSnapshot.subjects.first { it.id == note.id }.pages?.map { it.content to it.title },
            moved.pages?.map { it.content to it.title },
            "正文与页面不受移动影响（图片资产同样不动）"
        )
        assertEquals(2, repo.load().subjects.size, "行数不变：只改列，不删不建")
    }

    @Test
    fun `move note back to root clears folderId`() = runBlocking {
        val math = repo.createFolder("数学")
        val inside = repo.createNote(SubjectType.NOTEBOOK, math.id, "几何")
        repo.createNote(SubjectType.NOTEBOOK, null, "首页笔记")

        assertTrue(repo.moveSubjectToFolder(inside.id, null))

        val row = subjectRow(inside.id)
        assertNull(row.first)
        assertEquals(1, row.second, "回到根目录应排到最前（根目录已有 orderIndex 0）")
        assertEquals(0, tombstones())
    }

    @Test
    fun `unknown note or folder leaves the row untouched`() = runBlocking {
        val math = repo.createFolder("数学")
        val note = repo.createNote(SubjectType.NOTEBOOK, null, "几何")
        val before = subjectRow(note.id)

        assertFalse(repo.moveSubjectToFolder("missing-note", math.id))
        assertFalse(repo.moveSubjectToFolder(note.id, "missing-folder"))

        assertEquals(before, subjectRow(note.id), "校验失败必须一个字都不写")
        assertEquals(0, tombstones())
    }

    @Test
    fun `folder reparent moves the whole subtree and rejects cycles`() = runBlocking {
        val school = repo.createFolder("学校")
        val math = repo.createFolder("数学", school.id)
        val desk = repo.createFolder("书桌")
        val note = repo.createNote(SubjectType.NOTEBOOK, math.id, "几何")

        assertTrue(repo.moveFolderToParent(math.id, desk.id))
        assertEquals(desk.id, folderRow(math.id).first)
        assertEquals(math.id, repo.load().subjects.first { it.id == note.id }.folderId, "笔记留在原文件夹里，跟着子树一起走")

        // math 现在是 desk 的孩子：把 desk 塞回 math 就是成环
        assertFalse(repo.moveFolderToParent(desk.id, math.id))
        assertEquals(desk.id, folderRow(math.id).first, "成环拒绝后父级保持原状")
        assertFalse(repo.moveFolderToParent(desk.id, desk.id))
        assertFalse(repo.moveFolderToParent(desk.id, "missing"))
        assertFalse(repo.moveFolderToParent("missing", desk.id))
        assertEquals(0, tombstones())

        assertTrue(repo.moveFolderToParent(math.id, null))
        assertNull(folderRow(math.id).first, "传 null 即移回顶层")
    }
}
