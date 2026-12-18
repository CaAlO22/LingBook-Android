package com.lingji.app.domain.dream

import com.lingji.app.util.TimeFormat

/** 预算内组装 dream 输入：笔记全文优先，长对话取首尾，工作流取摘要。 */
data class DreamInputItem(
    val type: String,
    val id: String,
    val updatedAt: Long,
    val text: String,
    val table: String = ""
)

object DreamInputBuilder {
    const val DEFAULT_MAX_CHARS = 24_000
    private const val MAX_BATCH_GROUP_CHARS = 120_000
    private val priority = mapOf("笔记" to 0, "碎片" to 1, "待办" to 2, "对话" to 3, "工作流" to 4, "工作流运行" to 5)
    private val dataUriImageRegex = Regex("""!\[[^\]]*]\((data:[^)]+)\)""")

    data class Batch(
        val input: String,
        val itemCount: Int,
        /** 首个未能完整放入本次 prompt 的内容时间；水位线只能推进到它之前。 */
        val nextPendingAt: Long?
    )

    /** 图片二进制不参与整理：base64 只会吃掉预算，模型也读不出内容。 */
    fun sanitize(text: String): String = dataUriImageRegex.replace(text, "〔图示〕")

    /**
     * 待办条目进 dream 素材的写法，状态一律写明白：
     * `买牛奶（未完成）`、`买牛奶（已完成，用户完成于 2026-12-06 21:14）`、`买牛奶（已完成）`。
     *
     * 完成时刻是**事件自己的时间**，跟「应用凌晨几点跑整理」是两回事，可以进 prompt；
     * 后者仍然只给日期（见 DreamPrompt）。
     * 没有完成时刻就只写状态、不写时间：取消过勾选、以及迁移前的历史行都是 completedAt = 0，
     * 此时凭空补一个时刻、或写出「未完成于」这种说法，都比留空更糟。
     */
    fun todoText(content: String, isDone: Boolean, completedAt: Long): String = when {
        !isDone -> "$content（未完成）"
        completedAt > 0L -> "$content（已完成，用户完成于 ${TimeFormat.at(completedAt)}）"
        else -> "$content（已完成）"
    }

    /**
     * 按时间顺序选择完整条目，绝不截断后推进水位线。
     * 同一时间戳的条目（批量写入）作为一个整体取舍，保证水位线每轮严格前进，不会反复重读同一批内容。
     * 超长一组最多放宽到 120k；仍放不下则返回空批次，由调用方保留水位线。
     */
    fun buildBatch(items: List<DreamInputItem>, maxChars: Int = DEFAULT_MAX_CHARS): Batch {
        val groups = items
            .distinctBy { it.type to it.id }
            .map { it.copy(text = sanitize(it.text).trim()) }
            .filter { it.text.isNotEmpty() }
            .sortedWith(compareBy<DreamInputItem> { it.updatedAt }.thenBy { it.type }.thenBy { it.id })
            .groupByTo(mutableMapOf<Long, MutableList<DreamInputItem>>()) { it.updatedAt }
        if (groups.isEmpty()) return Batch("", 0, null)
        val firstGroupSize = groups.getValue(groups.keys.first()).sumOf(::entrySize)
        val budget = if (firstGroupSize > maxChars) {
            maxOf(maxChars, firstGroupSize.coerceAtMost(MAX_BATCH_GROUP_CHARS))
        } else {
            maxChars
        }
        val out = StringBuilder()
        var used = 0
        var count = 0
        groups.forEach { (timestamp, group) ->
            val needed = group.sumOf(::entrySize)
            if (used + needed > budget) {
                return Batch(out.toString().trim(), count, timestamp)
            }
            group.forEach { item ->
                out.append(entryText(item))
            }
            used += needed
            count += group.size
        }
        return Batch(out.toString().trim(), count, null)
    }

    private fun entrySize(item: DreamInputItem): Int = entryText(item).length

    private fun entryText(item: DreamInputItem): String =
        "【${item.type}】${item.id}\n${item.text}\n\n"

    fun build(items: List<DreamInputItem>, maxChars: Int = DEFAULT_MAX_CHARS): String {
        val budget = maxChars.coerceAtLeast(2_000)
        val sorted = items.distinctBy { it.type to it.id }.sortedWith(
            compareBy<DreamInputItem> { priority[it.type] ?: 9 }.thenByDescending { it.updatedAt }
        )
        val out = StringBuilder()
        var used = 0
        sorted.forEach { item ->
            val remaining = budget - used
            if (remaining <= 80) return@forEach
            val header = "【${item.type}】${item.id}\n"
            val available = (remaining - header.length - 2).coerceAtLeast(0)
            val body = truncate(item.text.trim(), available, item.type == "对话")
            if (body.isEmpty()) return@forEach
            out.append(header).append(body).append("\n\n")
            used += header.length + body.length + 2
        }
        return out.toString().trim()
    }

    private fun truncate(text: String, maxChars: Int, headTail: Boolean): String {
        if (text.length <= maxChars) return text
        if (!headTail || maxChars < 200) return text.take(maxChars)
        val head = (maxChars * 0.6).toInt()
        val tail = maxChars - head - 30
        return text.take(head) + "\n…（中间省略）…\n" + text.takeLast(tail.coerceAtLeast(1))
    }
}
