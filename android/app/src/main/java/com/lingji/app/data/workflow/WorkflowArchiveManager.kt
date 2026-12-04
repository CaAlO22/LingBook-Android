package com.lingji.app.data.workflow

import android.content.Context
import android.net.Uri
import com.lingji.agent.workflow.WorkflowMarkdown
import com.lingji.agent.workflow.WorkflowReferences
import com.lingji.app.data.agent.toModel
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

/** 导出结果：名称用于提示，缺失的子工作流需要显式告知用户（不能静默丢弃）。 */
data class WorkflowExportResult(
    val name: String,
    val missingSubWorkflows: List<String>
)

/** 导入结果。失败只影响本次导入，不改动已有工作流。 */
sealed interface WorkflowImportResult {
    data class Success(
        val name: String,
        val nodeCount: Int,
        /** 引用了包内缺失的资产：保留引用以便后续同步补齐，展示层按既有规则降级。 */
        val missingAssets: List<String>,
        /** 随包导入的子工作流数量。 */
        val subWorkflowCount: Int = 0,
        /** 包内未携带、需要用户自行补齐的子工作流。 */
        val missingSubWorkflows: List<String> = emptyList()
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

    /**
     * 导出到用户选择的 Uri；连同可达的子工作流一起打包。
     * 引用已失效的工作流无法打包，返回 [WorkflowExportResult.missingSubWorkflows] 供 UI 明确提示。
     */
    suspend fun exportTo(workflowId: String, uri: Uri): WorkflowExportResult? = withContext(Dispatchers.IO) {
        val workflow = workflowDao.getByIdOnce(workflowId) ?: return@withContext null
        val all = workflowDao.getAllOnce()
        val entitiesById = all.associateBy { it.id }
        val models = all.map { it.toModel() }
        val nodesByWorkflow = mutableMapOf<String, List<com.lingji.agent.model.WorkflowNode>>()
        all.forEach { entity ->
            nodesByWorkflow[entity.id] = workflowDao.getNodesOnce(entity.id).map { it.toModel() }
        }
        fun resolveName(name: String) =
            models.firstOrNull { it.name.equals(name, ignoreCase = true) }?.id

        val reachable = WorkflowReferences.reachableFrom(
            workflowId,
            nodesByWorkflow,
            resolveByName = ::resolveName,
            resolveRef = { ref -> WorkflowReferences.resolve(ref, models)?.id }
        )
        val missing = reachable.drop(1).filter { it !in entitiesById }
            .map { missingId ->
                nodesByWorkflow.values.flatten().asSequence()
                    .mapNotNull { WorkflowMarkdown.parse(it.markdown).subWorkflow }
                    .firstOrNull { it.workflowId == missingId }
                    ?.let { it.name.ifBlank { it.workflowId } }
                    ?: missingId
            }
            .distinct()

        suspend fun packageNodes(id: String) = workflowDao.getNodesOnce(id)
            .sortedBy { it.orderIndex }
            .map { WorkflowPackageNode(it.name, it.orderIndex, it.markdown) }

        val subs = mutableListOf<WorkflowPackageWorkflow>()
        reachable.drop(1).forEach { id ->
            entitiesById[id]?.let { entity ->
                subs += WorkflowPackageWorkflow(
                    id = entity.id,
                    name = entity.name,
                    description = entity.description,
                    nodes = packageNodes(entity.id)
                )
            }
        }
        val bytes = packages.export(
            workflowId,
            WorkflowPackageContent(
                name = workflow.name,
                description = workflow.description,
                nodes = packageNodes(workflowId),
                id = workflowId,
                subWorkflows = subs
            )
        )
        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw IOException("无法写入所选文件")
        stream.use { it.write(bytes) }
        WorkflowExportResult(workflow.name, missing)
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

    /** 解包 → 落资产 → 建工作流与节点（含随包的子工作流）。失败时清理已写入的数据。 */
    suspend fun importBytes(bytes: ByteArray): WorkflowImportResult = withContext(Dispatchers.IO) {
        val workflowId = UUID.randomUUID().toString()
        val writtenIds = mutableListOf(workflowId)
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
            content.subWorkflows.forEach { sub ->
                writtenIds += sub.id
                val subName = uniqueName(sub.name.ifBlank { "导入的子工作流" })
                workflowDao.insert(
                    AgentWorkflowEntity(
                        id = sub.id,
                        name = subName,
                        description = sub.description,
                        createdAt = now,
                        updatedAt = now
                    )
                )
                sub.nodes.forEachIndexed { index, node ->
                    workflowDao.insertNode(
                        WorkflowNodeEntity(
                            id = UUID.randomUUID().toString(),
                            workflowId = sub.id,
                            orderIndex = index,
                            name = node.name.ifBlank { "节点 ${index + 1}" },
                            markdown = node.markdown,
                            createdAt = now,
                            updatedAt = now
                        )
                    )
                }
            }
            WorkflowImportResult.Success(
                name = name,
                nodeCount = content.nodes.size,
                missingAssets = content.missingAssets,
                subWorkflowCount = content.subWorkflows.size,
                missingSubWorkflows = content.missingSubWorkflows
            )
        } catch (e: Exception) {
            writtenIds.asReversed().forEach { id ->
                runCatching { workflowDao.deleteNodesByWorkflow(id) }
                runCatching { workflowDao.deleteById(id) }
                assets.deleteWorkflow(id)
            }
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
