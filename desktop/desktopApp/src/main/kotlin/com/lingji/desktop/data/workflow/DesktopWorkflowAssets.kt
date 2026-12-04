package com.lingji.desktop.data.workflow

import com.lingji.agent.port.WorkflowAssetStore
import com.lingji.core.sync.WorkflowAssetFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

/** rootDir 直接使用 dataDir/workflow_assets，与 v6 分片同步共用同一份文件。 */
class DesktopWorkflowAssets(private val rootDir: File) : WorkflowAssetStore {
    private val files = WorkflowAssetFiles(rootDir)

    override suspend fun save(workflowId: String, dataUri: String): String? =
        withContext(Dispatchers.IO) { saveDataUri(workflowId, dataUri) }

    override suspend fun read(workflowId: String, ref: String): String? =
        withContext(Dispatchers.IO) { readDataUri(workflowId, ref) }

    override suspend fun delete(workflowId: String, ref: String) = withContext(Dispatchers.IO) {
        val name = fileNameOf(ref)
        if (name != null && safeAssetsDir(workflowId) != null) files.delete(workflowId, name)
    }

    override suspend fun deleteWorkflow(workflowId: String) = withContext(Dispatchers.IO) {
        if (safeAssetsDir(workflowId) != null) files.deleteWorkflow(workflowId)
    }

    /** 只增加资产；编辑阶段不清理旧引用，数据库保存失败也不会破坏原图。 */
    suspend fun migrateInlineImages(workflowId: String, markdown: String): String =
        withContext(Dispatchers.IO) {
            DATA_IMAGE.replace(markdown) { match ->
                val ref = saveDataUri(workflowId, match.groupValues[2])
                if (ref == null) match.value else "![${match.groupValues[1]}]($ref)"
            }
        }

    fun resolveForDisplay(workflowId: String, markdown: String): String =
        LOCAL_IMAGE.replace(markdown) { match ->
            val data = readDataUri(workflowId, match.groupValues[2])
            if (data != null) "![${match.groupValues[1]}]($data)"
            else match.groupValues[1].ifBlank { "〔图示缺失〕" }
        }

    private fun saveDataUri(workflowId: String, dataUri: String): String? = runCatching {
        val dir = safeAssetsDir(workflowId) ?: return null
        // 先约束编码输入，避免过滤空白/解码时为超大输入再分配内存。
        if (dataUri.length > WorkflowImageData.MAX_BYTES * 2) return null
        val match = DATA_URI.matchEntire(dataUri.trim()) ?: return null
        val mime = WorkflowImageData.normalizedMime("image/${match.groupValues[1]}") ?: return null
        val encoded = match.groupValues[2].filterNot(Char::isWhitespace)
        if (encoded.length > ((WorkflowImageData.MAX_BYTES + 2) / 3) * 4) return null
        val bytes = Base64.getDecoder().decode(encoded)
        WorkflowImageData.validate(bytes, mime)
        val name = "${UUID.randomUUID().toString().replace("-", "")}.${WorkflowImageData.extension(mime)}"
        Files.createDirectories(dir.toPath())
        val target = File(dir, name)
        // CREATE_NEW 预留本次文件，绝不覆盖已有文件（即使 UUID 碰撞）。
        Files.createFile(target.toPath())
        try {
            check(files.put(workflowId, name, bytes)) { "图片保存失败" }
            "$ASSET_SCHEME$name"
        } catch (failure: Exception) {
            target.delete()
            throw failure
        }
    }.getOrNull()

    private fun readDataUri(workflowId: String, ref: String): String? = runCatching {
        val name = fileNameOf(ref) ?: return null
        val bytes = readAssetBytes(workflowId, name) ?: return null
        "data:${WorkflowImageData.mimeForName(name)};base64,${Base64.getEncoder().encodeToString(bytes)}"
    }.getOrNull()

