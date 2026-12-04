package com.lingji.agent.workflow

import com.lingji.agent.model.Workflow
import com.lingji.agent.model.WorkflowNode

/**
 * 子工作流引用的解析、引用关系与环检测（跨端共享，纯函数，便于编辑器与运行器复用）。
 *
 * 引用以节点 Markdown 保存，不引入额外数据库字段：
 * - 保存/同步/单工作流导出天然携带引用；
 * - 运行时按 id 解析，名称快照仅在目标缺失或展示时使用。
 */
object WorkflowReferences {

    /** 运行记录里嵌套节点的路径分隔符：`父节点::子流程Id::子节点::...`。 */
    const val PATH_SEPARATOR = "::"

    /** 编辑器/展示用的层级分隔符。 */
    const val DISPLAY_SEPARATOR = " › "

    /** 解析引用：先按 id，再按名称快照兜底（改名后仍可运行，删除后返回 null）。 */
    fun resolve(ref: WorkflowMarkdown.SubWorkflowRef, workflows: Collection<Workflow>): Workflow? {
        if (ref.workflowId.isNotBlank()) {
            workflows.firstOrNull { it.id == ref.workflowId }?.let { return it }
        }
        if (ref.name.isNotBlank()) {
            return workflows.firstOrNull { it.name.equals(ref.name, ignoreCase = true) }
        }
        return null
    }

    fun refsOf(nodes: Iterable<WorkflowNode>): List<WorkflowMarkdown.SubWorkflowRef> =
        nodes.mapNotNull { WorkflowMarkdown.parse(it.markdown).subWorkflow }

    /** 按工作流聚合的子流程引用图；键为工作流 id。 */
    fun graphFrom(nodesByWorkflow: Map<String, List<WorkflowNode>>): Map<String, List<WorkflowMarkdown.SubWorkflowRef>> =
        nodesByWorkflow.mapValues { (_, nodes) -> refsOf(nodes) }

    /**
     * 哪些工作流引用了 [targetId]（或名称等于 [targetName]）。
     * 用于删除前提示；返回值是引用方的工作流 id，按名称排序交给调用方展示。
     */
    fun referencingWorkflowIds(
        nodesByWorkflow: Map<String, List<WorkflowNode>>,
        targetId: String,
        targetName: String? = null
    ): Set<String> = nodesByWorkflow.asSequence()
        .filter { (workflowId, _) -> workflowId != targetId }
        .filter { (_, nodes) ->
            refsOf(nodes).any { ref ->
                ref.workflowId == targetId ||
                    (targetName != null && ref.name.isNotBlank() && ref.name.equals(targetName, ignoreCase = true))
            }
        }
        .map { it.key }
        .toSet()

