package com.lingji.desktop.data.workflow

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.agent.workflow.WorkflowReferences
import com.lingji.core.sync.WorkflowAssetFiles
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class WorkflowPackageNode(val name: String, val order: Int, val markdown: String)

data class WorkflowPackageWorkflow(
    val id: String = "",
    val name: String,
    val description: String,
    val nodes: List<WorkflowPackageNode>
)

data class WorkflowPackageContent(
    val name: String,
    val description: String,
    val nodes: List<WorkflowPackageNode>,
    val id: String = "",
    val subWorkflows: List<WorkflowPackageWorkflow> = emptyList()
)

data class WorkflowImportedWorkflow(
    val id: String,
    val name: String,
    val description: String,
    val nodes: List<WorkflowPackageNode>
)

data class WorkflowImportContent(
    val name: String,
    val description: String,
    val nodes: List<WorkflowPackageNode>,
    val missingAssets: List<String>,
    val subWorkflows: List<WorkflowImportedWorkflow> = emptyList(),
    val missingSubWorkflows: List<String> = emptyList()
)

/** Android 的 lingji.workflow v1 ZIP。导入是复制，不是同步恢复，目标 id 必须尚未存在。 */
class WorkflowPackageFiles(private val rootDir: File) {
    private val gson = Gson()
    private val assets = WorkflowAssetFiles(rootDir)
    private val desktopAssets = DesktopWorkflowAssets(rootDir)

