package com.lingji.app.domain.tool

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * 单笔记范围工具注册表：过滤工具子集，移除 subject_id 参数（LLM 无感知），
 * 执行时自动注入当前笔记的 subject_id。
 */
class ScopedToolRegistry(
    private val toolRegistry: ToolRegistry,
    private val subjectId: String,
    private val allowedToolNames: Set<String>
) {
    private val tools: List<Tool> = toolRegistry.getAllTools()
        .filter { it.name in allowedToolNames }

    /** 转为 OpenAI function-calling 格式，subject_id 参数已从 schema 中移除。 */
    fun toOpenAITools(): JsonArray = JsonArray().apply {
        tools.forEach { tool ->
            add(buildJsonObject {
                "type" to "function"
                "function" to buildJsonObject {
                    "name" to tool.name
                    "description" to scopedDescription(tool)
                    "parameters" to removeSubjectId(tool.parameters)
                }
            })
        }
    }

    /** 执行工具，自动注入 subject_id。 */
    suspend fun executeTool(name: String, params: JsonObject): String {
        val tool = tools.find { it.name == name }
            ?: return toolError(ToolErrorCode.UNKNOWN_TOOL, "Unknown tool '$name'", "tool_name" to name, "suggestion" to null)
        val scopedParams = JsonObject().apply {
            params.entrySet().forEach { (key, value) -> add(key, value) }
            addProperty("subject_id", subjectId) // 注入在最后，覆盖 LLM 可能提供的值
        }
        // 单笔记作用域已固定，标题/候选定位无意义，移除以免工具误用
        scopedParams.remove("subject_title")
        scopedParams.remove("subject_index")
        return runCatching { tool.execute(scopedParams) }
            .getOrElse {
                toolError(
                    ToolErrorCode.EXECUTION_FAILED,
                    it.message ?: "Unknown error",
                    "tool_name" to name,
                    "suggestion" to null
                )
            }
    }

    companion object {
        /** 单笔记 Agent 可用的工具（排除 list/create/delete_subject + summarize_all_notes + insert_img + update_aggregated_note）。
         *  记忆与历史聊天是全局能力，单笔记模式下同样可记、可回忆、可检索。 */
        val SINGLE_NOTE_TOOLS = setOf(
            "get_subject", "rename_subject",
            "list_pages", "get_page", "create_page", "update_page", "delete_page", "edit_replace",
            "list_fragments", "add_fragment", "update_fragment", "delete_fragment", "search_fragments",
            "list_todos", "add_todo", "update_todo", "delete_todo",
            "get_aggregated_note",
            "get_study_plan", "update_study_plan",
            "get_page_index", "search_pages",
            "remember", "search_memory", "forget_memory",
            "query_diary", "search_habits", "revise_habit", "retire_habit",
            "list_conversations", "get_conversation", "search_conversations",
            "notice", "list_notices", "cancel_notice",
            // 联网搜索与笔记作用域无关，单笔记问答同样需要；开关关闭时不会出现在 getAllTools() 里。
            "web_search"
        )
    }

    private fun removeSubjectId(params: JsonObject): JsonObject {
        val copy = params.deepCopy()
        copy.getAsJsonObject("properties")?.let { props ->
            props.remove("subject_id")
            props.remove("subject_title")
            props.remove("subject_index")
        }
        copy.getAsJsonArray("required")?.let { required ->
            val filtered = JsonArray().apply {
                required.forEach { if (it.asString != "subject_id") add(it) }
            }
            if (filtered.size() > 0) copy.add("required", filtered)
            else copy.remove("required")
        }
        return copy
    }

    /** 在单笔记模式下，搜索工具的 subject_id 被自动注入，需在描述中说明搜索范围已限定。 */
    private fun scopedDescription(tool: Tool): String {
        if (tool.name == "search_fragments" || tool.name == "search_pages") {
            return tool.description + "\n注意：当前为单笔记模式，搜索范围已限定为当前笔记。"
        }
        // 没有 subject_id 参数的工具（如记忆工具）与笔记作用域无关，不追加注入说明
        val hasSubjectId = tool.parameters.getAsJsonObject("properties")?.has("subject_id") == true
        return if (hasSubjectId) {
            tool.description + "\n注意：当前为单笔记模式，subject_id 自动注入，无需传 subject_id 或 subject_title。"
        } else {
            tool.description
        }
    }
}