    /**
     * 把 [childId] 嵌入 [parentId] 是否会形成环：
     * 从 child 沿引用图能找到 parent 即为环（含 child == parent）。
     * 编辑器保存前调用；运行时另有访问栈兜底。
     */
    fun wouldCreateCycle(
        parentId: String,
        childId: String,
        nodesByWorkflow: Map<String, List<WorkflowNode>>,
        resolveByName: (String) -> String? = { null },
        resolveRef: ((WorkflowMarkdown.SubWorkflowRef) -> String?)? = null
    ): Boolean {
        if (parentId == childId) return true
        val graph = graphFrom(nodesByWorkflow)
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        queue += childId
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current == parentId) return true
            if (!visited.add(current)) continue
            graph[current].orEmpty().forEach { ref ->
                val next = resolveRef?.invoke(ref)
                    ?: ref.workflowId.ifBlank { resolveByName(ref.name) }
                if (!next.isNullOrBlank()) queue += next
            }
        }
        return false
    }

    /** 从 [startId] 出发可达的工作流 id（含自身），按广度优先顺序，供导出打包使用。 */
    fun reachableFrom(
        startId: String,
        nodesByWorkflow: Map<String, List<WorkflowNode>>,
        resolveByName: (String) -> String? = { null },
        resolveRef: ((WorkflowMarkdown.SubWorkflowRef) -> String?)? = null
    ): List<String> {
        val graph = graphFrom(nodesByWorkflow)
        val ordered = mutableListOf<String>()
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        queue += startId
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!visited.add(current)) continue
            ordered += current
            graph[current].orEmpty().forEach { ref ->
                val next = resolveRef?.invoke(ref)
                    ?: ref.workflowId.ifBlank { resolveByName(ref.name) }
                if (!next.isNullOrBlank()) queue += next
            }
        }
        return ordered
    }

    /** 运行记录中嵌套路径的编码：`父节点::子流程Id::子节点`。 */
    fun buildNodePath(segments: List<String>): String = segments.joinToString(PATH_SEPARATOR)

    fun parseNodePath(value: String): List<String> =
        if (!value.contains(PATH_SEPARATOR)) listOf(value) else value.split(PATH_SEPARATOR)

    /** 展示层把编码路径换成更易读的箭头，并略去中间的流程 id，只保留节点名。 */
    fun displayNodeName(value: String): String =
        if (!value.contains(PATH_SEPARATOR)) value else parseNodePath(value)
            .filterIndexed { index, _ -> index % 2 == 0 }
            .filter { it.isNotBlank() }
            .joinToString(DISPLAY_SEPARATOR)

    /**
     * 导入 / 复制工作流时把 `#子工作流` 里的旧 id 换成新 id（名称快照保留）。
     * 只改字段值行，不触碰正文，保证 Markdown 其余内容与图示不变。
     */
    fun rewriteRefIds(markdown: String, mapping: Map<String, String>): String {
        if (mapping.isEmpty() || !markdown.contains(WorkflowMarkdown.SUB_WORKFLOW_FIELD)) return markdown
        val lines = markdown.lines().toMutableList()
        var index = 0
        while (index < lines.size) {
            val trimmed = lines[index].trim()
            // 必须以 # 开头才是字段标题；「代理者」的值本身就是「子工作流」，不能误判
            val isHeader = trimmed.startsWith("#") &&
                trimmed.trimStart('#').trim() == WorkflowMarkdown.SUB_WORKFLOW_FIELD
            if (isHeader) {
                var valueIndex = index + 1
                while (valueIndex < lines.size && lines[valueIndex].isBlank()) valueIndex++
                if (valueIndex < lines.size) {
                    val ref = WorkflowMarkdown.SubWorkflowRef.decode(lines[valueIndex])
                    val newId = ref?.let { mapping[it.workflowId] }
                    if (ref != null && newId != null) {
                        lines[valueIndex] = ref.copy(workflowId = newId).encode()
                    }
                    index = valueIndex
                }
            }
            index++
        }
        return lines.joinToString("\n")
    }

    /** 生成不重名的节点名称；用于「添加工作流」自动命名。 */
    fun uniqueNodeName(base: String, existing: Collection<String>): String {
        val taken = existing.map { it.trim() }.toSet()
        if (base !in taken) return base
        var i = 2
        while ("$base ($i)" in taken) i++
        return "$base ($i)"
    }

    /**
     * 保存前检查：子流程节点是否会成环。
     * 返回空列表表示通过。目标缺失不阻止保存（可能随后同步下来或在导入包中缺失），
     * 运行时再给出明确的失败原因；成环必须阻止，否则执行一定死循环。
     */
    fun validateForSave(
        workflowId: String,
        nodes: List<Pair<String, String>>,
        nodesByWorkflow: Map<String, List<WorkflowNode>>,
        workflows: Collection<Workflow>
    ): List<String> {
        val errors = mutableListOf<String>()
        // 目标工作流列表 + 当前正在编辑的工作流（尚未落库的新节点）
        val graph = nodesByWorkflow.toMutableMap()
        graph[workflowId] = nodes.mapIndexed { index, (name, markdown) ->
            WorkflowNode("$workflowId#draft-$index", workflowId, index, name, markdown, 0L, 0L)
        }
        nodes.forEach { (name, markdown) ->
            val ref = WorkflowMarkdown.parse(markdown).subWorkflow ?: return@forEach
            val child = resolve(ref, workflows) ?: return@forEach
            if (wouldCreateCycle(workflowId, child.id, graph, resolveByName = { query ->
                workflows.firstOrNull { it.name.equals(query, ignoreCase = true) }?.id
            }, resolveRef = { value -> resolve(value, workflows)?.id })) {
                errors.add("子工作流节点「$name」会形成循环引用（${name} → 「${child.name}」）")
            }
        }
        return errors
    }
}
