package com.lingji.app.data.workflow

import android.content.Context
import android.net.Uri
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 导入结果。失败只影响本次导入，不改动已有工作流。 */
sealed interface WorkflowImportResult {
    data class Success(
        val name: String,
        val nodeCount: Int,
        /** 引用了包内缺失的资产：保留引用以便后续同步补齐，展示层按既有规则降级。 */
        val missingAssets: List<String>
    ) : WorkflowImportResult

    data class Failure(val message: String) : WorkflowImportResult
}

/**
 * 单工作流导入 / 导出入口（Android 装配层）。
 *
 * 导入策略：**始终生成新的工作流 id 与节点 id**，同名时追加「(2)」「(3)」。
 * 理由：导入是「复制一份」而不是「恢复快照」，覆盖同名工作流会静默丢掉本机已有编辑；
 * 节点名称保持不变，保证「下个节点名称」的跳转关系在导入后立即可用。
 */
@Singleton
class WorkflowArchiveManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val workflowDao: WorkflowDao
) {
    private val root = File(context.filesDir, WorkflowAssetFiles.ROOT_FOLDER)
    private val packages = WorkflowPackageFiles(root)
    private val assets = WorkflowAssetSync(root)

    /** 导出到用户选择的 Uri；返回工作流名，便于 UI 提示。 */
    suspend fun exportTo(workflowId: String, uri: Uri): String? = withContext(Dispatchers.IO) {
        val workflow = workflowDao.getByIdOnce(workflowId) ?: return@withContext null
        val nodes = workflowDao.getNodesOnce(workflowId)
            .sortedBy { it.orderIndex }
            .map { WorkflowPackageNode(it.name, it.orderIndex, it.markdown) }
        val bytes = packages.export(
            workflowId,
            WorkflowPackageContent(workflow.name, workflow.description, nodes)
        )
        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw IOException("无法写入所选文件")
        stream.use { it.write(bytes) }
        workflow.name
    }

    suspend fun importFrom(uri: Uri): WorkflowImportResult = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IOException("无法读取所选文件")
            importBytes(bytes)
        }.getOrElse { e ->
            WorkflowImportResult.Failure(e.message ?: "导入失败")
        }
    }

    /** 解包 → 落资产 → 建工作流与节点。失败时清理刚写下的资产目录。 */
    suspend fun importBytes(bytes: ByteArray): WorkflowImportResult = withContext(Dispatchers.IO) {
        val workflowId = UUID.randomUUID().toString()
        try {
            val content = packages.import(bytes, workflowId)
            val now = System.currentTimeMillis()
            val name = uniqueName(content.name.ifBlank { "导入的工作流" })
            workflowDao.insert(
                AgentWorkflowEntity(
                    id = workflowId,
                    name = name,
                    description = content.description,
                    createdAt = now,
                    updatedAt = now
                )
            )
            content.nodes.forEachIndexed { index, node ->
                workflowDao.insertNode(
                    WorkflowNodeEntity(
                        id = UUID.randomUUID().toString(),
                        workflowId = workflowId,
                        orderIndex = index,
                        name = node.name.ifBlank { "节点 ${index + 1}" },
                        markdown = node.markdown,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
            WorkflowImportResult.Success(name, content.nodes.size, content.missingAssets)
        } catch (e: Exception) {
            assets.deleteWorkflow(workflowId)
            WorkflowImportResult.Failure(e.message ?: "导入失败")
        }
    }

    /** 导入文件名：`<名称>_<时间戳>.lingji.zip`。 */
    fun exportFileName(name: String): String {
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "workflow" }
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        return "${safe}_$time.lingji.zip"
    }
    private suspend fun uniqueName(base: String): String {
        if (workflowDao.getByNameOnce(base) == null) return base
        for (i in 2..999) {
            val candidate = "$base ($i)"
            if (workflowDao.getByNameOnce(candidate) == null) return candidate
        }
        return "$base ${UUID.randomUUID().toString().take(4)}"
    }
}
