package com.lingji.agent.tool

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.agent.image.ImageStore

/**
 * 读取类工具的图片出口（跨端单一真源）：把正文里的图片变成模型真的能看的附图。
 *
 * 笔记正文的内联图片是 `![alt](data:image/...;base64,...)`（安卓 InlineContentBudget
 * 的写入口径，桌面经云同步后同样会出现）；此前 get_page / get_aggregated_note 一律
 * `stripDataImages` 成「[图片N]」，模型只知道自己有图、永远看不到图。这里改为：
 * 逐张从正文里取出**完整** data URI 存入对话 ImageStore，正文替换成「[图片#编号]」占位，
 * 编号随结果 JSON 的 `image_numbers` 返回，由 AgentLoop 的 ToolImageInjection 注入多模态消息。
 *
 * 三条硬约束：
 * - 绝不截断图片数据：一张要么完整进附图，要么整体标为未注入（`[图片N·未注入]`）；
 * - 单次结果限量（[MAX_IMAGES_PER_RESULT]），否则一篇多图笔记直接撑爆上下文；
 * - 两端共用本文件与 [renderInto]，保证同名工具返回体一致。
 */
data class NoteImagePayload(val text: String, val numbers: List<Int?>, val omitted: Int)

object NoteImageSupport {

    /** 单次工具结果最多注入的张数：与 ToolImageInjection 的历史裁剪（保最新 2 张）配合，读一篇够用了。 */
    const val MAX_IMAGES_PER_RESULT = 4

    /** 与安卓 InlineContentBudget.INLINE_IMAGE_REGEX 同一口径：alt + data:image mime + base64。 */
    private val INLINE_IMAGE = Regex(
        """!\[([^\]]*)]\((data:image/[^;)]+;base64,[^)]+)\)""",
        RegexOption.IGNORE_CASE
    )

    /** 非标准形态（如缺 ;base64,）兜底剥离，raw base64 绝不进模型上下文。 */
    private val OTHER_DATA_IMAGE = Regex(
        """!\[[^\]]*]\(data:image/[^)]+\)""",
        RegexOption.IGNORE_CASE
    )

    /**
     * 正文图片 → 对话编号。注入满 [maxImages] 张后其余只留占位并计入 omitted，
     * 让模型明确知道“还有图没看到”，而不是静默丢弃。
     */
    fun extract(content: String, store: ImageStore, maxImages: Int = MAX_IMAGES_PER_RESULT): NoteImagePayload {
        var sequence = 0
        var omitted = 0
        val numbers = mutableListOf<Int?>()
        val text = INLINE_IMAGE.replace(content) { match ->
            sequence += 1
            val assigned = if (numbers.count { it != null } < maxImages) {
                runCatching { store.addImages(listOf(match.groupValues[2])).firstOrNull() }.getOrNull()
            } else null
            if (assigned != null) {
                numbers += assigned
                "[图片#$assigned]"
            } else {
                omitted += 1
                numbers += null
                "[图片${sequence}·未注入]"
            }
        }
        return NoteImagePayload(OTHER_DATA_IMAGE.replace(text, "[图片]").trim(), numbers, omitted)
    }

    /**
     * 已解析好的 data URI 列表（如工作流资产引用先经 [com.lingji.agent.port.WorkflowAssetStore.read]
     * 还原）逐张入账；null 表示解析失败/文件缺失，原位标未附图，不占额度也不冒充。
     */
    fun attachResolved(dataUris: List<String?>, store: ImageStore, maxImages: Int = MAX_IMAGES_PER_RESULT): NoteImagePayload {
        val numbers = mutableListOf<Int?>()
        var omitted = 0
        dataUris.forEach { uri ->
            val assigned = if (uri != null && numbers.count { it != null } < maxImages) {
                runCatching { store.addImages(listOf(uri)).firstOrNull() }.getOrNull()
            } else null
            if (assigned == null) omitted += 1
            numbers += assigned
        }
        return NoteImagePayload("", numbers, omitted)
    }

    /**
     * 把 `image_numbers` / `image_omitted` 写进结果 JSON（两端共用，返回体才能逐字段一致）。
     * 只收有效编号；全空时不添字段，保持旧返回体形态不变。
     */
    fun renderInto(target: JsonObject, payload: NoteImagePayload) {
        val present = payload.numbers.filterNotNull()
        if (present.isNotEmpty()) {
            target.add("image_numbers", JsonArray().apply { present.forEach { add(it) } })
        }
        if (payload.omitted > 0) target.addProperty("image_omitted", payload.omitted)
    }
}
