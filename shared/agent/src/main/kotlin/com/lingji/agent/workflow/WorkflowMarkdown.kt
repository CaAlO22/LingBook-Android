package com.lingji.agent.workflow

/**
 * 工作流节点 Markdown 协议（跨端单一真源）。
 *
 * 每个节点是一篇 Markdown，四个强制字段（一级标题）：
 * - #描述：节点做什么，所有节点的描述组装成任务总览，注入每个节点的上下文
 * - #代理者：执行该节点的代理类型，决定分配的工具集
 * - #操作与结束条件：怎么做、何时离开
 * - #下个节点名称：跳转目标，多个用英文分号隔开；特殊值「结束」表示完成工作流
 *
 * 跳转目标显式命名，因此工作流支持分支与循环（引擎用访问次数上限防死循环）。
 * 图示以 Markdown 图片语法内嵌（data URI），运行时提取为多模态消息。
 *
 * 子工作流节点复用同一协议：代理者填「子工作流」，额外写 `#子工作流` 字段
 * （`工作流Id|名称快照`）。引用只作为节点内容保存，因此旧数据、云同步和
 * 单工作流导出包都不需要额外的数据库结构。
 */
object WorkflowMarkdown {

    const val END = "结束"

    /** 子工作流节点类型：代理者字段的特殊取值。 */
    const val SUB_WORKFLOW_AGENT = "子工作流"

    /** 子工作流引用字段；仅当代理者为 [SUB_WORKFLOW_AGENT] 时生效。 */
    const val SUB_WORKFLOW_FIELD = "子工作流"

    private val SUB_WORKFLOW_HEADER = Regex("""(?m)^#{1,6}\s*子工作流\s*$""")

    val FIELDS = listOf("描述", "代理者", "操作与结束条件", "下个节点名称")

    val TEMPLATE = """#描述

#代理者
手机操作
#操作与结束条件

#下个节点名称
结束""".trimIndent()

    /** 资产引用前缀：`lingji://img/<assetId>.<ext>`。 */
    const val ASSET_SCHEME = "lingji://img/"

    /** 注入模型上下文时图示的统一占位符；load_workflow 会把它改写成带编号的形式。 */
    const val IMAGE_PLACEHOLDER = "〔图示〕"

    /** 图示语法：兼容旧 data URI 与新的资产引用。group(1) 为原始引用/URI。 */
    private val IMAGE_REGEX = Regex(
        """!\[[^\]]*]\(((?:data:[^)]+)|(?:lingji://img/[^)\s]+))\)""",
        RegexOption.IGNORE_CASE
    )

    fun isAssetRef(value: String): Boolean = value.startsWith(ASSET_SCHEME, ignoreCase = true)

    /**
     * 子工作流引用：id 是运行时的权威定位，名称只是可读快照。
     * 被引用工作流改名后仍按 id 执行；删除后按名称兜底，仍找不到则运行失败。
     */
    data class SubWorkflowRef(
        val workflowId: String,
        val name: String
    ) {
        /** 写入 Markdown 的紧凑格式：`id|名称`。 */
        fun encode(): String = if (name.isBlank()) workflowId else "$workflowId|$name"

        companion object {
            fun decode(raw: String): SubWorkflowRef? {
                val value = raw.trim()
                if (value.isEmpty()) return null
                val sep = value.indexOf('|')
                if (sep < 0) return SubWorkflowRef(value, "")
                val id = value.substring(0, sep).trim()
                val name = value.substring(sep + 1).trim()
                if (id.isEmpty() && name.isEmpty()) return null
                return SubWorkflowRef(id, name)
            }
        }
    }

    data class Parsed(
        val description: String,
        val agent: String,
        val operations: String,
        val nextTargets: List<String>,
        val images: List<String>,
        /** 图示替换为占位符后的纯文本，用于注入模型上下文 */
        val plainMarkdown: String,
        /** 子工作流引用；只有代理者为 [SUB_WORKFLOW_AGENT] 时非空。 */
        val subWorkflow: SubWorkflowRef? = null
    ) {
        val isSubWorkflow: Boolean get() = subWorkflow != null
    }

    fun parse(markdown: String): Parsed {
        // 字段解析前先剔除图示：data URI 里含 "base64,;charset=..." 等分号，
        // 若混进「下个节点名称」会被 split(';') 切碎，导致合法跳转目标校验失败
        val source = IMAGE_REGEX.replace(markdown) { "" }
        val sections = mutableMapOf<String, StringBuilder>()
        var current: StringBuilder? = null
        for (line in source.lines()) {
            val trimmed = line.trim()
            val header = if (trimmed.startsWith("#")) trimmed.removePrefix("#").trim() else null
            // #子工作流 不是必填字段，但必须作为独立段落解析，否则内容会并入「代理者」
            if (header != null && (header in FIELDS || header == SUB_WORKFLOW_FIELD)) {
                current = sections.getOrPut(header) { StringBuilder() }
            } else {
                current?.appendLine(line)
            }
        }
        fun field(name: String) = sections[name]?.toString()?.trim().orEmpty()
        val targets = field("下个节点名称")
            .split(';', '；')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val images = IMAGE_REGEX.findAll(markdown).map { it.groupValues[1] }.toList()
        val plain = IMAGE_REGEX.replace(markdown) { IMAGE_PLACEHOLDER }
        val agent = field("代理者")
        val subWorkflow = if (agent == SUB_WORKFLOW_AGENT) {
            SubWorkflowRef.decode(field(SUB_WORKFLOW_FIELD))
        } else {
            null
        }
        return Parsed(
            description = field("描述"),
            agent = agent,
            operations = field("操作与结束条件"),
            nextTargets = targets,
            images = images,
            plainMarkdown = plain,
            subWorkflow = subWorkflow
        )
    }