    fun export(workflowId: String, content: WorkflowPackageContent): ByteArray {
        WorkflowAssetPaths.workflowDir(rootDir, workflowId)
        require(content.nodes.isNotEmpty()) { "没有可导出的节点" }
        var total = 0L
        fun account(bytes: ByteArray) {
            total += bytes.size
            require(total <= MAX_TOTAL_BYTES) { "压缩包解压内容超过 64 MiB" }
        }
        var entryCount = 0
        fun accountEntry() {
            require(++entryCount <= MAX_ENTRIES) { "压缩包条目过多" }
        }

        data class Encoded(
            val manifestNodes: JsonArray,
            val files: Map<String, ByteArray>,
            val assets: Map<String, ByteArray>
        )

        fun encode(
            sourceId: String,
            nodes: List<WorkflowPackageNode>,
            nodesPrefix: String
        ): Encoded {
            val included = linkedMapOf<String, ByteArray>()
            val unavailable = mutableSetOf<String>()
            val files = linkedMapOf<String, ByteArray>()
            val manifestNodes = JsonArray()
            nodes.sortedBy { it.order }.forEachIndexed { index, node ->
                accountEntry()
                val path = "$nodesPrefix/${index.toString().padStart(2, '0')}.md"
                val markdown = DesktopWorkflowAssets.LOCAL_IMAGE.replace(node.markdown) { match ->
                    val alt = match.groupValues[1]
                    val name = DesktopWorkflowAssets.fileNameOf(match.groupValues[2])
                    if (name != null && name !in included && name !in unavailable) {
                        val bytes = desktopAssets.readAssetBytes(sourceId, name)
                        if (bytes == null) unavailable += name else {
                            account(bytes)
                            included[name] = bytes
                        }
                    }
                    if (name != null && name in included) "![$alt](../$ASSETS_DIR/$name)"
                    else alt.ifBlank { "〔图示缺失〕" }
                }
                files[path] = markdown.toByteArray(Charsets.UTF_8).also(::account)
                manifestNodes.add(JsonObject().apply {
                    addProperty("file", path)
                    addProperty("name", node.name)
                    addProperty("order", node.order)
                })
            }
            require(included.keys.map { it.lowercase(Locale.ROOT) }.toSet().size == included.size) {
                "资产名称大小写冲突"
            }
            return Encoded(manifestNodes, files, included)
        }

        fun assetsJson(assets: Map<String, ByteArray>, prefix: String) = JsonArray().apply {
            assets.keys.sorted().forEach { name ->
                add(JsonObject().apply {
                    addProperty("file", "$prefix/$name")
                    addProperty("mime", WorkflowImageData.mimeForName(name))
                })
            }
        }

        val main = encode(workflowId, content.nodes, NODES_DIR)
        val subExports = content.subWorkflows.mapIndexed { index, sub ->
            val prefix = "$SUB_DIR/${index.toString().padStart(2, '0')}"
            Triple(sub, prefix, encode(sub.id, sub.nodes, "$prefix/$NODES_DIR"))
        }

        entryCount += 1 // manifest
        val manifest = JsonObject().apply {
            addProperty("format", FORMAT)
            addProperty(
                "formatVersion",
                if (subExports.isEmpty()) FORMAT_VERSION else FORMAT_VERSION_SUB
            )
            addProperty("exportedAt", System.currentTimeMillis())
            add("workflow", JsonObject().apply {
                if (content.id.isNotBlank()) addProperty("id", content.id)
                addProperty("name", content.name)
                addProperty("description", content.description)
            })
            add("nodes", main.manifestNodes)
            add("assets", assetsJson(main.assets, ASSETS_DIR))
            if (subExports.isNotEmpty()) {
                add("subWorkflows", JsonArray().apply {
                    subExports.forEach { (sub, prefix, encoded) ->
                        add(JsonObject().apply {
                            if (sub.id.isNotBlank()) addProperty("id", sub.id)
                            addProperty("name", sub.name)
                            addProperty("description", sub.description)
                            add("nodes", encoded.manifestNodes)
                            add("assets", assetsJson(encoded.assets, "$prefix/$ASSETS_DIR"))
                        })
                    }
                })
            }
        }
        val manifestBytes = gson.toJson(manifest).toByteArray(Charsets.UTF_8).also(::account)
        entryCount += main.files.size + main.assets.size
        subExports.forEach { (_, _, encoded) -> entryCount += encoded.files.size + encoded.assets.size }
        require(entryCount <= MAX_ENTRIES) { "压缩包条目过多" }

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            putEntry(zip, MANIFEST_FILE, manifestBytes)
            main.files.forEach { (name, bytes) -> putEntry(zip, name, bytes) }
            main.assets.toSortedMap().forEach { (name, bytes) -> putEntry(zip, "$ASSETS_DIR/$name", bytes) }
            subExports.forEach { (_, prefix, encoded) ->
                encoded.files.forEach { (name, bytes) -> putEntry(zip, name, bytes) }
                encoded.assets.toSortedMap().forEach { (name, bytes) ->
                    putEntry(zip, "$prefix/$ASSETS_DIR/$name", bytes)
                }
            }
        }
        return out.toByteArray()
    }

    fun import(zipBytes: ByteArray, targetWorkflowId: String): WorkflowImportContent {
        require(zipBytes.size.toLong() <= MAX_ARCHIVE_BYTES) { "压缩输入超过 72 MiB" }
        return import(ByteArrayInputStream(zipBytes), targetWorkflowId)
    }

    /** 流式读取并关闭输入；解压中逐块计数。全部节点/资产校验完成后才创建新目录。 */
    fun import(input: InputStream, targetWorkflowId: String): WorkflowImportContent = input.use {
        val target = WorkflowAssetPaths.workflowDir(rootDir, targetWorkflowId)
        require(!WorkflowAssetPaths.exists(target)) { "目标工作流目录已存在，导入必须使用新的 id" }
        val entries = readEntries(it)
        val manifestBytes = entries[MANIFEST_FILE]
            ?: throw IllegalArgumentException("压缩包缺少 $MANIFEST_FILE，不是灵记工作流包")
        val manifest = try {
            JsonParser.parseString(utf8(manifestBytes)).asObject("manifest.json")
        } catch (failure: Exception) {
            throw IllegalArgumentException("manifest.json 无法解析", failure)
        }
        require(manifest.text("format") == FORMAT) { "不是灵记工作流包" }
        val version = manifest.integer("formatVersion")
        require(version in FORMAT_VERSION..FORMAT_VERSION_SUB) { "不支持的包格式版本" }
        val workflow = manifest.get("workflow").asObject("workflow")
        val name = workflow.text("name").trim()
        val description = workflow.optionalText("description").trim()

        data class SubSpec(
            val oldId: String,
            val newId: String,
            val prefix: String,
            val name: String,
            val description: String,
            val nodes: JsonArray,
            val assets: JsonArray
        )

        val subs = manifest.optionalArray("subWorkflows").mapIndexed { index, element ->
            val sub = element.asObject("subWorkflow")
            val prefix = "$SUB_DIR/${index.toString().padStart(2, '0')}"
            SubSpec(
                oldId = sub.optionalText("id"),
                newId = UUID.randomUUID().toString(),
                prefix = prefix,
                name = sub.optionalText("name").trim().ifBlank { "子工作流 ${index + 1}" },
                description = sub.optionalText("description").trim(),
                nodes = sub.optionalArray("nodes"),
                assets = sub.optionalArray("assets")
            )
        }
        val mapping = linkedMapOf<String, String>()
        workflow.optionalText("id").takeIf { it.isNotBlank() }?.let { mapping[it] = targetWorkflowId }
        subs.filter { it.oldId.isNotBlank() }.forEach { mapping[it.oldId] = it.newId }

        val mainStage = parseStage(
            targetWorkflowId, name, description,
            manifest.array("nodes"), manifest.optionalArray("assets"),
            NODES_DIR, ASSETS_DIR, entries, mapping
        )
        require(mainStage.nodes.isNotEmpty()) { "压缩包里没有可导入的节点" }
        val subStages = subs.map { sub ->
            val stage = parseStage(
                sub.newId, sub.name, sub.description,
                sub.nodes, sub.assets,
                "${sub.prefix}/$NODES_DIR", "${sub.prefix}/$ASSETS_DIR", entries, mapping
            )
            require(stage.nodes.isNotEmpty()) { "子工作流「${sub.name}」没有节点" }
            stage
        }

        // 引用指向未随包携带的工作流：保留引用，但明确回报给调用方提示补齐
        val includedIds = mapping.values.toSet()
        val includedNames = (listOf(name) + subs.map { it.name }).filter { it.isNotBlank() }.toSet()
        val missingSubs = linkedSetOf<String>()
        (mainStage.nodes + subStages.flatMap { it.nodes }).forEach { node ->
            WorkflowMarkdown.parse(node.markdown).subWorkflow?.let { ref ->
                val knownId = ref.workflowId.isNotBlank() && ref.workflowId in includedIds
                val knownName = ref.name.isNotBlank() &&
                    includedNames.any { it.equals(ref.name, ignoreCase = true) }
                if (!knownId && !knownName) missingSubs += ref.name.ifBlank { ref.workflowId }
            }
        }

        // 所有目录都确认不存在后才落盘；失败只清理本次创建的目录
        val stages = listOf(mainStage) + subStages
        val targets = stages.map { WorkflowAssetPaths.workflowDir(rootDir, it.id) }
        targets.forEach { require(!WorkflowAssetPaths.exists(it)) { "目标工作流目录已存在，导入必须使用新的 id" } }
        val created = mutableListOf<File>()
        try {
            Files.createDirectories(rootDir.toPath())
            stages.forEach { stage ->
                val dir = WorkflowAssetPaths.workflowDir(rootDir, stage.id)
                Files.createDirectory(dir.toPath())
                created += dir
                stage.assets.forEach { (assetName, bytes) ->
                    if (!assets.put(stage.id, assetName, bytes)) throw IOException("资产写入失败：$assetName")
                }
            }
        } catch (failure: Exception) {
            created.asReversed().forEach { dir ->
                try {
                    if (!dir.deleteRecursively()) failure.addSuppressed(IOException("无法清理导入目录：$dir"))
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }

        WorkflowImportContent(
            name = name,
            description = description,
            nodes = mainStage.nodes,
            missingAssets = mainStage.missing.toList(),
            subWorkflows = subStages.map {
                WorkflowImportedWorkflow(it.id, it.name, it.description, it.nodes)
            },
            missingSubWorkflows = missingSubs.toList()
        )
    }

    private data class Stage(
        val id: String,
        val name: String,
        val description: String,
        val nodes: List<WorkflowPackageNode>,
        val assets: Map<String, ByteArray>,
        val missing: Set<String>
    )

    /** 解析一个工作流（主流程或子流程）的节点与资产；只校验，不落盘。 */
    private fun parseStage(
        newId: String,
        name: String,
        description: String,
        nodeSpecs: JsonArray,
        assetSpecs: JsonArray,
        nodesPrefix: String,
        assetPrefix: String,
        entries: Map<String, ByteArray>,
        mapping: Map<String, String>
    ): Stage {
        val seenNodes = mutableSetOf<String>()
        val nodes = nodeSpecs.map { element ->
            val node = element.asObject("node")
            val path = safeEntryName(node.text("file"), false)
            require(path.startsWith("$nodesPrefix/") && path.endsWith(".md")) { "非法节点文件：$path" }
            require(seenNodes.add(path.lowercase(Locale.ROOT))) { "重复的节点文件：$path" }
            val bytes = entries[path] ?: throw IllegalArgumentException("缺少节点文件：$path")
            WorkflowPackageNode(
                name = node.text("name").trim(),
                order = node.integer("order"),
                markdown = WorkflowReferences.rewriteRefIds(rewriteForImport(utf8(bytes)), mapping)
            )
        }.sortedBy { node -> node.order }

        val wantedAssets = linkedMapOf<String, String?>()
        val declared = mutableSetOf<String>()
        val missing = linkedSetOf<String>()
        assetSpecs.forEach { element ->
            val asset = element.asObject("asset")
            val path = assetPath(asset.text("file"), assetPrefix)
            require(declared.add(path.lowercase(Locale.ROOT))) { "重复的资产声明：$path" }
            val mime = WorkflowImageData.normalizedMime(asset.text("mime"))
                ?: throw IllegalArgumentException("不支持的图片 MIME")
            require(WorkflowImageData.mimeForName(path) == mime) { "资产扩展名与 MIME 不符" }
            wantedAssets[path] = mime
        }
        // 对齐 Android：assets 下未列入 manifest 的图片也导入
        entries.keys.filter { path -> path.startsWith("$assetPrefix/") }.forEach { path ->
            wantedAssets.putIfAbsent(assetPath(path, assetPrefix), null)
        }
        val assetBytes = linkedMapOf<String, ByteArray>()
        wantedAssets.forEach { (path, declaredMime) ->
            val assetName = path.substringAfterLast('/')
            val bytes = entries[path]
            if (bytes == null) missing += assetName else {
                val mime = declaredMime ?: WorkflowImageData.mimeForName(assetName)
                    ?: throw IllegalArgumentException("不支持的图片格式：$assetName")
                WorkflowImageData.validate(bytes, mime)
                assetBytes[assetName] = bytes
            }
        }
        nodes.forEach { node ->
            DesktopWorkflowAssets.LOCAL_IMAGE.findAll(node.markdown).forEach { match ->
                val refName = match.groupValues[2].substring(DesktopWorkflowAssets.ASSET_SCHEME.length)
                if (refName !in assetBytes) missing += refName
            }
        }
        return Stage(newId, name, description, nodes, assetBytes, missing)
    }

    private fun readEntries(input: InputStream): Map<String, ByteArray> {
        val entries = linkedMapOf<String, ByteArray>()
        val seen = mutableSetOf<String>()
        var total = 0L
        var count = 0
        ZipInputStream(ArchiveInputStream(input)).use { zip ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++count <= MAX_ENTRIES) { "压缩包条目过多（超过 2000）" }
                val name = safeEntryName(entry.name, entry.isDirectory)
                require(seen.add(name.lowercase(Locale.ROOT))) { "重复的 ZIP 条目：$name" }
                val out = ByteArrayOutputStream()
                val entryLimit = if (isAssetEntry(name)) WorkflowImageData.MAX_BYTES.toLong() else MAX_TOTAL_BYTES
                while (true) {
                    val read = zip.read(buffer)
                    if (read < 0) break
                    total += read
                    require(total <= MAX_TOTAL_BYTES) { "压缩包解压内容超过 64 MiB" }
                    require(out.size().toLong() + read <= entryLimit) { "图片超过 20 MiB" }
                    require(!entry.isDirectory || read == 0) { "目录条目不能包含内容" }
                    out.write(buffer, 0, read)
                }
                if (!entry.isDirectory) entries[name] = out.toByteArray()
                zip.closeEntry()
            }
        }
        return entries
    }

    private fun rewriteForImport(markdown: String): String = PACKAGE_IMAGE.replace(markdown) { match ->
        val alt = match.groupValues[1]
        val raw = match.groupValues[2].removePrefix("../")
        val name = raw.substringAfter('/')
        if (WorkflowAssetPaths.safeName(name)) "![$alt](${DesktopWorkflowAssets.ASSET_SCHEME}$name)"
        else alt.ifBlank { "〔图示缺失〕" }
    }

    private fun assetPath(path: String, prefix: String = ASSETS_DIR): String {
        val safe = safeEntryName(path, false)
        require(safe.startsWith("$prefix/") && safe.count { it == '/' } == prefix.count { it == '/' } + 1) {
            "非法资产路径：$path"
        }
        return safe
    }

    /** 图片条目的体积上限按「任意层级的 assets/ 目录」判断，子流程的资产同样受限。 */
    private fun isAssetEntry(name: String): Boolean {
        val parts = name.split('/')
        return parts.size >= 2 && parts[parts.size - 2] == ASSETS_DIR
    }

    private fun safeEntryName(raw: String, directory: Boolean): String {
        // 不修正不可信路径：绝对路径、反斜杠、空段、..、盘符都直接拒绝。
        val name = if (directory) raw.removeSuffix("/") else raw
        require(name.isNotEmpty() && name.split('/').all(WorkflowAssetPaths::safeName)) { "非法 ZIP 路径：$raw" }
        return name
    }

    private fun utf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (failure: Exception) {
        throw IllegalArgumentException("节点或 manifest 不是有效的 UTF-8", failure)
    }

    private fun JsonElement?.asObject(label: String): JsonObject {
        require(this != null && isJsonObject) { "$label 必须是对象" }
        return asJsonObject
    }

    private fun JsonObject.text(key: String): String {
        val value = get(key)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) { "缺少或无效的 $key" }
        return value.asString
    }

    private fun JsonObject.optionalText(key: String): String =
        if (get(key) == null || get(key).isJsonNull) "" else text(key)

    private fun JsonObject.integer(key: String): Int {
        val value = get(key)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "缺少或无效的 $key" }
        return value.asString.toIntOrNull() ?: throw IllegalArgumentException("无效的整数 $key")
    }

    private fun JsonObject.array(key: String): JsonArray {
        val value = get(key)
        require(value != null && value.isJsonArray) { "缺少或无效的 $key" }
        return value.asJsonArray
    }

    private fun JsonObject.optionalArray(key: String): JsonArray =
        if (get(key) == null || get(key).isJsonNull) JsonArray() else array(key)

    private fun putEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private class ArchiveInputStream(input: InputStream) : FilterInputStream(input) {
        private var total = 0L
        override fun read(): Int = super.read().also { if (it >= 0) account(1) }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
            `in`.read(bytes, offset, length).also { if (it > 0) account(it) }

        private fun account(count: Int) {
            total += count
            require(total <= MAX_ARCHIVE_BYTES) { "压缩输入超过 72 MiB" }
        }
    }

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
        private const val MAX_ARCHIVE_BYTES = 72L * 1024 * 1024
        private val PACKAGE_IMAGE = Regex("""!\[([^\]]*)]\(((?:\.\./)?assets/[^)\s]+)\)""", RegexOption.IGNORE_CASE)
    }
}
