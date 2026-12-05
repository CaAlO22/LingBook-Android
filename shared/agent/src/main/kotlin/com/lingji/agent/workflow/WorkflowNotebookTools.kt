package com.lingji.agent.workflow

import com.google.gson.JsonObject
import com.lingji.agent.model.WorkflowNotebookEntry
import com.lingji.agent.model.WorkflowRunMessage
import com.lingji.agent.port.RunLogSink
import com.lingji.agent.port.WorkflowNotebookStore
import com.lingji.agent.tool.Tool
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.buildJsonArray
import com.lingji.agent.tool.buildJsonObject
import com.lingji.agent.tool.missingParameter
import com.lingji.agent.tool.paramString
import com.lingji.agent.tool.toolError
import java.util.UUID

/**
 * 记事本的容量与保留策略。
 *
 * 上限存在的意义不是省空间，而是逼模型「先读再写、写要点」：不设上限时节点会把
 * 屏幕流水一路堆进记事本，后面的节点反而抓不到重点。超限一律显式报错并给出
 * 压缩建议，不静默丢弃内容。
 */
object WorkflowNotebookPolicy {
    /** 单次运行最多多少条。 */
    const val MAX_ENTRIES_PER_RUN = 60

    /** 键名长度上限（键名要能一眼看懂，不是段落标题）。 */
    const val MAX_KEY_CHARS = 60

    /** 单条正文长度上限。 */
    const val MAX_VALUE_CHARS = 4_000

    /** 单次追加的正文上限（多次追加同样受单条上限约束）。 */
    const val MAX_APPEND_CHARS = 2_000

    /** 节点提示词里每条只露出这么多字的摘要。 */
    const val INDEX_PREVIEW_CHARS = 120

    /** 节点提示词里最多列几条，超出提示模型用 notebook_read。 */
    const val INDEX_MAX_ENTRIES = 12

    /** notebook_read 不带 key 时每条返回的摘要长度。 */
    const val LIST_PREVIEW_CHARS = 300

    /** 运行结束后记事本保留天数，超期在下次启动工作流时清理。 */
    const val RETENTION_DAYS = 30
}

/**
 * 运行记事本工具（节点级，与 [NodeControlTools] 同样由编排器逐节点装配）。
 *
 * 为什么不做成全局注册工具：记事本必须绑定「哪一次运行」，而全局 `ToolRegistry`
 * 里的工具看不到 runId；放在节点工具里由编排器注入 runId，作用域天然正确，
 * 也自动继承了「本节点只能调用本次请求给出的工具」这条白名单约束。
 *
 * 三个工具各有分工，避免模型什么都往一个键里塞：
 * - `notebook_write`：按 key 覆盖保存一条要点（跨节点要用的参数、约定、结论）
 * - `notebook_append`：往已有 key 末尾追加同类条目（逐条采集的清单）
 * - `notebook_read`：读本运行全部内容（不带 key 给清单+摘要，带 key 给全文）
 */
