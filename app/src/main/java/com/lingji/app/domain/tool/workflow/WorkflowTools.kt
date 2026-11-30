package com.lingji.app.domain.tool.workflow

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.image.ConversationImageStore
import com.lingji.app.domain.tool.missingParameter
import com.lingji.app.domain.tool.paramString
import com.lingji.app.domain.tool.toolError
import com.lingji.app.domain.workflow.WorkflowMarkdown
import com.lingji.app.domain.workflow.WorkflowRunner
import dagger.Lazy
import java.util.UUID

/**
 * 工作流管理工具：主 agent 用它沉积经验（成功任务后建议保存）、
 * 维护与触发工作流。节点为 Markdown 文档（四强制字段），保存前统一校验。
 */
object WorkflowTools {

    private const val NODE_FORMAT_HINT =
        "每个节点是一篇 Markdown，必须包含四个一级标题字段：" +
            "#描述（节点做什么）、#代理者（当前填「手机操作」）、#操作与结束条件（怎么做、何时离开）、" +
            "#下个节点名称（跳转目标，多个用英文分号隔开；「结束」表示完成工作流，目标必须是已有节点名）。"

    fun create(
        dao: WorkflowDao,
        runDao: WorkflowRunDao,
        runner: Lazy<WorkflowRunner>,
        imageStore: ConversationImageStore
    ): List<Tool> = listOf(
        ListWorkflows(dao),
        LoadWorkflow(dao),
        SaveWorkflow(dao, imageStore),
        UpdateWorkflow(dao, imageStore),
        DeleteWorkflow(dao, runDao),
        RunWorkflow(dao, runner, imageStore)
    )

    private suspend fun resolve(dao: WorkflowDao, params: JsonObject): AgentWorkflowEntity? {
        params.paramString("id")?.let { return dao.getByIdOnce(it) }
        params.paramString("name")?.let { return dao.getByNameOnce(it) }
        return null
    }

    private fun resolveError(): String = toolError(
        ToolErrorCode.OBJECT_NOT_FOUND,
        "工作流不存在",
        "suggestion" to "用 list_workflows 查看已有工作流的 id 与 name"
    )

    /** 解析 save/update 传入的 nodes 数组为实体；image_numbers 引用的截图内嵌进 Markdown。 */
    private fun parseNodes(
        arr: JsonArray?,
        imageStore: ConversationImageStore
    ): Pair<List<WorkflowNodeEntity>, String?> {
        if (arr == null || arr.size() == 0) return emptyList<WorkflowNodeEntity>() to "nodes 不能为空"
        val now = System.currentTimeMillis()
        val nodes = mutableListOf<WorkflowNodeEntity>()
        arr.forEachIndexed { i, element ->
            val obj = element.asJsonObject
            val name = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            var markdown = obj.get("markdown")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            if (name.isEmpty() || markdown.isEmpty()) {
                return emptyList<WorkflowNodeEntity>() to "第 ${i + 1} 个节点缺少 name 或 markdown"
            }
            obj.getAsJsonArray("image_numbers")?.forEach { num ->
                runCatching { imageStore.getImage(num.asInt) }.getOrNull()?.let {
                    markdown += "\n![图示]($it)"
                }
            }
            nodes.add(
                WorkflowNodeEntity(
                    id = UUID.randomUUID().toString(),
                    workflowId = "",
                    orderIndex = i,
                    name = name,
                    markdown = markdown,
                    createdAt = now,
                    updatedAt = now
                )
            )
        }
        val errors = WorkflowMarkdown.validate(nodes.map { it.name to it.markdown })
        if (errors.isNotEmpty()) {
            return emptyList<WorkflowNodeEntity>() to errors.joinToString("；")
        }
        return nodes to null
    }

    private class ListWorkflows(private val dao: WorkflowDao) : Tool {
        override val name = "list_workflows"
        override val description = "列出已保存的手机操控工作流（id、名称、描述、节点数）。" +
            "用户问「有哪些工作流」或运行/更新前先定位时使用。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject { }
        }

