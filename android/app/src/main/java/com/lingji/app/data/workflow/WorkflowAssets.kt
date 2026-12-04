package com.lingji.app.data.workflow

import android.content.Context
import com.lingji.agent.port.WorkflowAssetStore
import com.lingji.agent.workflow.WorkflowMarkdown
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Base64
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 工作流图片资产：工作流 = 一个目录包。
 *
 * 目录：`<filesDir>/workflows/<workflowId>/assets/<assetId>.<ext>`
 * 引用：Markdown 中写 `lingji://img/<assetId>.<ext>`，同时兼容旧 data URI。
 * 纯文件逻辑放在 [WorkflowAssetFiles]，便于 JVM 单测；本类只做 Hilt 装配与协程上下文。
 */
@Singleton
class WorkflowAssets @Inject constructor(
    @ApplicationContext context: Context
) : WorkflowAssetStore {

    private val files = WorkflowAssetFiles(File(context.filesDir, WorkflowAssetFiles.ROOT_FOLDER))

    override suspend fun save(workflowId: String, dataUri: String): String? =
        withContext(Dispatchers.IO) { files.saveDataUri(workflowId, dataUri) }

    override suspend fun read(workflowId: String, ref: String): String? =
        withContext(Dispatchers.IO) { files.readDataUri(workflowId, ref) }

    override suspend fun deleteWorkflow(workflowId: String) =
        withContext(Dispatchers.IO) { files.deleteWorkflow(workflowId) }

    override suspend fun delete(workflowId: String, ref: String) =
        withContext(Dispatchers.IO) { files.deleteRef(workflowId, ref) }

    /** 保存/迁移时把 Markdown 里的 data URI 就地转成资产引用；失败保留原 base64。 */
    suspend fun migrateInlineImages(workflowId: String, markdown: String): String =
        withContext(Dispatchers.IO) { files.migrateMarkdown(workflowId, markdown) }

    /** 展示时把资产引用解析回 data URI；文件缺失降级为纯文本，不崩溃。 */
    fun resolveForDisplay(workflowId: String, markdown: String): String =
        files.resolveForDisplay(workflowId, markdown)
}

/**
 * 工作流资产的文件级实现（无 Android API，可直接单测）。
 * 所有失败都降级为 null / 原字符串，绝不抛给调用方。
 */
class WorkflowAssetFiles(private val rootDir: File) {

    companion object {
        const val ROOT_FOLDER = "workflows"
        const val ASSETS_FOLDER = "assets"

        /** 整段 Markdown 图片：alt + data URI（mime 子类型 + base64）。 */
        val DATA_IMAGE_REGEX = Regex(
            """!\[([^\]]*)]\((data:image/([a-zA-Z0-9.+-]+);base64,([A-Za-z0-9+/=\r\n\t ]+))\)""",
            RegexOption.IGNORE_CASE
        )

        private val ASSET_IMAGE_REGEX = Regex(
            """!\[([^\]]*)]\((lingji://img/[^)\s]+)\)""",
            RegexOption.IGNORE_CASE
        )

        private val SAFE_NAME = Regex("""[A-Za-z0-9._-]+""")

        private val EXT_TO_MIME = mapOf(
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "png" to "image/png",
            "webp" to "image/webp",
            "gif" to "image/gif",
            "bmp" to "image/bmp"
        )

        private fun extensionFor(mimeSubtype: String): String = when (mimeSubtype.lowercase()) {
            "jpeg", "jpg" -> "jpg"
            "png" -> "png"
            "webp" -> "webp"
            "gif" -> "gif"
            "bmp" -> "bmp"
            else -> "img"
        }

        private fun mimeFor(ext: String): String = EXT_TO_MIME[ext.lowercase()] ?: "image/jpeg"

        /** 从 lingji 引用取文件名；非法/越权引用返回 null。 */
        fun fileNameOf(ref: String): String? {
            if (!WorkflowMarkdown.isAssetRef(ref)) return null
            val name = ref.substring(WorkflowMarkdown.ASSET_SCHEME.length)
            if (!SAFE_NAME.matches(name) || name == "." || name == "..") return null
            return name
        }
    }

    private fun workflowDir(workflowId: String): File? {
        if (!SAFE_NAME.matches(workflowId) || workflowId == "." || workflowId == "..") return null
        return File(rootDir, workflowId)
    }

    private fun assetsDir(workflowId: String): File? = workflowDir(workflowId)?.let { File(it, ASSETS_FOLDER) }

    fun saveDataUri(workflowId: String, dataUri: String): String? {
        val match = Regex(
            "data:image/([a-zA-Z0-9.+-]+);base64,(.+)",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).matchEntire(dataUri.trim()) ?: return null
        val ext = extensionFor(match.groupValues[1])
        val bytes = runCatching { Base64.getDecoder().decode(match.groupValues[2].filterNot { it.isWhitespace() }) }
            .getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val dir = assetsDir(workflowId) ?: return null
        if (!dir.exists() && !dir.mkdirs()) return null
        val fileName = "${UUID.randomUUID().toString().replace("-", "")}.$ext"
        val target = File(dir, fileName)
        return runCatching {
            target.writeBytes(bytes)
            "${WorkflowMarkdown.ASSET_SCHEME}$fileName"
        }.getOrElse {
            runCatching { target.delete() }
            null
        }
    }

    fun readDataUri(workflowId: String, ref: String): String? {
        val name = fileNameOf(ref) ?: return null
        val dir = assetsDir(workflowId) ?: return null
        val file = File(dir, name)
        if (!file.isFile) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        val ext = name.substringAfterLast('.', "")
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return "data:${mimeFor(ext)};base64,$encoded"
    }

    fun deleteRef(workflowId: String, ref: String) {
        val name = fileNameOf(ref) ?: return
        val dir = assetsDir(workflowId) ?: return
        runCatching { File(dir, name).delete() }
    }

    fun deleteWorkflow(workflowId: String) {
        val dir = workflowDir(workflowId) ?: return
        runCatching { dir.deleteRecursively() }
    }

    /**
     * 把 Markdown 中的 data URI 解码写盘并改写为引用；单张失败保留原 base64。
     * 幂等：没有 data URI 时原样返回，不产生文件。
     */
    fun migrateMarkdown(workflowId: String, markdown: String): String {
        if (!markdown.contains("data:image", ignoreCase = true)) return markdown
        return DATA_IMAGE_REGEX.replace(markdown) { match ->
            val alt = match.groupValues[1]
            val ref = saveDataUri(workflowId, match.groupValues[2])
            if (ref != null) "![$alt]($ref)" else match.value
        }
    }

    /** 展示用：资产引用解析回 data URI；文件缺失时退化为 alt 文本。 */
    fun resolveForDisplay(workflowId: String, markdown: String): String {
        if (!markdown.contains(WorkflowMarkdown.ASSET_SCHEME, ignoreCase = true)) return markdown
        return ASSET_IMAGE_REGEX.replace(markdown) { match ->
            val alt = match.groupValues[1]
            val dataUri = readDataUri(workflowId, match.groupValues[2])
            if (dataUri != null) "![$alt]($dataUri)" else alt.ifBlank { "〔图示缺失〕" }
        }
    }
}
