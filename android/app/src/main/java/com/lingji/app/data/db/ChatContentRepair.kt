package com.lingji.app.data.db

import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.util.ImageDataUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 信息岛：历史超大消息修复。
 *
 * 旧版把用户挑选的照片以 960px 无损 PNG 的 base64 直接拼进 home_messages.content。
 * SQLite CursorWindow 单行上限约 2MB，超限后 Room 每次整行读取都会抛
 * "Row too big to fit into CursorWindow"：发图后立即闪退，该会话之后既打不开也删不掉。
 *
 * 这里绕开整行读取（只查 id / length / substr 分块），把内联图片重新压到安全体积后
 * 写回同一条消息，让用户已有会话恢复可用。不改表结构，也不需要数据库迁移。
 */
@Singleton
class ChatContentRepair @Inject constructor(
    private val homeChatDao: HomeChatDao
) {

    /** 启动扫描和打开会话可能同时触发修复，串行化避免同一条消息被重复压缩。 */
    private val repairMutex = Mutex()

    /** 启动时全库扫描，修复所有历史超大消息。 */
    suspend fun repairAll(): Int = withContext(Dispatchers.IO) {
        repairMutex.withLock { repair(homeChatDao.getOversizedMessageIds(SAFE_CONTENT_BYTES)) }
    }

    /** 打开会话前修复该会话内的超大消息，避免订阅消息表时直接崩溃。 */
    suspend fun repairConversation(conversationId: String): Int = withContext(Dispatchers.IO) {
        repairMutex.withLock {
            repair(homeChatDao.getOversizedMessageIdsInConversation(conversationId, SAFE_CONTENT_BYTES))
        }
    }

    private suspend fun repair(ids: List<String>): Int {
        var repaired = 0
        for (id in ids) {
            val content = readContent(id) ?: continue
            val compacted = compact(content)
            if (compacted == content) continue
            homeChatDao.updateMessageContent(id, compacted, System.currentTimeMillis())
            repaired++
        }
        return repaired
    }

    /**
     * 分块拼回正文。SQLite 的 substr/length 按字符计数，单块 20 万字符远小于
     * CursorWindow 上限；异常数据最多读取 [MAX_READ_CHARS] 后截断修复。
     */
    private suspend fun readContent(id: String): String? {
        val total = homeChatDao.getMessageContentLength(id) ?: return null
        val builder = StringBuilder(minOf(total, MAX_READ_CHARS))
        var start = 1
        while (start <= total && builder.length < MAX_READ_CHARS) {
            val chunk = homeChatDao.readMessageContentChunk(id, start, CHUNK_CHARS) ?: break
            if (chunk.isEmpty()) break
            builder.append(chunk)
            start += CHUNK_CHARS
        }
        return builder.toString()
    }

    /** 重新压缩内联图片；仍然超限时先丢弃图片、再截断文本，保证消息可被读取。 */
    private fun compact(content: String): String {
        var out = IMAGE_REGEX.replace(content) { match ->
            val alt = match.groupValues[1]
            val uri = match.groupValues[2]
            val small = ImageDataUri.recompress(uri)
            if (small != null) "![$alt]($small)" else "[图片已损坏]"
        }
        if (out.utf8Size() > SAFE_CONTENT_BYTES) {
            out = IMAGE_REGEX.replace(out, "[图片已移除以修复会话体积]")
        }
        // 极端数据（纯长文）再截断到安全字节数；中文按 UTF-8 三字节估算
        if (out.utf8Size() > SAFE_CONTENT_BYTES) {
            out = out.take(SAFE_CONTENT_BYTES / 3) + "\n\n[内容过长，已截断]"
        }
        return out
    }

    private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

    private companion object {
        /** 超过该字节数即视为危险消息：CursorWindow 单行上限约 2MB，这里留足余量。 */
        const val SAFE_CONTENT_BYTES = 900_000
        const val MAX_READ_CHARS = 24_000_000
        const val CHUNK_CHARS = 200_000
        val IMAGE_REGEX = Regex("""!\[([^\]]*)]\((data:image/[^;)]+;base64,[^)]+)\)""")
    }
}
