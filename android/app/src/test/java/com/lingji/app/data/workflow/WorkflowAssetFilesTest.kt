package com.lingji.app.data.workflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkflowAssetFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var files: WorkflowAssetFiles

    private val image = "![图示](data:image/png;base64,AAAA)"
    private val markdown = "#描述\n打开应用\n$image\n#代理者\n手机操作\n#操作与结束条件\n点击\n#下个节点名称\n结束"

    @Before
    fun setUp() {
        root = tmp.newFolder("workflows")
        files = WorkflowAssetFiles(root)
    }

    @Test
    fun `migrate writes asset file and rewrites markdown`() {
        val migrated = files.migrateMarkdown("w1", markdown)

        assertTrue(migrated.contains("lingji://img/"))
        assertFalse(migrated.contains("data:image"))
        val ref = Regex("""lingji://img/[^)\s]+""").find(migrated)!!.value
        val file = File(root, "w1/assets/" + ref.removePrefix("lingji://img/"))
        assertTrue(file.isFile)
        assertEquals("data:image/png;base64,AAAA", files.readDataUri("w1", ref))
    }

    @Test
    fun `migrate is idempotent`() {
        val once = files.migrateMarkdown("w1", markdown)
        val twice = files.migrateMarkdown("w1", once)
        assertEquals(once, twice)
        assertEquals(1, File(root, "w1/assets").listFiles()!!.size)
    }

    @Test
    fun `migrate keeps base64 when asset write fails`() {
        // assets 路径被一个普通文件占住，mkdirs 失败
        File(root, "w1").writeText("not a dir")

        val migrated = files.migrateMarkdown("w1", markdown)

        assertEquals(markdown, migrated)
        assertTrue(migrated.contains("data:image/png;base64,AAAA"))
    }

    @Test
    fun `missing file degrades to alt text`() {
        assertNull(files.readDataUri("w1", "lingji://img/missing.png"))
        assertEquals("图示", files.resolveForDisplay("w1", "![图示](lingji://img/missing.png)"))
        assertEquals("〔图示缺失〕", files.resolveForDisplay("w1", "![](lingji://img/missing.png)"))
        assertEquals("步骤图", files.resolveForDisplay("w1", "![步骤图](lingji://img/missing.png)"))
    }

    @Test
    fun `existing asset resolves back to data uri for display`() {
        val ref = files.saveDataUri("w1", "data:image/png;base64,AAAA")!!
        assertEquals(
            "![图](data:image/png;base64,AAAA)",
            files.resolveForDisplay("w1", "![图]($ref)")
        )
    }

    @Test
    fun `delete ref removes file and delete workflow removes directory`() {
        val ref = files.saveDataUri("w1", "data:image/png;base64,AAAA")!!
        files.deleteRef("w1", ref)
        assertNull(files.readDataUri("w1", ref))

        files.saveDataUri("w1", "data:image/png;base64,AAAA")
        files.deleteWorkflow("w1")
        assertFalse(File(root, "w1").exists())
    }

    @Test
    fun `path traversal refs are rejected`() {
        assertNull(files.readDataUri("w1", "lingji://img/../../secret"))
        assertNull(files.readDataUri("w1", "lingji://img/a/b.png"))
        files.deleteRef("w1", "lingji://img/../x")
    }
}