class WorkflowNotebookTools(
    private val runId: String,
    private val workflowId: String,
    private val nodeName: String,
    private val nodeIndex: Int,
    private val store: WorkflowNotebookStore,
    private val logs: RunLogSink,
    /** 子工作流层级缩进，与节点控制工具保持一致。 */
    private val logPrefix: String = ""
) {
    fun tools(): List<Tool> = listOf(Write(), Append(), Read())

    private fun normalizeKey(raw: String): String =
        raw.replace('\n', ' ').replace('\r', ' ').trim().take(WorkflowNotebookPolicy.MAX_KEY_CHARS)

    private suspend fun save(key: String, value: String, previous: WorkflowNotebookEntry?) {
        val now = System.currentTimeMillis()
        store.put(
            WorkflowNotebookEntry(
                runId = runId,
                workflowId = workflowId,
                key = key,
                value = value,
                nodeName = nodeName,
                createdAt = previous?.createdAt ?: now,
                updatedAt = now
            )
        )
    }

    private suspend fun logEvent(content: String) {
        logs.log(
            WorkflowRunMessage(
                id = UUID.randomUUID().toString(),
                runId = runId,
                nodeIndex = nodeIndex,
                role = "system",
                content = logPrefix + content,
                imageUri = null,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    /** 条目数上限只在新增 key 时检查，覆盖写不受限（否则模型无法整理压缩）。 */
    private suspend fun capacityError(key: String): String? {
        if (store.entry(runId, key) != null) return null
        val count = store.entries(runId).size
        if (count < WorkflowNotebookPolicy.MAX_ENTRIES_PER_RUN) return null
        return toolError(
            ToolErrorCode.INVALID_PARAMETER,
            "本次运行的记事本已有 $count 条，达到上限 ${WorkflowNotebookPolicy.MAX_ENTRIES_PER_RUN} 条",
            "parameter" to "key",
            "suggestion" to "先 notebook_read 看已有条目，把同类信息用 notebook_write 合并覆盖到一个 key 上；" +
                "只用一次的内容不必写记事本"
        )
    }

    private fun valueTooLongError(): String = toolError(
        ToolErrorCode.INVALID_PARAMETER,
        "单条记事本最多 ${WorkflowNotebookPolicy.MAX_VALUE_CHARS} 字",
        "parameter" to "value",
        "suggestion" to "只保留后续节点要用的要点，长文请压缩成结论；" +
            "需要整理已有内容时先 notebook_read，再用 notebook_write 覆盖"
    )

    private suspend fun notFound(key: String): String {
        val keys = store.entries(runId).map { it.key }
        return toolError(
            ToolErrorCode.OBJECT_NOT_FOUND,
            "记事本里没有「$key」这条记录",
            "key" to key,
            "keys" to buildJsonArray { keys.forEach { +it } },
            "suggestion" to "不带 key 调用 notebook_read 查看本次运行已有的条目键名"
        )
    }

    private inner class Write : Tool {
        override val name = "notebook_write"
        override val description = "把「后续节点确实要用、但交接摘要放不下」的信息按 key 存进本次运行的记事本（Notebook），" +
            "同 key 覆盖。适合：需要跨节点传递的参数或 id、用户已经确认过的决定、多个节点共用的约定、阶段性结论。" +
            "不适合：屏幕流水与截图描述、操作日志（走运行日志）、只在当前节点用一次的内容（走 go_next 的 handoff）、" +
            "以及任何敏感凭据。一条只记一件事，key 用「主题.字段」（如 form.mobile）便于其他节点找到；" +
            "写之前先 notebook_read，别重复建键。一次运行最多 ${WorkflowNotebookPolicy.MAX_ENTRIES_PER_RUN} 条，" +
            "单条最多 ${WorkflowNotebookPolicy.MAX_VALUE_CHARS} 字。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "key" to buildJsonObject {
                    "type" to "string"
                    "description" to "条目名，本次运行内唯一；建议「主题.字段」形式，如 target.account"
                }
                "value" to buildJsonObject {
                    "type" to "string"
                    "description" to "条目内容：写要点与结论，不要写操作流水"
                }
            }
            "required" to buildJsonArray { +"key"; +"value" }
        }

        override suspend fun execute(params: JsonObject): String {
            val rawKey = params.paramString("key") ?: return missingParameter("key")
            val value = params.paramString("value") ?: return missingParameter("value")
            val key = normalizeKey(rawKey)
            if (key.isBlank()) return missingParameter("key")
            if (value.length > WorkflowNotebookPolicy.MAX_VALUE_CHARS) return valueTooLongError()
            capacityError(key)?.let { return it }
            val previous = store.entry(runId, key)
            save(key, value, previous)
            logEvent("📝 记事本「$key」${if (previous == null) "已记录" else "已更新"}（${value.length} 字）")
            return buildJsonObject {
                "success" to true
                "key" to key
                "chars" to value.length
                "overwritten" to (previous != null)
                "note" to "同一次运行（含子工作流）的后续节点都能用 notebook_read 读到这条"
            }.toString()
        }
    }

    private inner class Append : Tool {
        override val name = "notebook_append"
        override val description = "往记事本里已有 key 的正文末尾追加一段（按行累加），key 不存在时等同于 notebook_write 新建。" +
            "只用于同类条目的逐条收集，例如一路采集到的清单、多次出现的同一类信息。" +
            "不要用记事本追加操作日志或屏幕描述；累计超过 ${WorkflowNotebookPolicy.MAX_VALUE_CHARS} 字会被拒绝，" +
            "此时先 notebook_read 读回全文，整理后用 notebook_write 覆盖。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "key" to buildJsonObject { "type" to "string"; "description" to "要追加的条目名" }
                "value" to buildJsonObject {
                    "type" to "string"
                    "description" to "追加内容（一行到几行的要点），单次最多 ${WorkflowNotebookPolicy.MAX_APPEND_CHARS} 字"
                }
            }
            "required" to buildJsonArray { +"key"; +"value" }
        }

        override suspend fun execute(params: JsonObject): String {
            val rawKey = params.paramString("key") ?: return missingParameter("key")
            val addition = params.paramString("value") ?: return missingParameter("value")
            val key = normalizeKey(rawKey)
            if (key.isBlank()) return missingParameter("key")
            if (addition.length > WorkflowNotebookPolicy.MAX_APPEND_CHARS) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "单次追加最多 ${WorkflowNotebookPolicy.MAX_APPEND_CHARS} 字",
                    "parameter" to "value",
                    "suggestion" to "拆成多次追加，或整理后用 notebook_write 一次覆盖"
                )
            }
            val previous = store.entry(runId, key)
            if (previous == null) {
                capacityError(key)?.let { return it }
                if (addition.length > WorkflowNotebookPolicy.MAX_VALUE_CHARS) return valueTooLongError()
                save(key, addition, null)
                logEvent("📝 记事本「$key」已记录（${addition.length} 字）")
                return buildJsonObject {
                    "success" to true
                    "key" to key
                    "created" to true
                    "chars" to addition.length
                }.toString()
            }
            val merged = if (previous.value.isBlank()) addition else previous.value + "\n" + addition
            if (merged.length > WorkflowNotebookPolicy.MAX_VALUE_CHARS) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "「$key」已有 ${previous.value.length} 字，追加后会超过 ${WorkflowNotebookPolicy.MAX_VALUE_CHARS} 字上限",
                    "key" to key,
                    "suggestion" to "先 notebook_read(key=\"$key\") 读回全文，去掉重复与流水后用 notebook_write 覆盖整理"
                )
            }
            save(key, merged, previous)
            logEvent("📝 记事本「$key」已追加（合计 ${merged.length} 字）")
            return buildJsonObject {
                "success" to true
                "key" to key
                "created" to false
                "chars" to merged.length
            }.toString()
        }
    }

    private inner class Read : Tool {
        override val name = "notebook_read"
        override val description = "读取本次工作流运行的记事本（父流程与子流程共用同一本）。" +
            "不带 key：返回全部条目的键名、写入节点与摘要；带 key：返回该条完整内容。" +
            "接手当前节点前先读一次，避免重复采集或覆盖别人写好的约定。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "key" to buildJsonObject {
                    "type" to "string"
                    "description" to "可选：要读全文的条目名；省略则返回条目清单与摘要"
                }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val key = params.paramString("key")?.let(::normalizeKey)?.takeIf { it.isNotBlank() }
            if (key != null) {
                val entry = store.entry(runId, key) ?: return notFound(key)
                return buildJsonObject {
                    "key" to entry.key
                    "value" to entry.value
                    "written_by" to entry.nodeName
                    "chars" to entry.value.length
                    "updated_at" to entry.updatedAt
                }.toString()
            }
            val entries = store.entries(runId)
            if (entries.isEmpty()) {
                return buildJsonObject {
                    "count" to 0
                    "entries" to buildJsonArray { }
                    "note" to "本次运行的记事本还是空的"
                }.toString()
            }
            return buildJsonObject {
                "count" to entries.size
                "limit" to WorkflowNotebookPolicy.MAX_ENTRIES_PER_RUN
                "entries" to buildJsonArray {
                    entries.forEach { entry ->
                        +buildJsonObject {
                            "key" to entry.key
                            "written_by" to entry.nodeName
                            "chars" to entry.value.length
                            "preview" to preview(entry.value, WorkflowNotebookPolicy.LIST_PREVIEW_CHARS)
                            "updated_at" to entry.updatedAt
                        }
                    }
                }
            }.toString()
        }
    }

    companion object {
        private fun collapseWhitespace(value: String): String =
            value.replace('\r', ' ').replace('\n', ' ').replace(Regex(" {2,}"), " ").trim()

        /** 摘要：压成一行并截断，避免把整篇正文塞进索引。 */
        fun preview(value: String, limit: Int): String {
            val flat = collapseWhitespace(value)
            return if (flat.length <= limit) flat else flat.take(limit) + "…"
        }

        /**
         * 节点提示词里的【运行记事本】段落。只给键名 + 摘要 + 写入节点，
         * 全文留给 notebook_read：既让后续节点知道「有什么可用」，又不放大 token。
         * 空记事本返回空串，由调用方跳过整段。
         */
        fun promptIndex(entries: List<WorkflowNotebookEntry>): String {
            if (entries.isEmpty()) return ""
            return buildString {
                append("\n【运行记事本】本次运行（含子工作流）跨节点保留的条目，下面是键名与摘要；")
                append("需要全文调用 notebook_read(key)，要新增或修改调用 notebook_write / notebook_append。\n")
                entries.take(WorkflowNotebookPolicy.INDEX_MAX_ENTRIES).forEach { entry ->
                    append("- ").append(entry.key)
                        .append("（").append(entry.nodeName.ifBlank { "未知节点" }).append("写入）：")
                        .append(preview(entry.value, WorkflowNotebookPolicy.INDEX_PREVIEW_CHARS))
                        .append('\n')
                }
                if (entries.size > WorkflowNotebookPolicy.INDEX_MAX_ENTRIES) {
                    append("…另有 ${entries.size - WorkflowNotebookPolicy.INDEX_MAX_ENTRIES} 条，用 notebook_read 查看全部。\n")
                }
            }
        }
    }
}
