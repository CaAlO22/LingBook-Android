package com.lingji.app.data.workflow

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.agent.workflow.WorkflowReferences
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 一个节点在导出包 / 导入结果中的内容。 */
data class WorkflowPackageNode(
    val name: String,
    val order: Int,
    val markdown: String
)

/** 包内的子工作流快照（导出时附带，导入时重新分配 id）。 */
data class WorkflowPackageWorkflow(
    val id: String = "",
    val name: String,
    val description: String,
    val nodes: List<WorkflowPackageNode>
)

/** 导出的工作流内容（id 仅用于导入时重建子流程引用）。 */
data class WorkflowPackageContent(
    val name: String,
    val description: String,
    val nodes: List<WorkflowPackageNode>,
    val id: String = "",
    /** 主工作流直接或间接引用到的子工作流，随包携带，避免导入后引用悬空。 */
    val subWorkflows: List<WorkflowPackageWorkflow> = emptyList()
)

/** 导入后的一个工作流；assignedId 由导入端分配，供写库使用。 */
data class WorkflowImportedWorkflow(
    val id: String,
    val name: String,
    val description: String,
    val nodes: List<WorkflowPackageNode>
)

/** 导入结果：markdown 已改写回 `lingji://img/...`，缺失资产仅记录不阻断。 */
data class WorkflowImportContent(
    val name: String,
    val description: String,
    val nodes: List<WorkflowPackageNode>,
    val missingAssets: List<String>,
    /** 随包导入的子工作流（引用 id 已改写为新 id）。 */
    val subWorkflows: List<WorkflowImportedWorkflow> = emptyList(),
    /** 引用了包内未携带的工作流：保留引用但提示用户补齐。 */
    val missingSubWorkflows: List<String> = emptyList()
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
        val assets: List<ManifestAsset>? = null,
        val subWorkflows: List<ManifestSubWorkflow>? = null
    )

    private data class ManifestWorkflow(
        val id: String? = null,
        val name: String? = null,
        val description: String? = null
    )

    private data class ManifestSubWorkflow(
        val id: String? = null,
        val name: String? = null,
        val description: String? = null,
        val nodes: List<ManifestNode>? = null,
        val assets: List<ManifestAsset>? = null
    )

    private data class ManifestNode(val file: String? = null, val name: String? = null, val order: Int = 0)

    private data class ManifestAsset(val file: String? = null, val mime: String? = null)

    companion object {
        const val FORMAT = "lingji.workflow"
        const val FORMAT_VERSION = 1
        const val FORMAT_VERSION_SUB = 2
        const val MANIFEST_FILE = "manifest.json"
        const val NODES_DIR = "nodes"
        const val ASSETS_DIR = "assets"
        const val SUB_DIR = "sub"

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
        val nodeFiles = mutableListOf<Pair<String, String>>() // entry name to markdown
        val mainAssets = linkedSetOf<String>()
        val mainNodes = manifestNodes(
            workflowId, content.nodes, NODES_DIR, mainAssets, nodeFiles
        )

        val subEntries = mutableListOf<SubExport>()
        content.subWorkflows.forEachIndexed { index, sub ->
            val prefix = "$SUB_DIR/${index.toString().padStart(2, '0')}"
            val assets = linkedSetOf<String>()
            val nodes = manifestNodes(sub.id, sub.nodes, "$prefix/$NODES_DIR", assets, nodeFiles)
            subEntries += SubExport(sub, prefix, nodes, assets)
        }

        val manifest = JsonObject().apply {
            addProperty("format", FORMAT)
            addProperty(
                "formatVersion",
                if (content.subWorkflows.isEmpty()) FORMAT_VERSION else FORMAT_VERSION_SUB
            )
            addProperty("exportedAt", System.currentTimeMillis())
            add("workflow", JsonObject().apply {
                if (content.id.isNotBlank()) addProperty("id", content.id)
                addProperty("name", content.name)
                addProperty("description", content.description)
            })
            add("nodes", gson.toJsonTree(mainNodes))
            add("assets", gson.toJsonTree(assetObjects(mainAssets, ASSETS_DIR)))
            if (subEntries.isNotEmpty()) {
                add("subWorkflows", gson.toJsonTree(subEntries.map { entry ->
                    JsonObject().apply {
                        if (entry.workflow.id.isNotBlank()) addProperty("id", entry.workflow.id)
                        addProperty("name", entry.workflow.name)
                        addProperty("description", entry.workflow.description)
                        add("nodes", gson.toJsonTree(entry.nodes))
                        add("assets", gson.toJsonTree(assetObjects(entry.assets, "${entry.prefix}/$ASSETS_DIR")))
                    }
                }))
            }
        }

        ZipOutputStream(out).use { zip ->
            putEntry(zip, MANIFEST_FILE, gson.toJson(manifest).toByteArray(Charsets.UTF_8))
            nodeFiles.forEach { (entry, markdown) ->
                putEntry(zip, entry, markdown.toByteArray(Charsets.UTF_8))
            }
            mainAssets.sorted().forEach { name ->
                assets.read(workflowId, name)?.let { putEntry(zip, "$ASSETS_DIR/$name", it) }
            }
            subEntries.forEach { entry ->
                entry.assets.sorted().forEach { name ->
                    assets.read(entry.workflow.id, name)
                        ?.let { putEntry(zip, "${entry.prefix}/$ASSETS_DIR/$name", it) }
                }
            }
        }
        return out.toByteArray()
    }

    private data class SubExport(
        val workflow: WorkflowPackageWorkflow,
        val prefix: String,
        val nodes: List<JsonObject>,
        val assets: Set<String>
    )

    private fun manifestNodes(
        workflowId: String,
        nodes: List<WorkflowPackageNode>,
        nodesPrefix: String,
        assetsOut: MutableSet<String>,
        filesOut: MutableList<Pair<String, String>>
    ): List<JsonObject> = nodes.sortedBy { it.order }.mapIndexed { index, node ->
        val entry = "$nodesPrefix/${index.toString().padStart(2, '0')}.md"
        val markdown = rewriteForExport(workflowId, node.markdown, assetsOut)
        filesOut += entry to markdown
        JsonObject().apply {
            addProperty("file", entry)
            addProperty("name", node.name)
            addProperty("order", node.order)
        }
    }

    private fun assetObjects(names: Set<String>, prefix: String): List<JsonObject> =
        names.sorted().map { name ->
            JsonObject().apply {
                addProperty("file", "$prefix/$name")
                addProperty("mime", mimeFor(name))
            }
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
        if (manifest.formatVersion !in 1..FORMAT_VERSION_SUB) {
            throw IllegalArgumentException("不支持的包格式版本：${manifest.formatVersion}")
        }

        // 子流程在包内按 sub/<序号> 存放；导入时分配新 id 并同步改写引用
        val subPlans = manifest.subWorkflows.orEmpty().mapIndexed { index, sub ->
            SubPlan(
                oldId = sub.id.orEmpty(),
                newId = UUID.randomUUID().toString(),
                name = sub.name.orEmpty().trim(),
                description = sub.description.orEmpty().trim(),
                prefix = "$SUB_DIR/${index.toString().padStart(2, '0')}",
                nodes = sub.nodes.orEmpty(),
                assets = sub.assets.orEmpty()
            )
        }
        val mapping = buildMap {
            manifest.workflow?.id?.takeIf { it.isNotBlank() }?.let { put(it, targetWorkflowId) }
            subPlans.filter { it.oldId.isNotBlank() }.forEach { put(it.oldId, it.newId) }
        }
        val missing = linkedSetOf<String>()
        val missingSubs = linkedSetOf<String>()

        val mainAssets = importAssets(
            entries, manifest.assets.orEmpty(), ASSETS_DIR, targetWorkflowId
        )
        val mainNodes = importNodes(
            entries, manifest.nodes.orEmpty(), null, mapping, mainAssets, missing, ""
        )
        if (mainNodes.isEmpty()) throw IllegalArgumentException("压缩包里没有可导入的节点")

        val importedSubs = subPlans.map { plan ->
            val assetDir = "${plan.prefix}/$ASSETS_DIR"
            val written = importAssets(entries, plan.assets, assetDir, plan.newId)
            val nodes = importNodes(
                entries, plan.nodes, "${plan.prefix}/", mapping, written, missing, "${plan.name}/"
            )
            WorkflowImportedWorkflow(
                id = plan.newId,
                name = plan.name,
                description = plan.description,
                nodes = nodes.sortedBy { it.order }
            )
        }

        val includedIds = mapping.values.toSet()
        val includedNames = (listOf(manifest.workflow?.name.orEmpty()) + subPlans.map { it.name })
            .filter { it.isNotBlank() }
            .toSet()
        (mainNodes + importedSubs.flatMap { it.nodes }).forEach { node ->
            WorkflowMarkdown.parse(node.markdown).subWorkflow?.let { ref ->
                val knownId = ref.workflowId.isNotBlank() && ref.workflowId in includedIds
                val knownName = ref.name.isNotBlank() && includedNames.any { it.equals(ref.name, ignoreCase = true) }
                if (!knownId && !knownName) {
                    missingSubs += ref.name.ifBlank { ref.workflowId }
                }
            }
        }

        return WorkflowImportContent(
            name = manifest.workflow?.name.orEmpty().trim(),
            description = manifest.workflow?.description.orEmpty().trim(),
            nodes = mainNodes.sortedBy { it.order },
            missingAssets = missing.toList(),
            subWorkflows = importedSubs,
            missingSubWorkflows = missingSubs.toList()
        )
    }

    private data class SubPlan(
        val oldId: String,
        val newId: String,
        val name: String,
        val description: String,
        val prefix: String,
        val nodes: List<ManifestNode>,
        val assets: List<ManifestAsset>
    )

    /** 写入一个工作流的资产，返回实际落盘的文件名。 */
    private fun importAssets(
        entries: Map<String, ByteArray>,
        declared: List<ManifestAsset>,
        assetDir: String,
        targetWorkflowId: String
    ): Set<String> {
        val names = linkedSetOf<String>()
        declared.forEach { asset ->
            asset.file?.let { safeEntryName(it) }?.let { names += it }
        }
        entries.keys.filter { it.startsWith("$assetDir/") }.forEach { names += it }
        val written = linkedSetOf<String>()
        names.forEach { entry ->
            val name = entry.substringAfterLast('/')
            if (!WorkflowAssetSync.isSafeName(name)) return@forEach
            val bytes = entries[entry] ?: return@forEach
            if (assets.put(targetWorkflowId, name, bytes)) written += name
        }
        return written
    }

    /**
     * 导入节点：把包内图片路径改写回 lingji 引用，再把子流程 id 映射为新 id。
     * 缺资产只记录在 [missing]，不阻断导入。
     */
    private fun importNodes(
        entries: Map<String, ByteArray>,
        manifestNodes: List<ManifestNode>,
        requiredPrefix: String?,
        mapping: Map<String, String>,
        writtenAssets: Set<String>,
        missing: MutableSet<String>,
        label: String
    ): List<WorkflowPackageNode> {
        val nodes = mutableListOf<WorkflowPackageNode>()
        val seen = mutableSetOf<String>()
        manifestNodes.forEachIndexed { index, node ->
            val entry = node.file?.let { safeEntryName(it) } ?: return@forEachIndexed
            if (requiredPrefix != null && !entry.startsWith(requiredPrefix)) return@forEachIndexed
            if (!seen.add(entry)) return@forEachIndexed
            val markdown = entries[entry]?.toString(Charsets.UTF_8) ?: return@forEachIndexed
            val rewritten = WorkflowReferences.rewriteRefIds(rewriteForImport(markdown), mapping)
            nodes += WorkflowPackageNode(
                name = node.name.orEmpty().trim().ifBlank { "节点 ${index + 1}" },
                order = node.order,
                markdown = rewritten
            )
            LOCAL_REF.findAll(rewritten).forEach { match ->
                val name = match.groupValues[2].substringAfter("lingji://img/")
                if (name !in writtenAssets) missing += label + name
            }
        }
        return nodes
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