    internal fun readAssetBytes(workflowId: String, name: String): ByteArray? = runCatching {
        val dir = safeAssetsDir(workflowId) ?: return null
        if (!WorkflowAssetPaths.safeName(name)) return null
        val file = files.file(workflowId, name) ?: return null
        if (file.canonicalFile != File(dir, name).absoluteFile) return null
        val mime = WorkflowImageData.mimeForName(name) ?: return null
        if (file.length() > WorkflowImageData.MAX_BYTES) return null
        val bytes = file.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(out.size().toLong() + count <= WorkflowImageData.MAX_BYTES) { "图片超过 20 MiB" }
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
        WorkflowImageData.validate(bytes, mime)
        bytes
    }.getOrNull()

    private fun safeAssetsDir(workflowId: String): File? = runCatching {
        val workflow = WorkflowAssetPaths.workflowDir(rootDir, workflowId)
        File(workflow, "assets").also { require(it.canonicalFile == it.absoluteFile) }
    }.getOrNull()

    companion object {
        const val ASSET_SCHEME = "lingji://img/"
        internal val LOCAL_IMAGE = Regex("""!\[([^\]]*)]\((lingji://img/[^)\s]+)\)""", RegexOption.IGNORE_CASE)
        private val DATA_IMAGE = Regex(
            """!\[([^\]]*)]\((data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=\r\n\t ]+)\)""",
            RegexOption.IGNORE_CASE
        )
        private val DATA_URI = Regex(
            "data:image/([a-zA-Z0-9.+-]+);base64,(.+)",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )

        fun fileNameOf(ref: String): String? =
            if (ref.startsWith(ASSET_SCHEME, ignoreCase = true))
                ref.substring(ASSET_SCHEME.length).takeIf(WorkflowAssetPaths::safeName)
            else null
    }
}

/** Windows 上还要拒绝设备名、尾随点和大小写别名；不允许通过目录链接越界。 */
internal object WorkflowAssetPaths {
    private val deviceName = Regex("(?i)(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])(?:\\..*)?")

    fun safeName(name: String): Boolean = WorkflowAssetFiles.isSafeName(name) &&
        name.length <= 255 && !name.endsWith('.') && !deviceName.matches(name)

    fun workflowDir(root: File, id: String): File {
        require(WorkflowAssetFiles.isSafeWorkflowId(id) && safeName(id)) { "非法的工作流 id" }
        return File(root.canonicalFile, id).also {
            require(!Files.isSymbolicLink(it.toPath()) && it.canonicalFile == it.absoluteFile) { "工作流目录越界" }
        }
    }

    fun exists(file: File): Boolean = Files.exists(file.toPath(), NOFOLLOW_LINKS)
}

/** 只读取图片元数据，不把不可信图片解码为像素缓冲区。WebP 不依赖额外 ImageIO 插件。 */
internal object WorkflowImageData {
    const val MAX_BYTES = 20 * 1024 * 1024
    private const val MAX_PIXELS = 40_000_000L
    private val mimeTypes = mapOf(
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
        "webp" to "image/webp", "gif" to "image/gif", "bmp" to "image/bmp"
    )

    fun mimeForName(name: String): String? = mimeTypes[name.substringAfterLast('.', "").lowercase(Locale.ROOT)]
    fun normalizedMime(mime: String): String? = when (val value = mime.lowercase(Locale.ROOT)) {
        "image/jpg" -> "image/jpeg"
        in mimeTypes.values -> value
        else -> null
    }
    fun extension(mime: String): String = if (mime == "image/jpeg") "jpg" else mime.substringAfter('/')

