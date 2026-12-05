package com.lingji.agent.workflow

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.ImageStore
import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowNode
import com.lingji.agent.port.WorkflowAssetStore
import com.lingji.agent.port.WorkflowLauncher
import com.lingji.agent.port.WorkflowRunStore
import com.lingji.agent.port.WorkflowStore
import com.lingji.agent.tool.NoteImageSupport
import com.lingji.agent.tool.Tool
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.buildJsonArray
import com.lingji.agent.tool.buildJsonObject
import com.lingji.agent.tool.missingParameter
import com.lingji.agent.tool.paramBoolean
import com.lingji.agent.tool.paramString
import com.lingji.agent.tool.toolError
import java.util.UUID

/**
 * 工作流管理工具：主 agent 用它沉积经验（成功任务后建议保存）、
 * 维护与触发工作流。节点为 Markdown 文档（四强制字段），保存前统一校验。
 */
object WorkflowTools {

    private fun nodeFormatHint(agentName: String) =
        "每个节点是一篇 Markdown，必须包含四个一级标题字段：" +
            "#描述（节点做什么）、#代理者（当前填「$agentName」）、#操作与结束条件（怎么做、何时离开）、" +
            "#下个节点名称（跳转目标，多个用英文分号隔开；「结束」表示完成工作流，目标必须是已有节点名）。"

    fun create(
        store: WorkflowStore,
        runs: WorkflowRunStore,
        launcher: WorkflowLauncher,
        imageStore: ImageStore,
        assets: WorkflowAssetStore? = null,
        agentName: String = WorkflowAgents.PHONE
    ): List<Tool> = listOf(
        ListWorkflows(store),
        LoadWorkflow(store, imageStore, assets),
        SaveWorkflow(store, imageStore, assets, agentName),
        UpdateWorkflow(store, imageStore, assets),
        DeleteWorkflow(store, runs, assets),
        RunWorkflow(store, launcher, imageStore)
    )

    private suspend fun resolve(store: WorkflowStore, params: JsonObject): Workflow? {
        params.paramString("id")?.let { return store.byId(it) }
        params.paramString("name")?.let { return store.byName(it) }
        return null
    }

    private fun resolveError(): String = toolError(
        ToolErrorCode.OBJECT_NOT_FOUND,
        "工作流不存在",
        "suggestion" to "用 list_workflows 查看已有工作流的 id 与 name"
    )

    /** load_workflow 回填用的图片 token：`节点id#序号`，update_workflow 原样放进 image_refs 即可复用原图。 */
    private fun imageRef(nodeId: String, index: Int): String = "$nodeId#$index"

    private fun parseImageRef(token: String): Pair<String, Int>? {
        val sep = token.lastIndexOf('#')
        if (sep <= 0 || sep == token.length - 1) return null
        val index = token.substring(sep + 1).toIntOrNull() ?: return null
        val id = token.substring(0, sep)
        if (id.isEmpty() || index < 0) return null
        return id to index
    }

    /** old 中有、new 中不再出现（按多重集）的图片引用，用于删文件。 */
    private fun removedImages(old: List<String>, new: List<String>): List<String> {
        val remaining = new.groupingBy { it }.eachCount().toMutableMap()
        return old.filter { ref ->
            val count = remaining[ref] ?: 0
            if (count > 0) {
                remaining[ref] = count - 1
                false
            } else {
                true
            }
        }
    }

