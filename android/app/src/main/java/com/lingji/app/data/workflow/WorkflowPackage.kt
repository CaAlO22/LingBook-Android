package com.lingji.app.data.workflow

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 一个节点在导出包 / 导入结果中的内容。 */
data class WorkflowPackageNode(
    val name: String,
    val order: Int,
    val markdown: String
)

/** 导出的工作流内容（不含 id，id 由导入端决定）。 */
data class WorkflowPackageContent(
    val name: String,
    val description: String,
    val nodes: List<WorkflowPackageNode>
)

/** 导入结果：markdown 已改写回 `lingji://img/...`，缺失资产仅记录不阻断。 */
data class WorkflowImportContent(
    val name: String,
    val description: String,
    val nodes: List<WorkflowPackageNode>,
    val missingAssets: List<String>
)

/**
 * 单工作流压缩包（.zip）的自描述格式。
 *
 * 包结构：
 * ```
 * manifest.json                    格式标识、工作流名、节点文件与顺序、资产清单
 * nodes/00.md, nodes/01.md ...     每个节点一篇 markdown，图片引用写作 ../assets/<file>
 * assets/<file>                    图片原文件
 * ```
 * 本地 markdown 使用 `lingji://img/<file>`；导出时改写为相对路径，导入时再改写回来，
 * 因此包可以在解压后直接阅读，同时往返后引用仍指向同一资产。
 *
 * 纯 JVM 实现（无 Android API），可直接单测；所有失败都抛 [IllegalArgumentException]
 * 或 [java.io.IOException]，由调用方转成用户提示。
 */
class WorkflowPackageFiles(private val rootDir: File) {

    private val gson = Gson()
    private val assets = WorkflowAssetSync(rootDir)

    /** manifest 结构；字段缺省为 null，便于给出明确错误。 */
    private data class Manifest(
        val format: String? = null,
        val formatVersion: Int = 0,
        val exportedAt: Long = 0,
        val workflow: ManifestWorkflow? = null,
        val nodes: List<ManifestNode>? = null,
        val assets: List<ManifestAsset>? = null
    )

    private data class ManifestWorkflow(val name: String? = null, val description: String? = null)

    private data class ManifestNode(val file: String? = null, val name: String? = null, val order: Int = 0)

    private data class ManifestAsset(val file: String? = null, val mime: String? = null)

