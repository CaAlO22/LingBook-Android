package com.lingji.desktop.data.workflow

import com.google.gson.JsonParser
import com.lingji.core.sync.WorkflowAssetFiles
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkflowPackageTest {
    @TempDir
    lateinit var directory: File
    private val root get() = File(directory, "workflow_assets")
    private val packages get() = WorkflowPackageFiles(root)
    private val markdown = "#描述\n打开应用\n![首页](lingji://img/shot.png)\n#代理者\n手机操作\n#操作与结束条件\n点击\n#下个节点名称\n结束"

    @Test
    fun `export Android v1 manifest nodes and images and import into a new workflow`() {
        val image = workflowTestImage()
        val shared = WorkflowAssetFiles(root)
        assertTrue(shared.put("source", "shot.png", image))
        val content = WorkflowPackageContent("每日签到", "每天一次", listOf(
            WorkflowPackageNode("结束", 5, "结束"), WorkflowPackageNode("开始", 0, markdown)
        ))
        val bytes = packages.export("source", content)
        val entries = readZip(bytes)
        assertEquals(setOf("manifest.json", "nodes/00.md", "nodes/01.md", "assets/shot.png"), entries.keys)
        val manifest = JsonParser.parseString(entries.getValue("manifest.json").decodeToString()).asJsonObject
        assertEquals("lingji.workflow", manifest["format"].asString)
        assertEquals(1, manifest["formatVersion"].asInt)
        assertEquals("每日签到", manifest["workflow"].asJsonObject["name"].asString)
        assertEquals("image/png", manifest["assets"].asJsonArray[0].asJsonObject["mime"].asString)
        assertEquals("nodes/00.md", manifest["nodes"].asJsonArray[0].asJsonObject["file"].asString)
        assertEquals(markdown.replace("lingji://img/", "../assets/"), entries.getValue("nodes/00.md").decodeToString())
        val imported = packages.import(bytes, "copy")
        assertEquals(content.name, imported.name)
        assertEquals(content.description, imported.description)
        assertEquals(content.nodes.sortedBy { it.order }, imported.nodes)
        assertTrue(imported.missingAssets.isEmpty())
        assertContentEquals(image, shared.read("source", "shot.png"))
        assertContentEquals(image, shared.read("copy", "shot.png"))
    }

    @Test
    fun `Android shaped zip imports relative refs unlisted assets and ordered nodes`() {
        val manifest = """{"format":"lingji.workflow","formatVersion":1,"exportedAt":123,
            "workflow":{"name":"  手机工作流  ","description":"  说明  "},
            "nodes":[{"file":"nodes/01.md","name":"B","order":7},
                     {"file":"nodes/00.md","name":"A","order":-1}],
            "assets":[{"file":"assets/shot.png","mime":"image/png"}]}"""
        val image = workflowTestImage()
        val bytes = zipOf(
            "nodes/" to byteArrayOf(), "assets/" to byteArrayOf(),
            "manifest.json" to manifest.toByteArray(),
            "nodes/01.md" to "![图](assets/extra.png)".toByteArray(),
            "nodes/00.md" to "![图](../assets/shot.png)".toByteArray(),
            "assets/shot.png" to image, "assets/extra.png" to image
        )
        val stream = CountingInput(bytes)
        val imported = packages.import(stream, "android-copy")
        assertTrue(stream.closed)
        assertEquals("手机工作流", imported.name)
        assertEquals("说明", imported.description)
        assertEquals(listOf("A", "B"), imported.nodes.map { it.name })
        assertEquals(listOf(-1, 7), imported.nodes.map { it.order })
        assertEquals("![图](lingji://img/shot.png)", imported.nodes[0].markdown)
        assertEquals("![图](lingji://img/extra.png)", imported.nodes[1].markdown)
        assertTrue(imported.missingAssets.isEmpty())
        assertContentEquals(image, File(root, "android-copy/assets/extra.png").readBytes())
    }

    @Test
    fun `export bundles reachable sub workflow and import rewrites its reference and assets`() {
        val shared = WorkflowAssetFiles(root)
        val image = workflowTestImage()
        assertTrue(shared.put("source", "sub.png", image))
        assertTrue(shared.put("child-old", "sub.png", image))
        val parentMarkdown = "#描述\n调用子流程\n#代理者\n子工作流\n#子工作流\nchild-old|子流程\n#操作与结束条件\n执行\n#下个节点名称\n结束"
        val childNode = "#描述\n子流程内容\n![图](lingji://img/sub.png)\n#代理者\n手机操作\n#操作与结束条件\n完成\n#下个节点名称\n结束"
        val bytes = packages.export("source", WorkflowPackageContent(
            "父流程", "说明", listOf(WorkflowPackageNode("调用", 0, parentMarkdown)), id = "parent-old",
            subWorkflows = listOf(WorkflowPackageWorkflow("child-old", "子流程", "子说明",
                listOf(WorkflowPackageNode("子节点", 0, childNode))))
        ))
        val entries = readZip(bytes)
        assertEquals(setOf("manifest.json", "nodes/00.md", "sub/00/nodes/00.md", "sub/00/assets/sub.png"), entries.keys)
        val manifest = JsonParser.parseString(entries.getValue("manifest.json").decodeToString()).asJsonObject
        assertEquals(2, manifest["formatVersion"].asInt)
        assertEquals("子流程", manifest["subWorkflows"].asJsonArray[0].asJsonObject["name"].asString)

        val imported = packages.import(bytes, "copy")
        val sub = imported.subWorkflows.single()
        assertEquals("子流程", sub.name)
        assertEquals(listOf("子节点"), sub.nodes.map { it.name })
        val ref = com.lingji.agent.workflow.WorkflowMarkdown.parse(imported.nodes.single().markdown).subWorkflow!!
        assertEquals(sub.id, ref.workflowId)
        assertTrue(imported.missingSubWorkflows.isEmpty())
        assertContentEquals(image, File(root, "${sub.id}/assets/sub.png").readBytes())
    }

    @Test
    fun `sub workflow referenced but absent from the package is reported for manual completion`() {
        val parent = "#描述\n调用\n#代理者\n子工作流\n#子工作流\nmissing-id|未随包\n#操作与结束条件\n执行\n#下个节点名称\n结束"
        val json = """{"format":"lingji.workflow","formatVersion":2,"workflow":{"name":"父","description":""},
            "nodes":[{"file":"nodes/00.md","name":"调用","order":0}],"assets":[],"subWorkflows":[]}"""
        val imported = packages.import(simpleZip(parent, json), "copy")
        assertEquals(listOf("未随包"), imported.missingSubWorkflows)
        assertTrue(imported.subWorkflows.isEmpty())
    }

    @Test
    fun `missing asset is reported once and reference retained without deleting another workflow`() {
        assertTrue(WorkflowAssetFiles(root).put("existing", "gone.png", workflowTestImage()))
        val bytes = simpleZip("![图](../assets/gone.png) ![再用](assets/gone.png) ![](lingji://img/other.png)")
        val imported = packages.import(bytes, "missing")
        assertEquals(listOf("gone.png", "other.png"), imported.missingAssets)
        assertTrue(imported.nodes.single().markdown.contains("lingji://img/gone.png"))
        assertTrue(File(root, "existing/assets/gone.png").isFile)
        assertFalse(File(root, "missing/assets/gone.png").exists())
    }

    @Test
    fun `missing declared but unused asset is also reported`() {
        val manifest = manifest().replace("\"assets\":[]", "\"assets\":[{\"file\":\"assets/missing.png\",\"mime\":\"image/png\"}]")
        val imported = packages.import(zipOf("manifest.json" to manifest.toByteArray(), "nodes/00.md" to "文字".toByteArray()), "new")
        assertEquals(listOf("missing.png"), imported.missingAssets)
    }

    @Test
    fun `export missing or invalid image degrades to alt instead of a broken reference`() {
        assertTrue(WorkflowAssetFiles(root).put("source", "bad.png", byteArrayOf(1, 2, 3)))
        val bytes = packages.export("source", WorkflowPackageContent("缺图", "", listOf(
            WorkflowPackageNode("A", 0, "![首页](LINGJI://IMG/gone.png) ![](lingji://img/bad.png)")
        )))
        assertEquals("首页 〔图示缺失〕", readZip(bytes).getValue("nodes/00.md").decodeToString())
        assertTrue(File(root, "source/assets/bad.png").isFile)
    }

    @Test
    fun `legacy inline image stays compatible through zip round trip`() {
        val markdown = "![旧图片](${workflowTestDataUri()})"
        val bytes = packages.export("source", WorkflowPackageContent("旧版", "", listOf(WorkflowPackageNode("A", 0, markdown))))
        val result = packages.import(bytes, "new")
        assertEquals(markdown, result.nodes.single().markdown)
        assertTrue(result.missingAssets.isEmpty())
    }

    @Test
    fun `unknown format version missing manifest and invalid json fail without creating root`() {
        listOf(
            zipOf("nodes/00.md" to byteArrayOf(1)),
            zipOf("manifest.json" to "not-json".toByteArray()),
            simpleZip(manifest = manifest().replace("lingji.workflow", "unknown")),
            simpleZip(manifest = manifest().replace("\"formatVersion\":1", "\"formatVersion\":3")),
            simpleZip(manifest = manifest().replace("\"formatVersion\":1", "\"formatVersion\":1.5")),
            simpleZip(manifest = manifest().replace("\"formatVersion\":1", "\"formatVersion\":\"1\"")),
            byteArrayOf(1, 2, 3)
        ).forEach { bytes ->
            assertFailsWith<IllegalArgumentException> { packages.import(bytes, "new") }
            assertFalse(root.exists())
        }
    }

    @Test
    fun `all nodes must validate before any image is written`() {
        val good = """{"file":"nodes/00.md","name":"A","order":0}"""
        val cases = listOf(
            "[$good,{\"file\":\"nodes/missing.md\",\"name\":\"B\",\"order\":1}]",
            "[$good,$good]", "[]", "[null]",
            "[{\"file\":\"../escape.md\",\"name\":\"A\",\"order\":0}]",
            "[{\"file\":\"nodes/00.md\",\"name\":4,\"order\":0}]"
        )
        cases.forEach { nodes ->
            val bytes = zipOf(
                "assets/shot.png" to workflowTestImage(),
                "manifest.json" to manifest(nodes = nodes).toByteArray(),
                "nodes/00.md" to "ok".toByteArray()
            )
            assertFailsWith<IllegalArgumentException> { packages.import(bytes, "new") }
            assertFalse(root.exists())
        }
        val invalidUtf8 = zipOf("assets/shot.png" to workflowTestImage(), "manifest.json" to manifest().toByteArray(),
            "nodes/00.md" to byteArrayOf(0xc3.toByte(), 0x28))
        assertFailsWith<IllegalArgumentException> { packages.import(invalidUtf8, "new") }
        assertFalse(root.exists())
    }

    @Test
    fun `zip slip absolute backslash Windows devices and ambiguous entry names are rejected`() {
        listOf("../escape.png", "assets/../../escape.png", "/absolute.png", "C:/absolute.png", "C:relative.png",
            "\\\\host\\share\\x", "assets\\shot.png", "assets//shot.png", "./manifest.json", "assets/CON.png", "assets/shot.png.").forEach { path ->
            val bytes = zipOf("manifest.json" to manifest().toByteArray(), "nodes/00.md" to byteArrayOf(1), path to workflowTestImage())
            assertFailsWith<IllegalArgumentException>(path) { packages.import(bytes, "new") }
            assertFalse(root.exists())
        }
        assertFalse(File(directory, "escape.png").exists())
    }

    @Test
    fun `unsafe manifest paths are rejected even when zip entries are safe`() {
        listOf("../escape.png", "/assets/shot.png", "nodes/00.md", "assets/nested/shot.png").forEach { asset ->
            val json = manifest().replace("\"assets\":[]", "\"assets\":[{\"file\":\"$asset\",\"mime\":\"image/png\"}]")
            assertFailsWith<IllegalArgumentException> { packages.import(simpleZip(manifest = json), "new") }
            assertFalse(root.exists())
        }
    }

    @Test
    fun `duplicate entries and Windows case aliases are rejected rather than last write wins`() {
        val originals = zipOf("manifest.json" to manifest().toByteArray(), "nodes/00.md" to byteArrayOf(1),
            "nodes/01.md" to byteArrayOf(2))
        val duplicate = replaceAscii(originals, "nodes/01.md", "nodes/00.md")
        val error = assertFailsWith<IllegalArgumentException> { packages.import(duplicate, "new") }
        assertTrue(error.message.orEmpty().contains("重复"))
        val aliases = zipOf("manifest.json" to manifest().toByteArray(), "nodes/00.md" to byteArrayOf(1),
            "assets/shot.png" to workflowTestImage(), "assets/SHOT.png" to workflowTestImage())
        assertFailsWith<IllegalArgumentException> { packages.import(aliases, "new") }
        assertFalse(root.exists())
    }

    @Test
    fun `streaming decompression stops inside large entry at 64 MiB not after readBytes`() {
        val bytes = largeZip(listOf("padding.bin" to 70 * 1024 * 1024))
        val input = CountingInput(bytes)
        val error = assertFailsWith<IllegalArgumentException> { packages.import(input, "new") }
        assertTrue(error.message.orEmpty().contains("64 MiB"))
        assertTrue(input.bytesRead < bytes.size - 2048, "读取必须在解压完恶意条目之前停止")
        assertTrue(input.closed)
        assertFalse(root.exists())
    }

    @Test
    fun `total decompression limit covers multiple entries and counts ignored directory entries`() {
        val bytes = largeZip(listOf("one.bin" to 24 * 1024 * 1024, "two.bin" to 24 * 1024 * 1024, "three.bin" to 24 * 1024 * 1024))
        val error = assertFailsWith<IllegalArgumentException> { packages.import(bytes, "new") }
        assertTrue(error.message.orEmpty().contains("64 MiB"))
        assertFailsWith<IllegalArgumentException> { packages.import(zipOf("assets/" to byteArrayOf(1)), "new") }
        assertFalse(root.exists())
    }

    @Test
    fun `entry count includes directories and rejects 2001 before creating target`() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            repeat(2001) { index -> zip.putNextEntry(ZipEntry("dir$index/")); zip.closeEntry() }
        }
        val error = assertFailsWith<IllegalArgumentException> { packages.import(out.toByteArray(), "new") }
        assertTrue(error.message.orEmpty().contains("2000"))
        assertFalse(root.exists())
    }

    @Test
    fun `existing target directory including empty directories is never overwritten or removed`() {
        val shared = WorkflowAssetFiles(root)
        val original = workflowTestImage()
        assertTrue(shared.put("existing", "shot.png", original, 987654321L))
        val bytes = simpleZip("![图](../assets/shot.png)")
        assertFailsWith<IllegalArgumentException> { packages.import(bytes, "existing") }
        assertFailsWith<IllegalArgumentException> { packages.import(byteArrayOf(1, 2, 3), "existing") }
        assertContentEquals(original, shared.read("existing", "shot.png"))
        assertEquals(987654321L, shared.updatedAt("existing", "shot.png"))
        val empty = File(root, "empty").apply { mkdirs() }
        assertFailsWith<IllegalArgumentException> { packages.import(bytes, "empty") }
        assertTrue(empty.isDirectory)
        listOf("..", "../existing", "/absolute", "CON", "name.").forEach { id ->
            assertFailsWith<IllegalArgumentException> { packages.import(bytes, id) }
        }
    }

    @Test
    fun `untrusted imported images obey byte pixel and MIME limits before creating target`() {
        val tooLarge = largeZip(listOf("assets/shot.png" to (WorkflowImageData.MAX_BYTES + 1)))
        assertFailsWith<IllegalArgumentException> { packages.import(tooLarge, "new") }
        listOf(byteArrayOf(1, 2, 3), workflowTestHugePng()).forEach { image ->
            assertFailsWith<IllegalArgumentException> {
                packages.import(zipOf("manifest.json" to manifest().toByteArray(), "nodes/00.md" to byteArrayOf(1), "assets/shot.png" to image), "new")
            }
        }
        val wrongMime = manifest().replace("\"assets\":[]", "\"assets\":[{\"file\":\"assets/shot.png\",\"mime\":\"image/jpeg\"}]")
        assertFailsWith<IllegalArgumentException> { packages.import(simpleZip(manifest = wrongMime), "new") }
        assertFalse(root.exists())
    }

    @Test
    fun `truncated zip fails before creating any target assets`() {
        val bytes = simpleZip()
        assertFailsWith<Exception> { packages.import(bytes.copyOf(bytes.size / 2), "new") }
        assertFalse(root.exists())
    }

    @Test
    fun `disk write failure removes only new target including assets already written`() {
        val shared = WorkflowAssetFiles(root)
        val image = workflowTestImage()
        assertTrue(shared.put("existing", "shot.png", image))
        // NTFS/ext4 单个文件名上限 255；共享存储的 .<name>.part 临时名超过此上限。
        val longName = "x".repeat(251) + ".png"
        val bytes = zipOf(
            "manifest.json" to manifest().toByteArray(), "nodes/00.md" to "有效节点".toByteArray(),
            "assets/first.png" to image, "assets/$longName" to image
        )
        assertFailsWith<java.io.IOException> { packages.import(bytes, "failed") }
        assertFalse(File(root, "failed").exists())
        assertContentEquals(image, shared.read("existing", "shot.png"))
        assertEquals(listOf("existing"), root.listFiles()!!.map { it.name })
    }

    private fun manifest(nodes: String = """[{"file":"nodes/00.md","name":"A","order":0}]"""): String =
        """{"format":"lingji.workflow","formatVersion":1,"workflow":{"name":"导入","description":"说明"},"nodes":$nodes,"assets":[]}"""

    private fun simpleZip(markdown: String = "节点内容", manifest: String = manifest()): ByteArray =
        zipOf("manifest.json" to manifest.toByteArray(), "nodes/00.md" to markdown.toByteArray())

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
        }
    }.toByteArray()

    private fun readZip(bytes: ByteArray): Map<String, ByteArray> = linkedMapOf<String, ByteArray>().apply {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes())
            }
        }
    }

    private fun largeZip(entries: List<Pair<String, Int>>): ByteArray = ByteArrayOutputStream().also { out ->
        val buffer = ByteArray(16 * 1024)
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, length) ->
                zip.putNextEntry(ZipEntry(name))
                var remaining = length
                while (remaining > 0) {
                    val count = minOf(remaining, buffer.size)
                    zip.write(buffer, 0, count)
                    remaining -= count
                }
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun replaceAscii(bytes: ByteArray, before: String, after: String): ByteArray {
        require(before.length == after.length)
        val old = before.toByteArray(Charsets.US_ASCII)
        val new = after.toByteArray(Charsets.US_ASCII)
        return bytes.copyOf().apply {
            for (at in 0..size - old.size) {
                if (old.indices.all { this[at + it] == old[it] }) new.copyInto(this, at)
            }
        }
    }

    private class CountingInput(bytes: ByteArray) : FilterInputStream(ByteArrayInputStream(bytes)) {
        var bytesRead = 0
        var closed = false
        override fun read(): Int = `in`.read().also { if (it >= 0) bytesRead++ }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
            `in`.read(bytes, offset, length).also { if (it > 0) bytesRead += it }
        override fun close() { closed = true; super.close() }
    }
}