    fun validate(bytes: ByteArray, mime: String) {
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES) { "图片为空或超过 20 MiB" }
        require(normalizedMime(mime) != null) { "不支持的图片格式" }
        if (mime == "image/webp") {
            validateWebP(bytes)
        } else {
            MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
                val readers = ImageIO.getImageReaders(input)
                require(readers.hasNext()) { "无法识别图片" }
                val reader = readers.next()
                try {
                    require(normalizedMime("image/${reader.formatName}") == mime) { "图片格式与 MIME 不符" }
                    reader.input = input
                    checkDimensions(reader.getWidth(0).toLong(), reader.getHeight(0).toLong())
                    if (mime == "image/gif") {
                        require(bytes.size >= 10) { "GIF 数据不完整" }
                        fun dimension(at: Int) = (bytes[at].toLong() and 255) or
                            ((bytes[at + 1].toLong() and 255) shl 8)
                        checkDimensions(dimension(6), dimension(8))
                        var pixels = 0L
                        repeat(reader.getNumImages(true)) { frame ->
                            val width = reader.getWidth(frame).toLong()
                            val height = reader.getHeight(frame).toLong()
                            checkDimensions(width, height)
                            pixels += width * height
                            require(pixels <= MAX_PIXELS) { "GIF 动画超过 40M 像素" }
                        }
                    }
                } finally {
                    reader.dispose()
                }
            }
        }
    }

    private fun checkDimensions(width: Long, height: Long) {
        require(width > 0 && height > 0 && width <= MAX_PIXELS && height <= MAX_PIXELS &&
            width * height <= MAX_PIXELS) { "图片超过 40M 像素或尺寸无效" }
    }

    private fun validateWebP(bytes: ByteArray) {
        fun tag(offset: Int) = String(bytes, offset, 4, Charsets.US_ASCII)
        fun uint(offset: Int, count: Int): Long {
            require(offset >= 0 && offset + count <= bytes.size) { "WebP 数据不完整" }
            var value = 0L
            repeat(count) { value = value or ((bytes[offset + it].toLong() and 255) shl (8 * it)) }
            return value
        }
        require(bytes.size >= 20 && tag(0) == "RIFF" && tag(8) == "WEBP" &&
            uint(4, 4) + 8 == bytes.size.toLong()) { "无效的 WebP" }
        var foundImage = false
        var framePixels = 0L
        fun frame(width: Long, height: Long) {
            checkDimensions(width, height)
            framePixels += width * height
            require(framePixels <= MAX_PIXELS) { "WebP 动画超过 40M 像素" }
            foundImage = true
        }
        fun chunks(start: Int, end: Int, nested: Boolean) {
            var offset = start
            while (offset < end) {
                require(offset + 8 <= end) { "WebP 块不完整" }
                val type = tag(offset)
                val length = uint(offset + 4, 4)
                val data = offset + 8
                val next = data.toLong() + length + (length and 1)
                require(next <= end) { "WebP 块越界" }
                when (type) {
                    "VP8X" -> {
                        require(!nested && length == 10L) { "无效的 WebP 扩展头" }
                        checkDimensions(uint(data + 4, 3) + 1, uint(data + 7, 3) + 1)
                    }
                    "VP8 " -> {
                        require(length >= 10 && uint(data, 1) and 1L == 0L &&
                            uint(data + 3, 3) == 0x2a019dL) { "无效的 WebP 帧" }
                        frame(uint(data + 6, 2) and 0x3fff, uint(data + 8, 2) and 0x3fff)
                    }
                    "VP8L" -> {
                        require(length >= 5 && uint(data, 1) == 0x2fL) { "无效的 WebP 无损帧" }
                        val bits = uint(data + 1, 4)
                        require(bits ushr 29 == 0L) { "未知的 WebP 版本" }
                        frame((bits and 0x3fff) + 1, ((bits ushr 14) and 0x3fff) + 1)
                    }
                    "ANMF" -> {
                        require(!nested && length >= 16) { "无效的 WebP 动画帧" }
                        checkDimensions(uint(data + 6, 3) + 1, uint(data + 9, 3) + 1)
                        chunks(data + 16, (data + length).toInt(), true)
                    }
                }
                offset = next.toInt()
            }
        }
        chunks(12, bytes.size, false)
        require(foundImage) { "WebP 缺少图片帧" }
    }
}
