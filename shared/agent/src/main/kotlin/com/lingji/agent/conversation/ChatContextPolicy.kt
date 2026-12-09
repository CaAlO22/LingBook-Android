package com.lingji.agent.conversation

import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ContentPart
import com.lingji.agent.llm.TextContentPart

/**
 * 会话落库行与模型上下文/分支归属的统一规则。
 *
 * 两端（Android 的 `home_messages`、桌面的 conversations/messages）都把「对话」存成一棵树：
 * 每行有 parent，会话有一个活动路径末端 leaf。规则集中在这里，避免一端「界面上看得见、
 * 模型里看不到」——那正是「对话接不上」的直接成因。
 *
 * 纯 Kotlin，无平台依赖，可直接被两端单元测试覆盖。
 */
object ChatContextPolicy {

    const val ROLE_USER = "user"
    const val ROLE_ASSISTANT = "assistant"
    const val ROLE_SYSTEM = "system"

    /** 回合内的中间行：只在界面显示过程，不进下一轮上下文。 */
    const val ROLE_TOOL = "tool"
    const val ROLE_NOTE = "note"

    /**
     * 落库行进入下一轮模型上下文时应使用的角色；返回 null 表示不进入。
     *
     * @param role 落库角色
     * @param proactiveSource 主动来源标记（Android 的 proactive_type：PASSIVE/CHAT/URGENT/NOTICE/CONFIRM），
     *   非空表示这一行界面上就是「灵记 · ××」气泡，用户会当成对话内容来回应。
     *   新增来源类型只要保持非空即可，下面的规则按「有没有来源标记」判断，不需要逐个枚举。
     * @param contextOnly 只进上下文、不渲染的行（工作流结束回执），按用户输入注入。
     */
    fun modelRole(
        role: String,
        proactiveSource: String,
        contextOnly: Boolean,
        eventKey: String? = null
    ): String? = when {
        isInternalNotice(role, eventKey) -> null
        contextOnly -> ROLE_USER
        role == ROLE_TOOL || role == ROLE_NOTE -> null
        // 主动消息是灵记自己说出去的话：必须以 assistant 身份回到上下文，
        // 否则用户回一句「记吧」「好的」在上文里没有任何指代对象。
        // CONFIRM（dream 的待确认问句）尤其依赖这条：它就是等着用户回一句才落库的。
        role == ROLE_SYSTEM && proactiveSource.isNotEmpty() -> ROLE_ASSISTANT
        // 普通 system 行是内部提示（人格、监督者说明等），不冒充对话内容。
        role == ROLE_SYSTEM -> null
        else -> role
    }

    fun isInternalNotice(role: String, eventKey: String?): Boolean =
        role == ROLE_SYSTEM && eventKey != null &&
            eventKey.startsWith("notice:") && eventKey.endsWith(":due")

    /**
     * 后台写入推进了会话 leaf 之后，界面持有的内存 leaf 是否应当跟随。
     *
     * 只有当新 leaf 是本分支的后代时才跟随：这时后台消息是「接在当前对话后面」的，
     * 不跟随就会让它变成兄弟分支，既看不见也不进上下文。
     * 若新 leaf 属于别的分支（用户已切换版本/分支），保持用户的分支，后台消息不抢 leaf。
     *
     * @param supersededLeafIds 「重新生成」进行中被收起的旧回合行 id 快照（重试开始时树上存在的行）。
     *   重试故意不提前推进数据库 leaf（进程中断时旧答案仍能回退），所以整段生成期间 DB leaf 一直停在
     *   被替换的旧答案上。它是「即将被新版本取代的旧答案」，不是「接在当前对话后面的新后台消息」：
     *   跟随它会让旧答案重新挤回活动路径（界面上两条回答平铺），也会让新答案挂到旧答案之后而不是
     *   它的兄弟版本（版本计数恒为 1，切不回旧版）。因此这条 leaf 一律不跟随、不挂载。
     */
    fun followsBackgroundLeaf(
        currentLeaf: String?,
        persistedLeaf: String?,
        pathFromPersistedLeaf: List<String>,
        supersededLeafIds: Set<String> = emptySet()
    ): Boolean {
        if (persistedLeaf == null) return false
        if (persistedLeaf == currentLeaf) return false
        if (persistedLeaf in supersededLeafIds) return false
        if (currentLeaf == null) return pathFromPersistedLeaf.isNotEmpty()
        return currentLeaf in pathFromPersistedLeaf
    }

