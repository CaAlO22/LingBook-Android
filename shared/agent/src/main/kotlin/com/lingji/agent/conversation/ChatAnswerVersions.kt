package com.lingji.agent.conversation

/**
 * 消息树里参与「同轮多版本」判断的最小行信息。
 *
 * 只取规则需要的字段，不引用 Room 实体：两端都能直接映射，纯 JVM 可单测。
 *
 * @param timestamp 版本排序键（与落库行的 timestamp 一致）
 * @param proactiveSource 主动来源标记（Android 的 proactive_type）：非空即「灵记 · ××」独立气泡，不是某一轮的版本
 * @param contextOnly 只进上下文、不渲染的行（工作流运行回执）：它自成一个回合的起点
 */
data class ChatTurnRow(
    val id: String,
    val parentId: String?,
    val role: String,
    val timestamp: Long = 0L,
    val proactiveSource: String = "",
    val contextOnly: Boolean = false
)

/**
 * 同一轮 agent 回答的多版本归组。
 *
 * 版本在消息树里的正确形态是**兄弟**：用户消息 U 之下，每一版回答（连同它自己的工具调用、中途发言）
 * 各占一支；会话的 active_leaf_id 决定当前选中哪一版，界面只渲染活动路径，因此同时只有一条回答气泡。
 *
 * 3.2.0 及以前的「重新生成」把新答案挂到了被它取代的旧答案**下面**（U → 旧答 → 新答），于是两条回答
 * 同时落在活动路径上（页面平铺），也没有可切的兄弟版本。本对象把两种形态统一成
 * 「同一回合锚点下的回答行序列」，让旧数据不改写也能收成一组、可左右切换：
 *
 * - **回合锚点** = 沿父链上溯遇到的第一个回合起点：真正的用户消息，或工作流回执这种只进上下文的伪用户行；
 * - **版本序列** = 同锚点下的全部回答行，按 timestamp 升序，末条最新；
 * - **需要收起的行** = 同一回合段里出现两条以上回答时，锚点之后到倒数第二条回答为止的整段（旧答案 + 只属于它的中间行）。
 *
 * 判定刻意保持保守：主动消息（有来源标记）、回执汇报轮（锚点是 context_only 行）、以及上溯不到用户消息的
 * 纯系统链（提醒收件箱）都不参与归组 —— 判不准就保持原样平铺，绝不误合并。
 * 只做读侧归组，不新增列、不新建表、不写库，因此没有迁移与回滚问题，云同步协议也不动。
 */
object ChatAnswerVersions {

    /** 参与版本归组的行：agent 的正式回答。主动消息与只进上下文的回执行都不是版本。 */
    fun isAnswerRow(row: ChatTurnRow): Boolean =
        row.role == ChatContextPolicy.ROLE_ASSISTANT && row.proactiveSource.isEmpty() && !row.contextOnly

    /** 回合起点行：真正的用户消息，或只进上下文的伪用户行（工作流回执）。 */
    fun isTurnAnchorRow(row: ChatTurnRow): Boolean =
        row.contextOnly || (row.role == ChatContextPolicy.ROLE_USER && row.proactiveSource.isEmpty())

    /** 回合起点行 id：沿父链上溯的第一个用户消息 / 只进上下文的伪用户行；上溯不到返回 null（不参与归组）。 */
    fun turnAnchorId(rows: List<ChatTurnRow>, rowId: String): String? =
        anchorOf(index(rows), rowId)

    /**
     * 该回合的版本序列（回答行 id，按 timestamp 升序，末条即最新）。
     *
     * 只有一条回答时返回单元素列表，由调用方自己判断是否需要显示切换箭头。
     */
    fun turnVersionIds(rows: List<ChatTurnRow>, anchorId: String): List<String> {
        val byId = index(rows)
        return rows.filter { isAnswerRow(it) && anchorOf(byId, it.id) == anchorId }
            .sortedWith(compareBy({ it.timestamp }, { it.id }))
            .map { it.id }
    }

    /**
     * 活动路径上应当收起的行 id：被同轮新版本取代的旧回答，以及只属于那一版的中间行
     * （工具调用、中途发言、监督者提示）。
     *
     * 只有「同一回合段里出现两条以上回答」时才收起，即旧版重新生成留下的链式形态；兄弟形态的新数据
     * 每组在路径上只有一条回答，返回空集。锚点之前的行（主动消息链、没有用户上文的旧根链）一律不动，
     * 判不准就保持平铺。收起只影响渲染与上下文，不删任何行，切回旧版本仍然可用。
     */
    fun hiddenPathIds(rows: List<ChatTurnRow>, pathIds: List<String>): Set<String> {
        val byId = index(rows)
        if (byId.isEmpty() || pathIds.isEmpty()) return emptySet()
        // 按锚点把路径切成回合段；段首就是锚点行本身
        val segments = LinkedHashMap<String, MutableList<String>>()
        var current: MutableList<String>? = null
        for (id in pathIds) {
            val row = byId[id] ?: continue
            if (isTurnAnchorRow(row)) {
                current = mutableListOf(id)
                segments[id] = current
            } else if (current != null) {
                current.add(id)
            }
            // current == null：锚点之前的历史行，不参与归组
        }
        val hidden = mutableSetOf<String>()
        for ((_, segment) in segments) {
            val answerIdx = segment.indices.filter { byId[segment[it]]?.let(::isAnswerRow) == true }
            if (answerIdx.size < 2) continue
            // 只保留最后一版：锚点之后到「倒数第二条回答」为止整段收起
            val stopAt = answerIdx[answerIdx.size - 2]
            for (i in 1..stopAt) hidden += segment[i]
        }
        return hidden
    }

    /**
     * 切到 [versionId] 这一版时，活动 leaf 不允许进入的行 id 集合（连同其整支子树）。
     *
     * 兄弟形态下其它版本不是本版的后代，返回空集，下探照旧走到该支末端（保留本版之后的对话）。
     * 链式旧数据里新版是旧版的后代：不挡住通往新版的那一支，回退 leaf 会立刻顺着它下探回最新版，
     * 表现为「箭头点了没反应」。
     */
    fun blockedBranchIds(
        rows: List<ChatTurnRow>,
        versionId: String,
        otherVersionIds: List<String>
    ): Set<String> {
        val byId = index(rows)
        if (versionId !in byId) return emptySet()
        val children = rows.groupBy { it.parentId }
        val branchRoots = mutableSetOf<String>()
        for (other in otherVersionIds) {
            if (other == versionId) continue
            var cur = byId[other] ?: continue
            val seen = mutableSetOf<String>()
            while (seen.add(cur.id)) {
                val parentId = cur.parentId ?: break
                if (parentId == versionId) {
                    branchRoots += cur.id
                    break
                }
                cur = byId[parentId] ?: break
            }
        }
        if (branchRoots.isEmpty()) return emptySet()
        val blocked = branchRoots.toMutableSet()
        val stack = ArrayDeque(branchRoots)
        while (stack.isNotEmpty()) {
            val id = stack.removeFirst()
            children[id]?.forEach { if (blocked.add(it.id)) stack.addLast(it.id) }
        }
        return blocked
    }

    private fun index(rows: List<ChatTurnRow>): Map<String, ChatTurnRow> = rows.associateBy { it.id }

    private fun anchorOf(byId: Map<String, ChatTurnRow>, rowId: String): String? {
        var cur = byId[rowId]?.parentId
        val seen = mutableSetOf<String>()
        while (cur != null && seen.add(cur)) {
            val row = byId[cur] ?: return cur
            if (isTurnAnchorRow(row)) return cur
            cur = row.parentId
        }
        return null
    }
}