        override suspend fun execute(params: JsonObject): String {
            val workflows = dao.getAllOnce()
            val rows = workflows.map { it to dao.getNodesOnce(it.id).size }
            return buildJsonObject {
                "count" to workflows.size
                "workflows" to buildJsonArray {
                    rows.forEach { (w, nodeCount) ->
                        +buildJsonObject {
                            "id" to w.id
                            "name" to w.name
                            "description" to w.description
                            "node_count" to nodeCount
                        }
                    }
                }
            }.toString()
        }
    }

    private class LoadWorkflow(private val dao: WorkflowDao) : Tool {
        override val name = "load_workflow"
        override val description = "读取工作流的完整节点 Markdown（图示以占位符表示，另报数量）。id 与 name 二选一。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "id" to buildJsonObject { "type" to "string"; "description" to "工作流 ID（与 name 二选一）" }
                "name" to buildJsonObject { "type" to "string"; "description" to "工作流名称（与 id 二选一）" }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val workflow = resolve(dao, params) ?: return resolveError()
            val nodes = dao.getNodesOnce(workflow.id)
            return buildJsonObject {
                "id" to workflow.id
                "name" to workflow.name
                "description" to workflow.description
                "nodes" to buildJsonArray {
                    nodes.forEach { n ->
                        val parsed = WorkflowMarkdown.parse(n.markdown)
                        +buildJsonObject {
                            "name" to n.name
                            "markdown" to parsed.plainMarkdown
                            "image_count" to parsed.images.size
                        }
                    }
                }
            }.toString()
        }
    }

    private class SaveWorkflow(private val dao: WorkflowDao, private val imageStore: ConversationImageStore) : Tool {
        override val name = "save_workflow"
        override val description = "把一次成功的多步手机操作沉淀为工作流。nodes 按顺序传数组，每节点含 name（节点名称，跳转靠它引用）" +
            "与 markdown（节点文档）。$NODE_FORMAT_HINT " +
            "image_numbers 可选：引用本次对话截图编号，自动内嵌为节点图示。" +
            "只在任务确实成功且可复用时保存；保存前向用户确认。一次性操作不存。保存时会校验字段与跳转目标。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "name" to buildJsonObject { "type" to "string"; "description" to "工作流名称，如「XX应用签到」" }
                "description" to buildJsonObject { "type" to "string"; "description" to "一句话说明何时使用" }
                "nodes" to buildJsonObject {
                    "type" to "array"
                    "description" to "节点数组，第一个为入口节点"
                    "items" to buildJsonObject {
                        "type" to "object"
                        "properties" to buildJsonObject {
                            "name" to buildJsonObject { "type" to "string" }
                            "markdown" to buildJsonObject { "type" to "string"; "description" to "节点 Markdown，含四个强制字段" }
                            "image_numbers" to buildJsonObject { "type" to "array"; "items" to buildJsonObject { "type" to "integer" } }
                        }
                        "required" to buildJsonArray { +"name"; +"markdown" }
                    }
                }
            }
            "required" to buildJsonArray { +"name"; +"nodes" }
        }

        override suspend fun execute(params: JsonObject): String {
            val name = params.paramString("name") ?: return missingParameter("name")
            if (dao.getByNameOnce(name) != null) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "已存在同名工作流「$name」",
                    "suggestion" to "改用 update_workflow 更新，或换一个名称"
                )
            }
            val description = params.paramString("description") ?: ""
            val (nodes, error) = parseNodes(params.getAsJsonArray("nodes"), imageStore)
            if (error != null) {
                return toolError(ToolErrorCode.INVALID_PARAMETER, error, "suggestion" to "按错误提示修正节点 Markdown 后重试")
            }
            val now = System.currentTimeMillis()
            val workflow = AgentWorkflowEntity(
                id = UUID.randomUUID().toString(),
                name = name,
                description = description,
                createdAt = now,
                updatedAt = now
            )
            dao.insert(workflow)
            nodes.forEach { dao.insertNode(it.copy(workflowId = workflow.id)) }
            return buildJsonObject {
                "id" to workflow.id
                "name" to name
                "node_count" to nodes.size
            }.toString()
        }
    }

    private class UpdateWorkflow(private val dao: WorkflowDao, private val imageStore: ConversationImageStore) : Tool {
        override val name = "update_workflow"
        override val description = "更新工作流。id 与 name 二选一定位；可改 new_name / description；" +
            "传 nodes 则整体替换节点（结构同 save_workflow）。运行中发现步骤过时时，结束后应建议用户更新。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "id" to buildJsonObject { "type" to "string"; "description" to "工作流 ID（与 name 二选一）" }
                "name" to buildJsonObject { "type" to "string"; "description" to "按名称定位（与 id 二选一）" }
                "new_name" to buildJsonObject { "type" to "string"; "description" to "新名称（可选）" }
                "description" to buildJsonObject { "type" to "string"; "description" to "新描述（可选）" }
                "nodes" to buildJsonObject { "type" to "array"; "description" to "整体替换的节点数组（可选，结构同 save_workflow）" }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val workflow = resolve(dao, params) ?: return resolveError()
            val newName = params.paramString("new_name") ?: workflow.name
            val newDescription = params.paramString("description") ?: workflow.description
            val now = System.currentTimeMillis()
            val nodesArr = params.getAsJsonArray("nodes")
            var replacement: List<WorkflowNodeEntity>? = null
            if (nodesArr != null) {
                val (nodes, error) = parseNodes(nodesArr, imageStore)
                if (error != null) {
                    return toolError(ToolErrorCode.INVALID_PARAMETER, error, "suggestion" to "按错误提示修正节点 Markdown 后重试")
                }
                replacement = nodes.map { it.copy(workflowId = workflow.id) }
            }
            dao.update(workflow.id, newName, newDescription, now)
            if (replacement != null) {
                dao.deleteNodesByWorkflow(workflow.id)
                replacement.forEach { dao.insertNode(it) }
            }
            val nodeCount = dao.getNodesOnce(workflow.id).size
            return buildJsonObject {
                "success" to true
                "id" to workflow.id
                "name" to newName
                "node_count" to nodeCount
            }.toString()
        }
    }

    private class DeleteWorkflow(private val dao: WorkflowDao, private val runDao: WorkflowRunDao) : Tool {
        override val name = "delete_workflow"
        override val description = "删除工作流及其节点。id 与 name 二选一。删除前向用户确认。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "id" to buildJsonObject { "type" to "string"; "description" to "工作流 ID（与 name 二选一）" }
                "name" to buildJsonObject { "type" to "string"; "description" to "工作流名称（与 id 二选一）" }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val workflow = resolve(dao, params) ?: return resolveError()
            val active = runDao.getActiveOnce().any { it.workflowId == workflow.id }
            if (active) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "该工作流有正在执行/暂停的运行，不能删除",
                    "suggestion" to "等运行结束或在执行页终止后再删"
                )
            }
            dao.deleteNodesByWorkflow(workflow.id)
            dao.deleteById(workflow.id)
            return buildJsonObject { "deleted" to true; "name" to workflow.name }.toString()
        }
    }

    private class RunWorkflow(
        private val dao: WorkflowDao,
        private val runner: Lazy<WorkflowRunner>,
        private val imageStore: ConversationImageStore
    ) : Tool {
        override val name = "run_workflow"
        override val description = "启动一个工作流，由独立执行器按节点图操控手机完成。id 与 name 二选一。" +
            "处理分享、图片或文件时，把需要工作流使用的原文/摘要放入 input，相关图片编号放入 image_numbers；" +
            "首页 Agent 未传时会自动补上当前请求与附图。启动后返回 run_id，并自动打开工作流执行页；" +
            "涉及付款/发送的节点仍会暂停征求用户同意。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "id" to buildJsonObject { "type" to "string"; "description" to "工作流 ID（与 name 二选一）" }
                "name" to buildJsonObject { "type" to "string"; "description" to "工作流名称（与 id 二选一）" }
                "input" to buildJsonObject {
                    "type" to "string"
                    "description" to "工作流要处理的外部内容，如分享原文、链接、文件正文或明确的任务参数"
                }
                "image_numbers" to buildJsonObject {
                    "type" to "array"
                    "description" to "需要随输入传给工作流的当前对话图片编号"
                    "items" to buildJsonObject { "type" to "integer" }
                }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val workflow = resolve(dao, params) ?: return resolveError()
            return try {
                val input = params.paramString("input").orEmpty().take(MAX_WORKFLOW_INPUT_CHARS)
                val images = params.getAsJsonArray("image_numbers")
                    ?.mapNotNull { runCatching { it.asInt }.getOrNull() }
                    ?.distinct()
                    ?.take(MAX_WORKFLOW_INPUT_IMAGES)
                    ?.mapNotNull { imageStore.getImage(it) }
                    .orEmpty()
                val runId = runner.get().start(workflow.id, input = input, inputImages = images)
                buildJsonObject {
                    "run_id" to runId
                    "workflow" to workflow.name
                    "note" to "工作流已开始执行，正在打开执行页"
                }.toString()
            } catch (t: Throwable) {
                toolError(ToolErrorCode.EXECUTION_FAILED, t.message ?: "启动失败", "suggestion" to "确认工作流校验通过且 AI 已配置")
            }
        }
    }

    private const val MAX_WORKFLOW_INPUT_CHARS = 20_000
    private const val MAX_WORKFLOW_INPUT_IMAGES = 9
}