    /**
     * 生成子工作流节点的标准 Markdown。
     * 名称快照只用于展示与引用失效提示，执行以 [SubWorkflowRef.workflowId] 为准。
     * [next] 默认「结束」只表示子流程跑完；父流程在该节点后仍有节点时，编排器会按顺序续跑。
     */
    fun subWorkflowMarkdown(
        ref: SubWorkflowRef,
        next: String = END,
        description: String = "顺序执行子工作流「${ref.name.ifBlank { ref.workflowId }}」的全部节点，完成后继续"
    ): String = buildString {
        append("#描述\n").append(description).append('\n')
        append("#代理者\n").append(SUB_WORKFLOW_AGENT).append('\n')
        append('#').append(SUB_WORKFLOW_FIELD).append('\n').append(ref.encode()).append('\n')
        append("#操作与结束条件\n按顺序执行子工作流的节点，全部完成后进入下一个节点；子流程失败或缺失时整个运行失败。\n")
        append("#下个节点名称\n").append(next)
    }

    /** 保存前校验；返回空列表表示通过。节点以 (名称, markdown) 传入。 */
    fun validate(
        nodes: List<Pair<String, String>>,
        agents: Map<String, List<String>> = WorkflowAgents.known
    ): List<String> {
        val errors = mutableListOf<String>()
        if (nodes.isEmpty()) {
            errors.add("工作流至少需要一个节点")
            return errors
        }
        val names = nodes.map { it.first.trim() }
        names.forEachIndexed { i, name ->
            if (name.isEmpty()) errors.add("第 ${i + 1} 个节点缺少名称")
        }
        names.filter { it.isNotEmpty() }.groupBy { it }.filter { it.value.size > 1 }.keys.forEach {
            errors.add("节点名称重复：「$it」")
        }
        val nameSet = names.toSet()
        nodes.forEach { (rawName, markdown) ->
            val name = rawName.trim().ifEmpty { "（未命名）" }
            val parsed = parse(markdown)
            FIELDS.forEach { field ->
                val value = when (field) {
                    "描述" -> parsed.description
                    "代理者" -> parsed.agent
                    "操作与结束条件" -> parsed.operations
                    else -> parsed.nextTargets.joinToString(";")
                }
                if (value.isBlank()) errors.add("节点「$name」缺少必填字段 #$field 或其内容为空")
            }
            if (parsed.agent == SUB_WORKFLOW_AGENT) {
                if (parsed.subWorkflow == null) {
                    errors.add("子工作流节点「$name」缺少 #$SUB_WORKFLOW_FIELD 引用（格式：工作流Id|名称）")
                }
            } else {
                if (parsed.agent.isNotBlank() && agents[parsed.agent.trim()] == null) {
                    errors.add("节点「$name」的代理者「${parsed.agent}」未知，当前可用：${agents.keys.joinToString(" / ")}")
                }
                if (SUB_WORKFLOW_HEADER.containsMatchIn(markdown)) {
                    errors.add("节点「$name」填写了 #$SUB_WORKFLOW_FIELD，但代理者不是「$SUB_WORKFLOW_AGENT」")
                }
            }
            parsed.nextTargets.forEach { target ->
                if (target != END && target !in nameSet) {
                    errors.add("节点「$name」的下个节点「$target」不存在（可用：${names.joinToString(" / ")} / $END）")
                }
            }
        }
        return errors
    }
}

/** 代理者注册表：代理类型 → 工具集。新增代理类型在此注册一行，或由平台传入自定义表。 */
object WorkflowAgents {
    const val PHONE = "手机操作"
    const val SUB_WORKFLOW = WorkflowMarkdown.SUB_WORKFLOW_AGENT

    val known: Map<String, List<String>> = mapOf(
        PHONE to listOf(
            "open_app", "dial", "share_text", "open_settings",
            "get_screen", "click", "pre_click", "type_text", "swipe", "global_action", "screenshot"
        ),
        // 子工作流节点不直接调用设备工具，由编排器逐节点执行被引用的工作流。
        SUB_WORKFLOW to emptyList()
    )

    fun toolsFor(agent: String): List<String>? = known[agent.trim()]
}
