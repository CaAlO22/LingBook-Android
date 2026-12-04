package com.lingji.app.ui.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * 视口锚点。firstVisibleKey 是 LazyColumn 里第一个与视口相交的条目 key，
 * scrolledPastPx 是它已经被滚出视口顶部的像素数（0 表示它的顶边正好贴着视口顶部），
 * hasItemsBelow 表示它下面还有别的条目——末项自己变高不影响任何已渲染内容的位置，
 * 而且贴尾部的滚动一直由自动贴底负责，锚定不去抢它。
 */
data class ChatListAnchor(
    val firstVisibleKey: Any?,
    val scrolledPastPx: Int,
    val hasItemsBelow: Boolean = true
)

/** 一次重排的补偿结果：条目高度增量与需要补回的滚动量（正值向下滚动列表）。 */
data class ChatAnchorCorrection(
    val deltaPx: Int,
    val scrollCorrectionPx: Int
)

/**
 * 聊天列表的滚动锚定。
 *
 * LazyColumn 以「首个可见条目的顶边」为布局锚点，条目在视口内或视口上方重新排版时，
 * 它下面的所有内容会在同一帧被整体顶走或抽走，表现为滑动中突然跳一下。触发源都是
 * 异步出图：LaTeX（JLatexMath 在后台线程排版）、图片解码、HTML 快照渲染。
 * 这里不预测也不伪造高度——真实高度和换行仍由渲染器决定，只在高度确实变化时
 * 把滚动位置补回等量的位移，让用户正在看的那一条留在原地。
 */
class ChatScrollAnchor {

    private class Record(var contentId: Int, var heightPx: Int)

    private val records = HashMap<Any, Record>()

    /**
     * 条目测量完成时上报。
     *
     * @param key 与 LazyColumn item key 一致的稳定标识
     * @param contentId 内容指纹，用来区分「内容变长」与「同内容重新排版」
     * @return 需要补回的滚动量；不需要干预时返回 null
     */
    fun onItemMeasured(
        key: Any,
        contentId: Int,
        heightPx: Int,
        anchor: ChatListAnchor
    ): ChatAnchorCorrection? {
        val previous = records[key]
        if (previous == null) {
            records[key] = Record(contentId, heightPx)
            return null
        }
        val deltaPx = heightPx - previous.heightPx
        val contentChanged = previous.contentId != contentId
        previous.contentId = contentId
        previous.heightPx = heightPx
        if (deltaPx == 0 || contentChanged) return null
        // 内容增长（流式输出、编辑重发）由自动贴底负责，不是重排
        // 顶边贴着视口的条目重排时，它自身的位置没变，补滚会把用户正在读的那段推走
        if (!anchor.hasItemsBelow) return null
        if (key != anchor.firstVisibleKey || anchor.scrolledPastPx <= 0) return null
        return ChatAnchorCorrection(deltaPx, correctionFor(deltaPx, anchor.scrolledPastPx))
    }

    /** 会话切换时丢弃历史高度，避免跨会话的同 id 复用与无界增长。 */
    fun reset() = records.clear()
}

/**
 * 条目变高 delta：它下面第一条被顶下 delta，向下滚 delta 即可复位，
 * 而「已滚出视口」的量必然小于条目原高，所以不会滚过界。
 * 条目变矮：只能往回滚 delta 的绝对值，且不能超过已滚出视口的量，
 * 再补就会把上一条拽进视口、反而制造跳变。
 */
internal fun correctionFor(deltaPx: Int, scrolledPastPx: Int): Int =
    if (deltaPx >= 0) deltaPx else max(deltaPx, -scrolledPastPx)

/**
 * 挂到 LazyColumn 条目根节点上：测量后上报高度，命中锚定条件时补回等量滚动。
 * 补滚要出测量回调另起一次执行——在 measure 里改滚动量会走到 forceRemeasure，属于布局期重入。
 * 且必须用 dispatchRawDelta 而不是 suspend 的 scrollBy：滑动中手势正持有滚动互斥锁，
 * scrollBy 会一直排队到手势结束，实测整段滑动里补偿都不生效，跳变照样留在原位。
 */
@Composable
fun Modifier.chatScrollAnchor(
    listState: LazyListState,
    scrollAnchor: ChatScrollAnchor,
    key: Any,
    contentId: Int
): Modifier {
    val scope = rememberCoroutineScope()
    return onSizeChanged { size ->
        val info = listState.layoutInfo
        val first = info.visibleItemsInfo.firstOrNull()
        val correction = scrollAnchor.onItemMeasured(
            key = key,
            contentId = contentId,
            heightPx = size.height,
            anchor = ChatListAnchor(
                firstVisibleKey = first?.key,
                scrolledPastPx = first?.let { -it.offset } ?: 0,
                hasItemsBelow = first != null && first.index < info.totalItemsCount - 1
            )
        )
        val scrollPx = correction?.scrollCorrectionPx ?: 0
        if (scrollPx != 0) {
            scope.launch { listState.dispatchRawDelta(scrollPx.toFloat()) }
        }
    }
}
