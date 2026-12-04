package com.lingji.app.data.workflow

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import com.lingji.agent.workflow.WorkflowMarkdown
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 单工作流压缩包：导出 → 导入往返、缺图降级、损坏包拒绝。 */
class WorkflowPackageTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var assets: WorkflowAssetSync
    private lateinit var packages: WorkflowPackageFiles

    private val imageBytes = byteArrayOf(1, 2, 3, 4)

    private val markdown = """
        #描述
        打开应用并签到
        ![首页](lingji://img/shot.png)
        #代理者
        手机操作
        #操作与结束条件
        点一下签到按钮
        #下个节点名称
        结束
    """.trimIndent()

    @Before
    fun setUp() {
        root = tmp.newFolder("workflows")
        assets = WorkflowAssetSync(root)
        packages = WorkflowPackageFiles(root)
    }

    @Test
    fun `export then import keeps content and assets`() {
        assertTrue(assets.put("w1", "shot.png", imageBytes))
        val zip = packages.export(
            "w1",
            WorkflowPackageContent(
                name = "每日签到",
                description = "每天一次",
                nodes = listOf(WorkflowPackageNode("开始", 0, markdown))
            )
        )

        val entries = readZip(zip)
        assertTrue(entries.containsKey("manifest.json"))
        assertTrue(entries.containsKey("nodes/00.md"))
        assertArrayEquals(imageBytes, entries.getValue("assets/shot.png"))
        val exportedMarkdown = entries.getValue("nodes/00.md").toString(Charsets.UTF_8)
        assertTrue(exportedMarkdown.contains("(../assets/shot.png)"))
        assertFalse(exportedMarkdown.contains("lingji://img/"))

        val imported = packages.import(zip, "w2")
        assertEquals("每日签到", imported.name)
        assertEquals("每天一次", imported.description)
        assertEquals(1, imported.nodes.size)
        assertEquals("开始", imported.nodes[0].name)
        assertEquals(0, imported.nodes[0].order)
        assertEquals(markdown, imported.nodes[0].markdown)
        assertTrue(imported.missingAssets.isEmpty())
        assertArrayEquals(imageBytes, File(root, "w2/assets/shot.png").readBytes())
    }

    @Test
    fun `missing local asset degrades on export instead of writing a broken ref`() {
        val zip = packages.export(
            "w1",
            WorkflowPackageContent("缺图", "", listOf(WorkflowPackageNode("A", 0, markdown)))
        )
        val exported = readZip(zip).getValue("nodes/00.md").toString(Charsets.UTF_8)
        assertFalse(exported.contains("lingji://img/"))
        assertFalse(exported.contains("assets/shot.png"))
        assertTrue(exported.contains("首页"))
    }

    @Test
    fun `missing asset in package keeps ref and reports it`() {
        val zip = zipOf(
            "manifest.json" to """
                {"format":"lingji.workflow","formatVersion":1,
                 "workflow":{"name":"缺图包","description":""},
                 "nodes":[{"file":"nodes/00.md","name":"A","order":0}],
                 "assets":[]}
            """.trimIndent(),
            "nodes/00.md" to "#描述\n![图](../assets/gone.png)\n#代理者\n手机操作\n" +
                "#操作与结束条件\n点击\n#下个节点名称\n结束"
        )

        val imported = packages.import(zip, "w3")
        assertTrue(imported.nodes[0].markdown.contains("lingji://img/gone.png"))
        assertEquals(listOf("gone.png"), imported.missingAssets)
    }

    @Test
    fun `export bundles sub workflow and import rewrites reference and assets`() {
        assertTrue(assets.put("w1", "shot.png", imageBytes))
        assertTrue(assets.put("child-old", "sub.png", imageBytes))
        val parent = """
            #描述
            调用子流程
            #代理者
            子工作流
            #子工作流
            child-old|子流程
            #操作与结束条件
            执行
            #下个节点名称
            结束
        """.trimIndent()
        val child = """
            #描述
            子流程内容
            ![图](lingji://img/sub.png)
            #代理者
            手机操作
            #操作与结束条件
            完成
            #下个节点名称
            结束
        """.trimIndent()
        val zip = packages.export(
            "w1",
            WorkflowPackageContent(
                name = "父流程", description = "", id = "w1",
                nodes = listOf(WorkflowPackageNode("调用", 0, parent)),
                subWorkflows = listOf(WorkflowPackageWorkflow("child-old", "子流程", "",
                    listOf(WorkflowPackageNode("子节点", 0, child))))
            )
        )
        val entries = readZip(zip)
        assertTrue(entries.containsKey("sub/00/nodes/00.md"))
        assertArrayEquals(imageBytes, entries.getValue("sub/00/assets/sub.png"))

        val imported = packages.import(zip, "w2")
        val sub = imported.subWorkflows.single()
        assertEquals("子流程", sub.name)
        assertEquals(listOf("子节点"), sub.nodes.map { it.name })
        val ref = WorkflowMarkdown.parse(imported.nodes.single().markdown).subWorkflow!!
        assertEquals(sub.id, ref.workflowId)
        assertTrue(imported.missingSubWorkflows.isEmpty())
        assertArrayEquals(imageBytes, File(root, "${sub.id}/assets/sub.png").readBytes())
    }

    @Test
    fun `referenced sub workflow absent from package is reported`() {
        val parent = "#描述\n调用\n#代理者\n子工作流\n#子工作流\nmissing-id|未随包\n" +
            "#操作与结束条件\n执行\n#下个节点名称\n结束"
        val zip = zipOf(
            "manifest.json" to """
                {"format":"lingji.workflow","formatVersion":2,
                 "workflow":{"name":"父","description":""},
                 "nodes":[{"file":"nodes/00.md","name":"调用","order":0}],
                 "assets":[],"subWorkflows":[]}
            """.trimIndent(),
            "nodes/00.md" to parent
        )
        val imported = packages.import(zip, "w3")
        assertEquals(listOf("未随包"), imported.missingSubWorkflows)
        assertTrue(imported.subWorkflows.isEmpty())
    }

    @Test
    fun `package without manifest is rejected`() {
        try {
            packages.import(zipOf("nodes/00.md" to "#描述\nx"), "w4")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("manifest"))
        }
    }

    @Test
    fun `node order is preserved by manifest`() {
        val zip = zipOf(
            "manifest.json" to """
                {"format":"lingji.workflow","formatVersion":1,
                 "workflow":{"name":"顺序","description":""},
                 "nodes":[{"file":"nodes/b.md","name":"B","order":1},
                          {"file":"nodes/a.md","name":"A","order":0}],
                 "assets":[]}
            """.trimIndent(),
            "nodes/a.md" to "#描述\nA",
            "nodes/b.md" to "#描述\nB"
        )
        val imported = packages.import(zip, "w5")
        assertEquals(listOf("A", "B"), imported.nodes.map { it.name })
    }

    private fun readZip(bytes: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) out[entry.name] = zip.readBytes()
            }
        }
        return out
    }

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