    companion object {
        const val FORMAT = "lingji.workflow"
        const val FORMAT_VERSION = 1
        const val MANIFEST_FILE = "manifest.json"
        const val NODES_DIR = "nodes"
        const val ASSETS_DIR = "assets"

        private const val MAX_ENTRIES = 2_000
        private const val MAX_TOTAL_BYTES = 64L * 1024 * 1024

        private val LOCAL_REF = Regex(
            """!\[([^\]]*)]\((lingji://img/[^)\s]+)\)""",
            RegexOption.IGNORE_CASE
        )

        /** 包内引用：`../assets/x.png` 或 `assets/x.png`。 */
        private val PACKAGE_REF = Regex(
            """!\[([^\]]*)]\(((?:\.\./)?assets/[^)\s]+)\)""",
            RegexOption.IGNORE_CASE
        )

        private val EXT_TO_MIME = mapOf(
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "png" to "image/png",
            "webp" to "image/webp",
            "gif" to "image/gif",
            "bmp" to "image/bmp"
        )

        private fun mimeFor(name: String): String =
            EXT_TO_MIME[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

        private fun safeEntryName(raw: String): String? {
            val name = raw.replace('\\', '/').trimStart('/')
            if (name.isEmpty()) return null
            val parts = name.split('/')
            if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
            return name
        }
    }

    // ── 导出 ──

    fun export(workflowId: String, content: WorkflowPackageContent): ByteArray {
        val out = ByteArrayOutputStream()
        val included = linkedSetOf<String>()
        val manifestNodes = mutableListOf<JsonObject>()
        val nodeFiles = mutableListOf<Pair<String, String>>() // entry name to markdown

        content.nodes.sortedBy { it.order }.forEachIndexed { index, node ->
            val entry = "$NODES_DIR/${index.toString().padStart(2, '0')}.md"
            val markdown = rewriteForExport(workflowId, node.markdown, included)
            nodeFiles += entry to markdown
            manifestNodes += JsonObject().apply {
                addProperty("file", entry)
                addProperty("name", node.name)
                addProperty("order", node.order)
            }
        }

        val manifest = JsonObject().apply {
            addProperty("format", FORMAT)
            addProperty("formatVersion", FORMAT_VERSION)
            addProperty("exportedAt", System.currentTimeMillis())
            add("workflow", JsonObject().apply {
                addProperty("name", content.name)
                addProperty("description", content.description)
            })
            add("nodes", gson.toJsonTree(manifestNodes))
            add("assets", gson.toJsonTree(included.sorted().map {
                JsonObject().apply {
                    addProperty("file", "$ASSETS_DIR/$it")
                    addProperty("mime", mimeFor(it))
                }
            }))
        }

        ZipOutputStream(out).use { zip ->
            putEntry(zip, MANIFEST_FILE, gson.toJson(manifest).toByteArray(Charsets.UTF_8))
            nodeFiles.forEach { (entry, markdown) ->
                putEntry(zip, entry, markdown.toByteArray(Charsets.UTF_8))
            }
            included.sorted().forEach { name ->
                val bytes = assets.read(workflowId, name) ?: return@forEach
                putEntry(zip, "$ASSETS_DIR/$name", bytes)
            }
        }
        return out.toByteArray()
    }

    /** 把 lingji 引用改写为包内相对路径；资产不存在时退化为 alt 文本（导出不生成坏引用）。 */
    private fun rewriteForExport(workflowId: String, markdown: String, included: MutableSet<String>): String {
        if (!markdown.contains("lingji://img/", ignoreCase = true)) return markdown
        return LOCAL_REF.replace(markdown) { match ->
            val alt = match.groupValues[1]
            val name = match.groupValues[2].substringAfter("lingji://img/")
            if (!WorkflowAssetSync.isSafeName(name) || assets.updatedAt(workflowId, name) == null) {
                alt.ifBlank { "〔图示缺失〕" }
            } else {
                included += name
                "![$alt](../$ASSETS_DIR/$name)"
            }
        }
    }

    // ── 导入 ──

    /**
     * 解包并落盘资产到 `rootDir/<targetWorkflowId>/assets/`。
     *
     * 引用失效 / 缺图不会让整包失败：markdown 仍改写为 `lingji://img/<name>`，
     * 由展示与执行层按既有规则降级；[WorkflowImportContent.missingAssets] 供 UI 提示。
     */
    fun import(zipBytes: ByteArray, targetWorkflowId: String): WorkflowImportContent {
        require(WorkflowAssetSync.isSafeWorkflowId(targetWorkflowId)) { "非法的工作流 id" }
        val entries = readEntries(zipBytes)

        val manifestBytes = entries[MANIFEST_FILE]
            ?: throw IllegalArgumentException("压缩包缺少 $MANIFEST_FILE，不是灵记工作流包")
        val manifest = runCatching { gson.fromJson(String(manifestBytes, Charsets.UTF_8), Manifest::class.java) }
            .getOrNull() ?: throw IllegalArgumentException("manifest.json 无法解析")
        if (manifest.format != FORMAT) throw IllegalArgumentException("不是灵记工作流包")
        if (manifest.formatVersion !in 1..FORMAT_VERSION) {
            throw IllegalArgumentException("不支持的包格式版本：${manifest.formatVersion}")
        }

        // 资产：优先按 manifest 清单，同时兜底写入所有 assets/ 下的条目
        val writtenAssets = linkedSetOf<String>()
        val assetNames = linkedSetOf<String>()
        manifest.assets.orEmpty().forEach { asset ->
            asset.file?.let { path -> safeEntryName(path) }?.let { assetNames += it }
        }
        entries.keys.filter { it.startsWith("$ASSETS_DIR/") }.forEach { assetNames += it }
        assetNames.forEach { entry ->
            val name = entry.substringAfterLast('/')
            if (!WorkflowAssetSync.isSafeName(name)) return@forEach
            val bytes = entries[entry] ?: return@forEach
            if (assets.put(targetWorkflowId, name, bytes)) writtenAssets += name
        }

        val importedNodes = mutableListOf<WorkflowPackageNode>()
        val seenFiles = mutableSetOf<String>()
        manifest.nodes.orEmpty().forEachIndexed { index, node ->
            val entry = node.file?.let { safeEntryName(it) } ?: return@forEachIndexed
            if (!seenFiles.add(entry)) return@forEachIndexed
            val markdown = entries[entry]?.toString(Charsets.UTF_8) ?: return@forEachIndexed
            importedNodes += WorkflowPackageNode(
                name = node.name.orEmpty().trim(),
                order = node.order,
                markdown = rewriteForImport(markdown)
            )
        }
        if (importedNodes.isEmpty()) throw IllegalArgumentException("压缩包里没有可导入的节点")

        val missing = linkedSetOf<String>()
        importedNodes.forEach { node ->
            LOCAL_REF.findAll(node.markdown).forEach { match ->
                val name = match.groupValues[2].substringAfter("lingji://img/")
                if (name !in writtenAssets) missing += name
            }
        }

        return WorkflowImportContent(
            name = manifest.workflow?.name.orEmpty().trim(),
            description = manifest.workflow?.description.orEmpty().trim(),
            nodes = importedNodes.sortedBy { it.order },
            missingAssets = missing.toList()
        )
    }

    /** 把包内相对引用改写回 lingji 引用；非法资产名降级为 alt 文本。 */
    private fun rewriteForImport(markdown: String): String {
        if (!markdown.contains("assets/", ignoreCase = true)) return markdown
        return PACKAGE_REF.replace(markdown) { match ->
            val alt = match.groupValues[1]
            val name = match.groupValues[2].substringAfterLast('/')
            if (WorkflowAssetSync.isSafeName(name)) {
                "![$alt](lingji://img/$name)"
            } else {
                alt.ifBlank { "〔图示缺失〕" }
            }
        }
    }

    private fun readEntries(zipBytes: ByteArray): Map<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            var count = 0
            while (true) {
                val entry: ZipEntry = zip.nextEntry ?: break
                if (++count > MAX_ENTRIES) throw IllegalArgumentException("压缩包条目过多")
                if (entry.isDirectory) continue
                val name = safeEntryName(entry.name) ?: continue
                val bytes = zip.readBytes()
                total += bytes.size
                if (total > MAX_TOTAL_BYTES) throw IllegalArgumentException("压缩包过大（超过 64 MB）")
                entries[name] = bytes
            }
        }
        return entries
    }

    private fun putEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }
}