    /**
     * 用户回复应挂的父行：界面正在显示的那条路径末端。
     *
     * @param currentLeaf 界面/内存里的 leaf
     * @param persistedLeaf 数据库里的 leaf
     * @param pathFromPersistedLeaf 数据库 leaf 回溯到根的行 id 列表
     * @param visibleTailId 界面路径最后一条气泡的 id；无法确定时传 null
     * @param supersededLeafIds 重试进行中被收起的旧回合行 id，见 [followsBackgroundLeaf]
     * @return 新消息的 parent_id；会话为空时返回 null（首条消息）
     */
    fun replyParent(
        currentLeaf: String?,
        persistedLeaf: String?,
        pathFromPersistedLeaf: List<String>,
        visibleTailId: String?,
        supersededLeafIds: Set<String> = emptySet()
    ): String? = when {
        followsBackgroundLeaf(currentLeaf, persistedLeaf, pathFromPersistedLeaf, supersededLeafIds) -> persistedLeaf
        currentLeaf != null -> currentLeaf
        // 内存里没有 leaf（刚进会话或数据被外部改过）时，用界面最后一条气泡兜底，
        // 绝不能退回 null——那会把回复写成一个新的根节点，整段历史从上下文里消失。
        else -> visibleTailId
    }

    /**
     * 回传模型前把连续同角色消息并成一条。
     *
     * 主动会话的活动路径常常以「灵记自己说的话」开头，一条主动消息就是一条 assistant 行
     * （见 [modelRole]）。连续几条主动消息会让请求里出现「assistant 后面还是 assistant」，
     * 上游直接 400「an assistant message must follow a user message」——用户看到的就是
     * 「我发了消息，agent 一句话都没有」，而界面上那条报错气泡才是真正的原因。
     *
     * 只合并 user / assistant，且两边都没有 tool_calls：工具调用必须和它的 tool 结果成对，
     * tool 行本身也允许连续（并行调用），都不能动。
     */
    fun mergeConsecutiveRoles(messages: List<ChatMessage>): List<ChatMessage> {
        if (messages.size < 2) return messages
        val merged = mutableListOf<ChatMessage>()
        for (msg in messages) {
            val last = merged.lastOrNull()
            if (last != null && last.role == msg.role && last.role in MERGEABLE_ROLES &&
                last.tool_calls.isNullOrEmpty() && msg.tool_calls.isNullOrEmpty()
            ) {
                merged[merged.lastIndex] = last.copy(content = joinContent(last.content, msg.content))
            } else {
                merged.add(msg)
            }
        }
        return merged
    }

    fun normalizeForRequest(messages: List<ChatMessage>): List<ChatMessage> {
        val merged = mergeConsecutiveRoles(messages)
        val firstTurn = merged.indexOfFirst { it.role != ROLE_SYSTEM }
        if (firstTurn < 0 || merged[firstTurn].role != ROLE_ASSISTANT) return merged
        // 主动会话没有用户开场；仅在请求中补协议起点，不伪造用户发言或改写助手身份。
        return merged.toMutableList().apply {
            add(firstTurn, ChatMessage(ROLE_USER, "【主动会话上下文】以下历史消息由助手主动发送，之前没有用户提问。"))
        }
    }

    private val MERGEABLE_ROLES = setOf(ROLE_USER, ROLE_ASSISTANT)

    /** 纯文本直接换行拼接；带图片时把文本转成 text part 一起拼，避免丢图。 */
    private fun joinContent(first: Any?, second: Any?): Any? {
        val parts = contentParts(first) + contentParts(second)
        if (parts.isEmpty()) return null
        val texts = parts.filterIsInstance<TextContentPart>()
        return if (texts.size == parts.size) texts.joinToString("\n\n") { it.text } else parts
    }

    private fun contentParts(content: Any?): List<ContentPart> = when (content) {
        null -> emptyList()
        is String -> if (content.isBlank()) emptyList() else listOf(TextContentPart(text = content))
        is List<*> -> content.filterIsInstance<ContentPart>()
        else -> listOf(TextContentPart(text = content.toString()))
    }
}
