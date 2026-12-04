package com.lingji.app.data.workflow

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 资产文件的枚举 / 写入 / 删除 / LWW 与路径安全。 */
class WorkflowAssetSyncTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var files: WorkflowAssetSync

    @Before
    fun setUp() {
        root = tmp.newFolder("workflows")
        files = WorkflowAssetSync(root)
    }

    @Test
    fun `put lists and deletes assets`() {
        assertTrue(files.put("w1", "a.png", byteArrayOf(1, 2, 3)))
        files.put("w2", "b.jpg", byteArrayOf(4))

        val assets = files.listAll(listOf("w1", "w2"))
        assertEquals(setOf("w1/a.png", "w2/b.jpg"), assets.map { it.key }.toSet())
        assertEquals(3L, assets.first { it.name == "a.png" }.size)

        files.delete("w1", "a.png")
        assertNull(files.read("w1", "a.png"))

        files.deleteWorkflow("w2")
        assertFalse(File(root, "w2").exists())
    }

    @Test
    fun `older remote timestamp does not overwrite newer local file`() {
        // 用近期时间戳：部分 Windows 文件系统（FAT/exFAT）无法保存 1980 年之前的 mtime。
        val base = System.currentTimeMillis() - 120_000
        assertTrue(files.put("w1", "a.png", byteArrayOf(1, 2, 3), updatedAt = base))
        val stored = files.updatedAt("w1", "a.png")!!
        assertTrue(kotlin.math.abs(stored - base) < 2_000)

        assertTrue(files.put("w1", "a.png", byteArrayOf(9), updatedAt = base - 60_000))
        assertArrayEquals(byteArrayOf(1, 2, 3), files.read("w1", "a.png"))

        assertTrue(files.put("w1", "a.png", byteArrayOf(9), updatedAt = base + 60_000))
        assertArrayEquals(byteArrayOf(9), files.read("w1", "a.png"))
    }

    @Test
    fun `unsafe ids and names are rejected`() {
        assertFalse(files.put("..", "a.png", byteArrayOf(1)))
        assertFalse(files.put("w1", "../a.png", byteArrayOf(1)))
        assertNull(files.read("w1", "a/b.png"))
        assertNull(WorkflowAssetSync.splitKey("w1"))
        assertNull(WorkflowAssetSync.splitKey("w1/"))
        assertNull(WorkflowAssetSync.splitKey("../a.png"))
        assertEquals("w1" to "a.png", WorkflowAssetSync.splitKey("w1/a.png"))
    }

    @Test
    fun `only existing workflows contribute to listAll`() {
        files.put("w1", "a.png", byteArrayOf(1))
        File(root, "orphan/assets").mkdirs()
        File(root, "orphan/assets/x.png").writeBytes(byteArrayOf(2))

        assertEquals(listOf("w1/a.png"), files.listAll(listOf("w1")).map { it.key })
    }
}
