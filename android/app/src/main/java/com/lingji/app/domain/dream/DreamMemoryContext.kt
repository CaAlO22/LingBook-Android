package com.lingji.app.domain.dream

/**
 * 注入给 dream 的记忆上下文。
 *
 * profile 单独成段且**只读**：模型只有看得见档案，才不会把已经确认过的信息再做成一条
 * 「要不要记住」；这一段不输出条目 id，也不进 `memory_maintenance` 候选，
 * 落库侧另有类别闸门（见 DreamCoordinator.persist），双保险防止档案被自动删改。
 */
object DreamMemoryContext {

    const val PROFILE_TITLE = "【用户档案（勿重复提问）】"
    const val MEMORY_TITLE = "【现有记忆（非 profile，可维护）】"

    /** 渲染用的记忆行；`createdOn` 是 yyyy-MM-dd，由调用方格式化，domain 层不碰日期类型。 */
    data class Line(val id: String, val category: String, val createdOn: String, val content: String)

    fun render(profiles: List<Line>, maintainable: List<Line>): String = buildString {
        append(PROFILE_TITLE).append('\n')
        append("已确认的档案信息，只读：不参与整理，也不要再问用户是否要记住。\n")
        append(
            profiles.joinToString("\n") { line -> "- (${line.createdOn}) ${line.content}" }
                .ifBlank { "（暂无）" }
        )
        append('\n').append('\n')
        append(MEMORY_TITLE).append('\n')
        append(
            maintainable.joinToString("\n") { line ->
                "- [${line.id}] (${line.category} ${line.createdOn}) ${line.content}"
            }.ifBlank { "（暂无）" }
        )
    }
}
