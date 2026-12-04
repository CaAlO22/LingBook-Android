package com.lingji.app.data.db

import com.lingji.app.data.db.dao.NoteRevisionDao
import com.lingji.app.data.db.dao.NotebookPageDao
import com.lingji.app.util.ImageDataUri
import com.lingji.app.util.InlineContentBudget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 信息岛：笔记页面正文的超大图片自愈。
 *
 * 笔记本正文和内联图片同存在 notebook_pages.content 里，历史版本没有体积保护：
 * 单行超过 CursorWindow 上限后，[com.lingji.app.data.db.dao.NotebookPageDao.getPagesBySubject]
 * 每次读取都会抛 "Row too big to fit into CursorWindow"，而这条 Flow 直接喂给界面订阅，
 * 异常会顺着 Recomposer 杀掉进程，表现为“笔记一点开就闪退、再也进不去”。
 * note_revisions.prevContent 是整页快照，同样会毒化撤销链路。
 *
 * 修复方式与聊天侧 [ChatContentRepair] 一致：绕开整行读取（只查 id / length / substr 分块），
 * 把内联图片重新压到安全体积后写回，不改表结构、不需要数据库迁移。
 * 与聊天侧的区别是笔记优先保画质：先降质量、再降尺寸，图片实在压不下去才丢图，文本截断只作为
 * 最后一档。旧版 `AppModule` 的 onOpen 回调会直接把超限页面置空，那是静默删正文，已由本类接管。
 */
@Singleton
class NotebookContentRepair @Inject constructor(
    private val pageDao: NotebookPageDao,
    private val revisionDao: NoteRevisionDao
) {

    /** 启动扫描和打开笔记可能同时触发修复，串行化避免同一行被重复压缩。 */
    private val repairMutex = Mutex()

    /** 启动时全库扫描，修复所有历史超大页面与修订快照。 */
    suspend fun repairAll(): Int = withContext(Dispatchers.IO) {
        repairMutex.withLock {
            repairPages(pageDao.getOversizedPageIds(SAFE_ROW_BYTES)) +
                repairRevisions(revisionDao.getOversizedRevisionIds(SAFE_ROW_BYTES))
        }
    }

    /** 读取页面正文抛异常时对该笔记定向自愈，让订阅恢复可用。 */
    suspend fun repairSubject(subjectId: String): Int = withContext(Dispatchers.IO) {
        repairMutex.withLock {
            repairPages(pageDao.getOversizedPageIdsInSubject(subjectId, SAFE_ROW_BYTES))
        }
    }

    private suspend fun repairPages(ids: List<String>): Int {
        var repaired = 0
        for (id in ids) {
            val content = readInChunks { start -> pageDao.readContentChunk(id, start, CHUNK_CHARS) } ?: continue
            val compacted = compact(content)
            if (compacted == content) continue
            pageDao.updateContent(id, compacted, System.currentTimeMillis())
            repaired++
        }
        return repaired
    }

    private suspend fun repairRevisions(ids: List<String>): Int {
        var repaired = 0
        for (id in ids) {
            val content = readInChunks { start -> revisionDao.readPrevContentChunk(id, start, CHUNK_CHARS) } ?: continue
            val compacted = compact(content)
            if (compacted == content) continue
            revisionDao.updatePrevContent(id, compacted)
            repaired++
        }
        return repaired
    }

    /** 分块拼回整段正文；异常数据最多读取 [MAX_READ_CHARS] 后截断修复。 */
    private suspend fun readInChunks(readChunk: suspend (start: Int) -> String?): String? {
        val builder = StringBuilder()
        while (builder.length < MAX_READ_CHARS) {
            val chunk = readChunk(builder.length + 1) ?: return null
            if (chunk.isEmpty()) break
            builder.append(chunk)
        }
        return builder.toString()
    }

    /** 只重压内联图片；图片压不下去才丢图，文本截断是最后手段，绝不像旧版那样整页清空。 */
    private fun compact(content: String): String = ImageDataUri.compactInlineImages(
        content = content,
        maxRowBytes = SAFE_ROW_BYTES,
        dropImagesWhenStillOver = true,
        truncateTextWhenStillOver = true
    )

    private companion object {
        const val SAFE_ROW_BYTES = InlineContentBudget.SAFE_ROW_BYTES
        const val CHUNK_CHARS = InlineContentBudget.CHUNK_CHARS
        const val MAX_READ_CHARS = InlineContentBudget.MAX_READ_CHARS
    }
}
