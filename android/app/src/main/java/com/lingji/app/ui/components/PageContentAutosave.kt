package com.lingji.app.ui.components

import com.lingji.app.domain.model.NotebookPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 信息岛：笔记页面正文的落库节流。
 *
 * 笔记本一页可能内联了整页图片的 Base64，逐键落库等于把同一份几十万字节的正文反复复制、
 * 反复整行写入数据库（还会顺带写一份修订快照），页面越大越卡。这里把连写合并成
 * “停手后再落一次库”，换页、进预览、导出、离开笔记前用 [flush] 立即落库。
 *
 * 只负责节流，不改 [save] 的语义：[save] 仍然是普通的整页写入。
 */
class PageContentAutosave(
    private val scope: CoroutineScope,
    private val idleMillis: Long = DEFAULT_IDLE_MILLIS,
    private val save: suspend (NotebookPage) -> Unit
) {
    private var pending: NotebookPage? = null
    private var timer: Job? = null
    private val writeMutex = Mutex()

    /** 同一页面只有最新一次提交会真正落库，避免先发的旧内容在之后覆盖新内容。 */
    private val latestSequence = HashMap<String, Long>()
    private var sequence = 0L

    /** 记录一次编辑，[idleMillis] 内没有新提交才落库；换页时把上一页立即落库。 */
    fun submit(page: NotebookPage) {
        pending?.takeIf { it.id != page.id }?.let { enqueue(it) }
        pending = page
        timer?.cancel()
        timer = scope.launch {
            delay(idleMillis)
            val current = pending
            pending = null
            if (current != null) enqueue(current)
        }
    }

    /** 还没落库的那次编辑，供导出/复制这种要用最新正文的动作先取走。 */
    val pendingPage: NotebookPage? get() = pending

    /** 立即落库未保存的编辑；没有待保存内容时什么都不做。 */
    fun flush() {
        timer?.cancel()
        timer = null
        val current = pending
        pending = null
        if (current != null) enqueue(current)
    }

    /**
     * 立即落库并等写完再返回，供导出、复制这种“要用最新正文”的动作前置调用。
     * 直接在调用方协程里保存，因此不会被后发的旧内容覆盖。
     */
    suspend fun flushAndAwait() {
        timer?.cancel()
        timer = null
        val current = pending ?: return
        pending = null
        latestSequence[current.id] = ++sequence
        writeMutex.withLock { save(current) }
    }

    /** 放弃未落库的编辑（仅用于确认不需要保存的场景）。 */
    fun discardPending() {
        timer?.cancel()
        timer = null
        pending = null
    }

    private fun enqueue(page: NotebookPage) {
        val seq = ++sequence
        latestSequence[page.id] = seq
        scope.launch {
            // 串行落库：两次整页写入并发时后发的新内容可能先落库，被先发的旧内容覆盖。
            writeMutex.withLock {
                if (latestSequence[page.id] == seq) save(page)
            }
        }
    }

    companion object {
        /** 停手多久后落库：够合并一串按键，又短到切页前基本已经写完。 */
        const val DEFAULT_IDLE_MILLIS = 700L
    }
}
