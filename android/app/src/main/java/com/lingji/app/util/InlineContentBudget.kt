package com.lingji.app.util

/**
 * 信息岛：内联图片占用单行正文时的体积策略，聊天与笔记共用同一套数字和压缩规则。
 *
 * SQLite 的 CursorWindow 单行上限约 2MB。聊天和笔记都把图片以 base64 data URI 直接写进
 * 文本字段，单行超过上限后 Room 每次整行读取都会抛 "Row too big to fit into CursorWindow"，
 * 表现为写入后立即闪退、该行之后既打不开也删不掉。
 *
 * 这里只做纯计算（不碰 Android API），两侧复用时把真正的图片重压缩作为参数注入，便于单测。
 */
object InlineContentBudget {

    /** 单行正文的字节安全线：CursorWindow 约 2MB，这里留足余量。 */
    const val SAFE_ROW_BYTES = 900_000

    /** 分块读回超大正文用：SQLite 的 substr/length 按字符计数，单块远小于 CursorWindow 上限。 */
    const val CHUNK_CHARS = 200_000

    /** 异常数据最多读回这么多字符后截断修复。 */
    const val MAX_READ_CHARS = 24_000_000

    /** 内联图片的 Markdown 形态，与聊天侧历史修复保持同一条正则。 */
    val INLINE_IMAGE_REGEX = Regex("""!\[([^\]]*)]\((data:image/[^;)]+;base64,[^)]+)\)""")

    /** 单张图片重压缩时允许逼近的最小目标，低于它再压就明显糊了。 */
    const val MIN_IMAGE_BYTES = 12_000

    /** UTF-8 字节数（SQLite 按字节限制 CursorWindow）。 */
    fun utf8Bytes(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /** 是否超过单行字节预算。先用字符数上下界短路，避免每次编辑都复制一份字节数组。 */
    fun exceedsRowBudget(text: String, maxRowBytes: Int = SAFE_ROW_BYTES): Boolean {
        val chars = text.length.toLong()
        if (chars * 3 <= maxRowBytes) return false
        if (chars >= maxRowBytes) return true
        return utf8Bytes(text) > maxRowBytes
    }

    /**
     * 把正文里的内联图片压进单行字节预算。
     *
     * @param compress 单张重压缩，入参是 data URI 与本轮的字节配额，返回新的 data URI；null 表示失败。
     * @param dropImagesWhenStillOver 仍然超限时是否整张移除图片（聊天侧为了会话可打开需要）。
     * @param truncateTextWhenStillOver 仍然超限时是否截断文本：写入侧不开（超限就拒写），只有启动自愈把它当作最后一档。
     * @return 压缩后的正文；无需处理时原样返回。
     */
    fun compactInlineImages(
        content: String,
        maxRowBytes: Int = SAFE_ROW_BYTES,
        compress: (dataUri: String, imageBudgetBytes: Int) -> String?,
        brokenLabel: String = "[图片已损坏]",
        removedLabel: String = "[图片已移除以修复体积]",
        truncateLabel: String = "\n\n[内容过长，已截断]",
        dropImagesWhenStillOver: Boolean = false,
        truncateTextWhenStillOver: Boolean = false
    ): String {
        if (!exceedsRowBudget(content, maxRowBytes)) return content

        val imageCount = INLINE_IMAGE_REGEX.findAll(content).count()
        if (imageCount == 0) {
            return if (truncateTextWhenStillOver) truncate(content, maxRowBytes, truncateLabel) else content
        }

        // base64 字符数约为二进制字节的 4/3，先把预算均摊到每张图。
        var imageBudget = ((maxRowBytes.toLong() * 3 / 4 / imageCount).toInt()).coerceAtLeast(MIN_IMAGE_BYTES)
        var out = content
        repeat(MAX_COMPACT_ROUNDS) {
            out = replaceImages(out, brokenLabel) { uri -> compress(uri, imageBudget) }
            if (!exceedsRowBudget(out, maxRowBytes)) return out
            imageBudget = (imageBudget / 2).coerceAtLeast(MIN_IMAGE_BYTES)
        }

        if (dropImagesWhenStillOver) {
            out = replaceImages(out, removedLabel) { null }
            if (!exceedsRowBudget(out, maxRowBytes)) return out
        }
        return if (truncateTextWhenStillOver) truncate(out, maxRowBytes, truncateLabel) else out
    }

    /** 逐个替换正文里的内联图片；[replacement] 返回 null 时用 [fallback] 顶掉整段图片语法。 */
    fun replaceImages(content: String, fallback: String, replacement: (dataUri: String) -> String?): String =
        INLINE_IMAGE_REGEX.replace(content) { match ->
            val alt = match.groupValues[1]
            val compacted = replacement(match.groupValues[2])
            if (compacted != null) "![$alt]($compacted)" else fallback
        }

    /** 把正文截到单行字节预算以内，末尾附加截断标记；这是压不下去时的最后一档。 */
    fun truncate(text: String, maxRowBytes: Int, label: String): String {
        // 截断标记也要算进预算，否则“修完”的那一行依旧超限。中文按 UTF-8 三字节估算。
        val bodyBytes = maxRowBytes - utf8Bytes(label)
        if (bodyBytes <= 0) return label
        return text.take((bodyBytes / 3).toInt()) + label
    }

    private const val MAX_COMPACT_ROUNDS = 3
}
