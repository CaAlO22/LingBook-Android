package com.lingji.agent.conversation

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
    fun modelRole(role: String, proactiveSource: String, contextOnly: Boolean): String? = when {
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

    /**
     * 后台写入推进了会话 leaf 之后，界面持有的内存 leaf 是否应当跟随。
     *
     * 只有当新 leaf 是本分支的后代时才跟随：这时后台消息是「接在当前对话后面」的，
     * 不跟随就会让它变成兄弟分支，既看不见也不进上下文。
     * 若新 leaf 属于别的分支（用户已切换版本/分支），保持用户的分支，后台消息不抢 leaf。
     */
    fun followsBackgroundLeaf(
        currentLeaf: String?,
        persistedLeaf: String?,
        pathFromPersistedLeaf: List<String>
    ): Boolean {
        if (persistedLeaf == null) return false
        if (persistedLeaf == currentLeaf) return false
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
     * @return 新消息的 parent_id；会话为空时返回 null（首条消息）
     */
    fun replyParent(
        currentLeaf: String?,
        persistedLeaf: String?,
        pathFromPersistedLeaf: List<String>,
        visibleTailId: String?
    ): String? = when {
        followsBackgroundLeaf(currentLeaf, persistedLeaf, pathFromPersistedLeaf) -> persistedLeaf
        currentLeaf != null -> currentLeaf
        // 内存里没有 leaf（刚进会话或数据被外部改过）时，用界面最后一条气泡兜底，
        // 绝不能退回 null——那会把回复写成一个新的根节点，整段历史从上下文里消失。
        else -> visibleTailId
    }
}
