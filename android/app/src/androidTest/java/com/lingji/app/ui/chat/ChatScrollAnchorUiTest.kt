package com.lingji.app.ui.chat

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * 锚定的界面级回归：模拟「条目已在屏上、公式异步排版完成后变高」的一次重排。
 * 对照组关掉锚定，用来证明这套断言真的能抓到单帧位移，而不是恒等于通过。
 */
class ChatScrollAnchorUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val baseHeight = 100.dp
    private val grownHeight = 140.dp
    private val delta = 40f
    private val scrolledPastPx = 40
    private val itemCount = 20

    /** 内容指纹固定：真实场景里公式排版前后消息文本没变，只有高度变，锚定才认定这是重排。 */
    private val contentId = 1234

    private fun render(
        anchor: Boolean,
        grownIndex: Int,
        grown: MutableState<Boolean>,
        listState: LazyListState,
        scrollAnchor: ChatScrollAnchor
    ) {
        rule.setContent {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                items(count = itemCount, key = { it }) { index ->
                    val itemHeight = if (index == grownIndex && grown.value) grownHeight else baseHeight
                    val sized = Modifier
                        .fillMaxWidth()
                        .height(itemHeight)
                        .background(if (index == grownIndex) Color(0xFFFFD9D9) else Color(0xFFD9E7FF))
                    val root = if (anchor) {
                        Modifier.chatScrollAnchor(
                            listState = listState,
                            scrollAnchor = scrollAnchor,
                            key = index,
                            contentId = contentId
                        ).then(sized)
                    } else {
                        sized
                    }
                    Box(modifier = root.testTag("item_$index"))
                }
            }
        }
    }

    /** 位置以 dp 比较：getBoundsInRoot 给的是 dp，断言与屏幕密度无关。 */
    private fun topOf(tag: String): Float = rule.onNodeWithTag(tag).getBoundsInRoot().top.value

    /** 停在「第 1 条被滚出视口 40px」的位置：公式所在条目正是视口里的锚点条目。 */
    private fun anchoredListState(): LazyListState = LazyListState(1, scrolledPastPx)

    /** 没有锚定时，首个可见条目变高会把下面所有内容整体顶下一帧，位移正好是高度增量。 */
    @Test
    fun relayoutWithoutAnchorPushesContentBelowDown() {
        val grown = mutableStateOf(false)
        render(false, 1, grown, anchoredListState(), ChatScrollAnchor())
        rule.waitForIdle()
        val before = topOf("item_2")

        grown.value = true
        rule.waitForIdle()

        assertEquals(delta, topOf("item_2") - before, 1f)
    }

    /** 开启锚定后同一场景：下面条目回到原位，视口不再整体位移。 */
    @Test
    fun relayoutOfFirstVisibleItemKeepsContentBelowInPlace() {
        val grown = mutableStateOf(false)
        render(true, 1, grown, anchoredListState(), ChatScrollAnchor())
        rule.waitForIdle()
        val before = topOf("item_2")

        grown.value = true
        rule.waitForIdle()

        assertEquals(0f, topOf("item_2") - before, 1f)
    }

    /**
     * 锚点条目下方条目的重排不抢滚动：用户正在读的上半屏原地不动，
     * 只有它下面的内容顺延（与浏览器 scroll anchoring 取屏上首个条目为锚点一致）。
     */
    @Test
    fun relayoutBelowTheAnchorLeavesTheTopOfTheViewportAlone() {
        val grown = mutableStateOf(false)
        val listState = anchoredListState()
        render(true, 2, grown, listState, ChatScrollAnchor())
        rule.waitForIdle()
        val anchorTopBefore = topOf("item_2")
        val belowBefore = topOf("item_3")

        grown.value = true
        rule.waitForIdle()

        // 锚点条目（第 1 条）以下的内容顺延，视口本身不跟着滚
        assertEquals(0f, topOf("item_2") - anchorTopBefore, 1f)
        assertEquals(delta, topOf("item_3") - belowBefore, 1f)
        assertEquals(1, listState.firstVisibleItemIndex)
    }
}