    /**
     * 解析 save 传入的 nodes 数组为模型。
     * image_numbers 引用的对话截图先落盘为工作流资产，Markdown 只写 `lingji://img/...` 引用；
     * 资产保存失败时回退原始 data URI，不丢图。
     */
    private suspend fun parseNodes(
        arr: JsonArray?,
        imageStore: ImageStore,
        assets: WorkflowAssetStore?,
        workflowId: String
    ): Pair<List<WorkflowNode>, String?> {
        if (arr == null || arr.size() == 0) return emptyList<WorkflowNode>() to "nodes 不能为空"
        val now = System.currentTimeMillis()
        val nodes = mutableListOf<WorkflowNode>()
        arr.forEachIndexed { i, element ->
            val obj = element.asJsonObject
            val name = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            var markdown = obj.get("markdown")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            if (name.isEmpty() || markdown.isEmpty()) {
                return emptyList<WorkflowNode>() to "第 ${i + 1} 个节点缺少 name 或 markdown"
            }
            obj.getAsJsonArray("image_numbers")?.forEach { num ->
                runCatching { imageStore.getImage(num.asInt) }.getOrNull()?.let { dataUri ->
                    val ref = assets?.save(workflowId, dataUri) ?: dataUri
                    markdown += "\n![图示]($ref)"
                }
            }
            nodes.add(
                WorkflowNode(
                    id = UUID.randomUUID().toString(),
                    workflowId = workflowId,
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
            return emptyList<WorkflowNode>() to errors.joinToString("；")
        }
        return nodes to null
    }

    private class ListWorkflows(private val store: WorkflowStore) : Tool {
        override val name = "list_workflows"
        override val description = "列出已保存的手机操控工作流（id、名称、描述、节点数）。" +
            "用户问「有哪些工作流」或运行/更新前先定位时使用。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject { }
        }

        override suspend fun execute(params: JsonObject): String {
            val workflows = store.all()
            val rows = workflows.map { it to store.nodes(it.id).size }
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

    private class LoadWorkflow(
        private val store: WorkflowStore,
        private val imageStore: ImageStore,
        private val assets: WorkflowAssetStore?
    ) : Tool {
        override val name = "load_workflow"
        override val description = "读取工作流的完整节点 Markdown。每个节点带 id 与 image_refs（图示回填 token），" +
            "Markdown 中图示以「〔图示#编号〕」占位，原图作为附图同时发给你（当前模型不支持图片时改为文字说明，不会静默丢弃）。id 与 name 二选一。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "id" to buildJsonObject { "type" to "string"; "description" to "工作流 ID（与 name 二选一）" }
                "name" to buildJsonObject { "type" to "string"; "description" to "工作流名称（与 id 二选一）" }
            }
        }

        /**
         * 把 WorkflowMarkdown 的统一占位「〔图示〕」按注入结果改写成「〔图示#编号〕」。
         * 编号取自全局顺序的 [numbers]，与 `image_numbers` 一一对应；未注入的标「未附图」，
         * 让模型知道这里有图但看不到，而不是以为自己已经看过。
         */
        private fun numberImages(plain: String, numbers: List<Int?>, from: Int): String {
            var index = from
            val sb = StringBuilder()
            var rest = plain
            while (true) {
                val at = rest.indexOf(WorkflowMarkdown.IMAGE_PLACEHOLDER)
                if (at < 0) {
                    sb.append(rest)
                    break
                }
                sb.append(rest.take(at))
                val number = numbers.getOrNull(index)
                index += 1
                sb.append(if (number != null) "〔图示#$number〕" else "〔图示$index·未附图〕")
                rest = rest.substring(at + WorkflowMarkdown.IMAGE_PLACEHOLDER.length)
            }
            return sb.toString()
        }

        override suspend fun execute(params: JsonObject): String {
            val workflow = resolve(store, params) ?: return resolveError()
            val nodes = store.nodes(workflow.id)
            val parsedNodes = nodes.map { WorkflowMarkdown.parse(it.markdown) }
            // 先按节点顺序收齐全部图示引用，再一次性解析注入，正文编号才与 image_numbers 对齐
            val resolved = parsedNodes.flatMap { parsed ->
                parsed.images.map { image ->
                    if (WorkflowMarkdown.isAssetRef(image)) {
                        // 资产引用要读文件还原成完整 data URI，读不到就当缺失（标未附图），绝不截断
                        runCatching { assets?.read(workflow.id, image) }.getOrNull()
                    } else {
                        image // 旧数据内联 data URI，本身就是完整图片
                    }
                }
            }
            val payload = NoteImageSupport.attachResolved(resolved, imageStore)
            var consumed = 0
            val result = buildJsonObject {
                "id" to workflow.id
                "name" to workflow.name
                "description" to workflow.description
                "nodes" to buildJsonArray {
                    parsedNodes.forEachIndexed { nodeIndex, parsed ->
                        val node = nodes[nodeIndex]
                        val count = parsed.images.size
                        val start = consumed
                        consumed += count
                        +buildJsonObject {
                            "id" to node.id
                            "order_index" to node.orderIndex
                            "name" to node.name
                            "markdown" to numberImages(parsed.plainMarkdown, payload.numbers, start)
                            "image_count" to count
                            "image_refs" to buildJsonArray {
                                parsed.images.forEachIndexed { index, image ->
                                    // 资产引用本身即回填 token；旧 data URI 继续用 节点id#序号 兼容
                                    +if (WorkflowMarkdown.isAssetRef(image)) image else imageRef(node.id, index)
                                }
                            }
                        }
                    }
                }
                "image_count" to resolved.size
            }
            NoteImageSupport.renderInto(result, payload)
            return result.toString()
        }
    }

    private class SaveWorkflow(
        private val store: WorkflowStore,
        private val imageStore: ImageStore,
        private val assets: WorkflowAssetStore?,
        private val agentName: String
    ) : Tool {
        override val name = "save_workflow"
        override val description = "把一次成功的多步手机操作沉淀为工作流。nodes 按顺序传数组，每节点含 name（节点名称，跳转靠它引用）" +
            "与 markdown（节点文档）。${nodeFormatHint(agentName)} " +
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
            if (store.byName(name) != null) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "已存在同名工作流「$name」",
                    "suggestion" to "改用 update_workflow 更新，或换一个名称"
                )
            }
            val description = params.paramString("description") ?: ""
            val now = System.currentTimeMillis()
            val workflow = Workflow(
                id = UUID.randomUUID().toString(),
                name = name,
                description = description,
                createdAt = now,
                updatedAt = now
            )
            val (nodes, error) = parseNodes(params.getAsJsonArray("nodes"), imageStore, assets, workflow.id)
            if (error != null) {
                return toolError(ToolErrorCode.INVALID_PARAMETER, error, "suggestion" to "按错误提示修正节点 Markdown 后重试")
            }
            store.insert(workflow)
            nodes.forEach { store.insertNode(it) }
            return buildJsonObject {
                "id" to workflow.id
                "name" to name
                "node_count" to nodes.size
            }.toString()
        }
    }

    private class UpdateWorkflow(
        private val store: WorkflowStore,
        private val imageStore: ImageStore,
        private val assets: WorkflowAssetStore?
    ) : Tool {
        override val name = "update_workflow"
        override val description = "更新工作流。优先按节点 id 增量 patch：nodes 每项传 id 时只更新传入字段，" +
            "未传的 name / markdown 原样保留（markdown 里已有的图示不会丢）；不带 id 的项作为新节点创建；" +
            "全部不带 id 时为兼容旧用法整体替换节点。image_refs 回填 load_workflow 返回的图片 token 可复用原图，" +
            "image_numbers 引用本次对话截图。若更新后图示数量少于原值，必须显式传 allow_image_removal=true，" +
            "否则报错且不保存。运行中发现步骤过时时，结束后应建议用户更新。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "id" to buildJsonObject { "type" to "string"; "description" to "工作流 ID（与 name 二选一）" }
                "name" to buildJsonObject { "type" to "string"; "description" to "按名称定位（与 id 二选一）" }
                "new_name" to buildJsonObject { "type" to "string"; "description" to "新名称（可选）" }
                "description" to buildJsonObject { "type" to "string"; "description" to "新描述（可选）" }
                "allow_image_removal" to buildJsonObject {
                    "type" to "boolean"
                    "description" to "显式允许减少/删除节点图示（默认 false，图示变少会报错且不保存）"
                }
                "nodes" to buildJsonObject {
                    "type" to "array"
                    "description" to "节点数组；带 id 的项按节点 patch，不带 id 的项为新节点"
                    "items" to buildJsonObject {
                        "type" to "object"
                        "properties" to buildJsonObject {
                            "id" to buildJsonObject { "type" to "string"; "description" to "已有节点 id（来自 load_workflow）" }
                            "name" to buildJsonObject { "type" to "string"; "description" to "节点名称（patch 时可省略）" }
                            "markdown" to buildJsonObject {
                                "type" to "string"
                                "description" to "节点 Markdown，含四个强制字段（patch 时省略则保留原内容与图示）"
                            }
                            "image_numbers" to buildJsonObject {
                                "type" to "array"
                                "items" to buildJsonObject { "type" to "integer" }
                            }
                            "image_refs" to buildJsonObject {
                                "type" to "array"
                                "description" to "load_workflow 返回的图片 token（节点id#序号），原样回填以复用原图"
                                "items" to buildJsonObject { "type" to "string" }
                            }
                        }
                    }
                }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val workflow = resolve(store, params) ?: return resolveError()
            val newName = params.paramString("new_name") ?: workflow.name
            val newDescription = params.paramString("description") ?: workflow.description
            val allowImageRemoval = params.paramBoolean("allow_image_removal") == true
            val now = System.currentTimeMillis()
            val nodesArr = params.getAsJsonArray("nodes")
            if (nodesArr == null) {
                store.update(workflow.id, newName, newDescription, now)
                val unchangedCount = store.nodes(workflow.id).size
                return buildJsonObject {
                    "success" to true
                    "id" to workflow.id
                    "name" to newName
                    "node_count" to unchangedCount
                }.toString()
            }
            if (nodesArr.size() == 0) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "nodes 不能为空",
                    "suggestion" to "省略 nodes 只改名称/描述，或提供节点数组"
                )
            }

            val existing = store.nodes(workflow.id)
            val existingById = existing.associateBy { it.id }
            val patchMode = nodesArr.any { it.asJsonObject.paramString("id") != null }
            val finalNodes = if (patchMode) existing.associateBy { it.id }.toMutableMap() else mutableMapOf<String, WorkflowNode>()
            val persistNodes = mutableListOf<WorkflowNode>()
            val imageLossErrors = mutableListOf<String>()
            val assetsToDelete = mutableListOf<String>()
            var nextOrder = (existing.maxOfOrNull { it.orderIndex } ?: -1) + 1

            nodesArr.forEachIndexed { i, element ->
                val obj = element.asJsonObject
                val itemId = obj.paramString("id")
                val name = obj.paramString("name")
                val markdown = obj.paramString("markdown")

                // image_numbers：本次对话截图（落盘为资产）；image_refs：load_workflow 回填的原图 token
                val appended = StringBuilder()
                obj.getAsJsonArray("image_numbers")?.forEach { num ->
                    runCatching { imageStore.getImage(num.asInt) }.getOrNull()?.let { dataUri ->
                        val ref = assets?.save(workflow.id, dataUri) ?: dataUri
                        appended.append("\n![图示]($ref)")
                    }
                }
                obj.getAsJsonArray("image_refs")?.forEach { refElement ->
                    val token = runCatching { refElement.asString }.getOrNull()
                        ?: return toolError(
                            ToolErrorCode.INVALID_PARAMETER,
                            "图片引用格式错误",
                            "suggestion" to "原样回填 load_workflow 返回的 image_refs"
                        )
                    if (WorkflowMarkdown.isAssetRef(token)) {
                        appended.append("\n![图示]($token)")
                    } else {
                        val (refId, index) = parseImageRef(token)
                            ?: return toolError(
                                ToolErrorCode.INVALID_PARAMETER,
                                "图片引用格式错误：$token",
                                "suggestion" to "原样回填 load_workflow 返回的 image_refs"
                            )
                        val source = existingById[refId] ?: store.nodeById(refId)
                        val image = source?.let { WorkflowMarkdown.parse(it.markdown).images.getOrNull(index) }
                            ?: return toolError(
                                ToolErrorCode.INVALID_PARAMETER,
                                "图片引用不存在：$token",
                                "suggestion" to "重新调用 load_workflow 获取最新 image_refs"
                            )
                        appended.append("\n![图示]($image)")
                    }
                }

                if (itemId != null) {
                    val old = existingById[itemId] ?: return toolError(
                        ToolErrorCode.OBJECT_NOT_FOUND,
                        "节点 id 不存在：$itemId",
                        "suggestion" to "用 load_workflow 查看最新节点 id；新建节点请省略 id"
                    )
                    if (markdown == null && appended.isNotEmpty()) {
                        return toolError(
                            ToolErrorCode.INVALID_PARAMETER,
                            "节点「${old.name}」未传 markdown，图示已原样保留，无需再传 image_refs/image_numbers",
                            "suggestion" to "省略 image_refs/image_numbers，或同时传新的 markdown"
                        )
                    }
                    val finalMarkdown = if (markdown != null) markdown + appended.toString() else old.markdown
                    if (markdown != null) {
                        val oldImages = WorkflowMarkdown.parse(old.markdown).images
                        val newImages = WorkflowMarkdown.parse(finalMarkdown).images
                        if (newImages.size < oldImages.size && !allowImageRemoval) {
                            imageLossErrors.add("节点「${old.name}」图示将从 ${oldImages.size} 张减为 ${newImages.size} 张")
                        }
                        if (allowImageRemoval) {
                            assetsToDelete += removedImages(oldImages, newImages)
                        }
                    }
                    val node = old.copy(name = name ?: old.name, markdown = finalMarkdown, updatedAt = now)
                    finalNodes[node.id] = node
                    persistNodes.add(node)
                } else {
                    if (name == null || markdown == null) {
                        return toolError(
                            ToolErrorCode.INVALID_PARAMETER,
                            "第 ${i + 1} 个新节点缺少 name 或 markdown",
                            "suggestion" to "新建节点需同时提供 name 与 markdown"
                        )
                    }
                    val orderIndex = if (patchMode) nextOrder else i
                    if (patchMode) nextOrder += 1
                    val node = WorkflowNode(
                        id = UUID.randomUUID().toString(),
                        workflowId = workflow.id,
                        orderIndex = orderIndex,
                        name = name,
                        markdown = markdown + appended.toString(),
                        createdAt = now,
                        updatedAt = now
                    )
                    finalNodes[node.id] = node
                    persistNodes.add(node)
                }
            }

            if (!patchMode) {
                val oldImages = existing.flatMap { WorkflowMarkdown.parse(it.markdown).images }
                val newImages = persistNodes.flatMap { WorkflowMarkdown.parse(it.markdown).images }
                if (newImages.size < oldImages.size && !allowImageRemoval) {
                    imageLossErrors.add("整组替换后图示将从 ${oldImages.size} 张减为 ${newImages.size} 张")
                }
                if (allowImageRemoval) {
                    assetsToDelete += removedImages(oldImages, newImages)
                }
            }

            val orderedFinal = finalNodes.values.sortedBy { it.orderIndex }
            val errors = WorkflowMarkdown.validate(orderedFinal.map { it.name to it.markdown })
            if (imageLossErrors.isNotEmpty()) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "更新会丢失图示：" + imageLossErrors.joinToString("；"),
                    "suggestion" to "保留原图示；确需删除请显式传 allow_image_removal=true"
                )
            }
            if (errors.isNotEmpty()) {
                return toolError(ToolErrorCode.INVALID_PARAMETER, errors.joinToString("；"), "suggestion" to "按错误提示修正节点 Markdown 后重试")
            }

            store.update(workflow.id, newName, newDescription, now)
            if (patchMode) {
                persistNodes.forEach { node ->
                    if (existingById.containsKey(node.id)) store.updateNode(node) else store.insertNode(node)
                }
            } else {
                store.deleteNodes(workflow.id)
                persistNodes.forEach { store.insertNode(it) }
            }
            // 显式允许删图后，清理已不再被任何节点引用的资产文件
            if (allowImageRemoval) {
                assetsToDelete.filter { WorkflowMarkdown.isAssetRef(it) }
                    .distinct()
                    .forEach { assets?.delete(workflow.id, it) }
            }
            val nodeCount = store.nodes(workflow.id).size
            return buildJsonObject {
                "success" to true
                "id" to workflow.id
                "name" to newName
                "node_count" to nodeCount
            }.toString()
        }
    }

    private class DeleteWorkflow(
        private val store: WorkflowStore,
        private val runs: WorkflowRunStore,
        private val assets: WorkflowAssetStore?
    ) : Tool {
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
            val workflow = resolve(store, params) ?: return resolveError()
            val active = runs.active().any { it.workflowId == workflow.id }
            if (active) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "该工作流有正在执行/暂停的运行，不能删除",
                    "suggestion" to "等运行结束或在执行页终止后再删"
                )
            }
            store.deleteNodes(workflow.id)
            store.delete(workflow.id)
            assets?.deleteWorkflow(workflow.id)
            return buildJsonObject { "deleted" to true; "name" to workflow.name }.toString()
        }
    }

    private class RunWorkflow(
        private val store: WorkflowStore,
        private val launcher: WorkflowLauncher,
        private val imageStore: ImageStore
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
            val workflow = resolve(store, params) ?: return resolveError()
            return try {
                val input = params.paramString("input").orEmpty().take(MAX_WORKFLOW_INPUT_CHARS)
                val images = params.getAsJsonArray("image_numbers")
                    ?.mapNotNull { runCatching { it.asInt }.getOrNull() }
                    ?.distinct()
                    ?.take(MAX_WORKFLOW_INPUT_IMAGES)
                    ?.mapNotNull { imageStore.getImage(it) }
                    .orEmpty()
                // 明确标记为 agent 发起：运行结束后共享层会把结果回传给发起方 agent
                val runId = launcher.start(
                    workflow.id,
                    input = input,
                    inputImages = images,
                    origin = WorkflowRunOrigin.AGENT
                )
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
