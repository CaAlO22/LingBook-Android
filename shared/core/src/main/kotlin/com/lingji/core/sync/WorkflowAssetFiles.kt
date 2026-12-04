package com.lingji.core.sync

import java.io.File
import java.security.MessageDigest

/**
 * 工作流图片资产的文件访问（同步与导入导出共用）。
 *
 * 目录约定与 Android 端 `WorkflowAssetFiles` 完全一致：`<root>/<workflowId>/assets/<name>`，
 * 两端指向同一份用户目录时文件可以直接互认。本类不依赖 Android API，纯文件操作；
 * 所有非法 id / 文件名一律拒绝，避免路径穿越。
 */
class WorkflowAssetFiles(private val rootDir: File) {

    /** 一条资产记录；key 为云同步载荷中的实体 id（`<workflowId>/<name>`，全局唯一）。 */
    data class AssetFile(
        val workflowId: String,
        val name: String,
        val updatedAt: Long,
        val size: Long
    ) {
        val key: String get() = "$workflowId/$name"
    }

    companion object {
        private val SAFE = Regex("[A-Za-z0-9._-]+")

        fun isSafeWorkflowId(id: String): Boolean = id != "." && id != ".." && SAFE.matches(id)

        fun isSafeName(name: String): Boolean = name != "." && name != ".." && SAFE.matches(name)

        /** 解析同步载荷的资产 id；非法时返回 null。 */
        fun splitKey(key: String): Pair<String, String>? {
            val slash = key.indexOf('/')
            if (slash <= 0 || slash == key.lastIndex) return null
            val workflowId = key.substring(0, slash)
            val name = key.substring(slash + 1)
            if (!isSafeWorkflowId(workflowId) || !isSafeName(name)) return null
            return workflowId to name
        }

        /** 流式计算文件 sha256（小写十六进制）；文件不存在或读失败返回 null。 */
        fun sha256(file: File): String? = runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    private fun workflowDir(workflowId: String): File? =
        if (isSafeWorkflowId(workflowId)) File(rootDir, workflowId) else null

    fun assetsDir(workflowId: String): File? = workflowDir(workflowId)?.let { File(it, "assets") }

    /** 列出单个工作流的资产；不存在的目录返回空表。 */
    fun list(workflowId: String): List<AssetFile> {
        val dir = assetsDir(workflowId) ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles().orEmpty()
            .filter { it.isFile && isSafeName(it.name) }
            .map { AssetFile(workflowId, it.name, it.lastModified(), it.length()) }
    }

    /** 只列出仍存在的工作流下的资产，避免删除后残留的孤儿文件被反复上传。 */
    fun listAll(workflowIds: Collection<String>): List<AssetFile> =
        workflowIds.flatMap { list(it) }

    fun updatedAt(workflowId: String, name: String): Long? {
        if (!isSafeName(name)) return null
        val dir = assetsDir(workflowId) ?: return null
        val file = File(dir, name)
        return if (file.isFile) file.lastModified() else null
    }

    fun read(workflowId: String, name: String): ByteArray? {
        if (!isSafeName(name)) return null
        val dir = assetsDir(workflowId) ?: return null
        val file = File(dir, name)
        if (!file.isFile) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    /** 资产文件本身；不存在或名字非法返回 null。大文件上传时避免整块读入内存。 */
    fun file(workflowId: String, name: String): File? {
        if (!isSafeName(name)) return null
        val dir = assetsDir(workflowId) ?: return null
        return File(dir, name).takeIf { it.isFile }
    }

    /**
     * 写入资产。
     *
     * @param updatedAt 同步场景传入远端时间戳：本地已有更新的文件（或同一时间）时跳过，
     *   写完后把文件 mtime 对齐到该时间戳，避免下一轮被当成新改动重复上传（防回声）。
     *   导入场景传 null：无条件覆盖并保留当前时间。
     */
    fun put(workflowId: String, name: String, bytes: ByteArray, updatedAt: Long? = null): Boolean {
        if (!isSafeName(name) || bytes.isEmpty()) return false
        val dir = assetsDir(workflowId) ?: return false
        if (!dir.exists() && !dir.mkdirs()) return false
        val target = File(dir, name)
        if (updatedAt != null && target.isFile && target.lastModified() >= updatedAt) return true
        return runCatching {
            val tmp = File(dir, ".$name.part")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            if (updatedAt != null) target.setLastModified(updatedAt)
            true
        }.getOrElse {
            runCatching { File(dir, ".$name.part").delete() }
            false
        }
    }

    /** 从临时文件写入资产（分片下载落位用）：流式复制，不把整张图读进内存。 */
    fun putFromFile(
        workflowId: String,
        name: String,
        source: File,
        updatedAt: Long? = null
    ): Boolean {
        if (!isSafeName(name) || !source.isFile) return false
        val dir = assetsDir(workflowId) ?: return false
        if (!dir.exists() && !dir.mkdirs()) return false
        val target = File(dir, name)
        if (updatedAt != null && target.isFile && target.lastModified() >= updatedAt) return true
        val tmp = File(dir, ".$name.part")
        return runCatching {
            source.inputStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            if (updatedAt != null) target.setLastModified(updatedAt)
            true
        }.getOrElse {
            runCatching { tmp.delete() }
            false
        }
    }

    fun delete(workflowId: String, name: String) {
        if (!isSafeName(name)) return
        val dir = assetsDir(workflowId) ?: return
        runCatching { File(dir, name).delete() }
    }

    /** 删除整个工作流资产目录（工作流本体被删除时调用）。 */
    fun deleteWorkflow(workflowId: String) {
        val dir = workflowDir(workflowId) ?: return
        runCatching { dir.deleteRecursively() }
    }
}
