package com.lingji.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 滚动锚定的判定规则：只有「内容未变、高度变了」且发生在顶部被裁切的首个可见条目上时
 * 才补滚，补滚量等于高度增量、变矮时不超过已滚出视口的量。
 */
class ChatScrollAnchorTest {

    private fun anchor(key: Any = "m2", scrolledPast: Int = 120) =
        ChatListAnchor(key, scrolledPast)

    @Test
    fun firstMeasurementIsNotACorrection() {
        val subject = ChatScrollAnchor()
        assertNull(subject.onItemMeasured("m1", contentId = 7, heightPx = 500, anchor = anchor()))
    }

    @Test
    fun unchangedHeightNeedsNoCorrection() {
        val subject = ChatScrollAnchor()
        subject.onItemMeasured("m2", contentId = 7, heightPx = 500, anchor = anchor())
        assertNull(subject.onItemMeasured("m2", contentId = 7, heightPx = 500, anchor = anchor()))
    }

    @Test
    fun contentGrowthIsLeftToAutoFollow() {
        val subject = ChatScrollAnchor()
        subject.onItemMeasured("m2", contentId = 7, heightPx = 500, anchor = anchor())
        assertNull(
            subject.onItemMeasured("m2", contentId = 8, heightPx = 640, anchor = anchor())
        )
    }

    @Test
    fun relayoutOfAnotherItemIsIgnored() {
        val subject = ChatScrollAnchor()
        subject.onItemMeasured("m1", contentId = 7, heightPx = 500, anchor = anchor("m2"))
        assertNull(
            subject.onItemMeasured("m1", contentId = 7, heightPx = 641, anchor = anchor("m2"))
        )
    }

    @Test
    fun anchorItemAtViewportTopIsNotScrolled() {
        val subject = ChatScrollAnchor()
        subject.onItemMeasured("m2", contentId = 7, heightPx = 500, anchor = anchor(scrolledPast = 0))
        assertNull(
            subject.onItemMeasured("m2", contentId = 7, heightPx = 641, anchor = anchor(scrolledPast = 0))
        )
    }

    @Test
    fun anchorItemGrowthIsCompensatedOneToOne() {
        val subject = ChatScrollAnchor()
        subject.onItemMeasured("m2", contentId = 7, heightPx = 500, anchor = anchor())
        val correction = subject.onItemMeasured("m2", contentId = 7, heightPx = 641, anchor = anchor())
        assertEquals(141, correction?.deltaPx)
        assertEquals(141, correction?.scrollCorrectionPx)
    }

    @Test
    fun anchorItemShrinkIsClampedToScrolledPast() {
        val subject = ChatScrollAnchor()
        subject.onItemMeasured("m2", contentId = 7, heightPx = 500, anchor = anchor(scrolledPast = 60))
        val correction = subject.onItemMeasured("m2", contentId = 7, heightPx = 380, anchor = anchor(scrolledPast = 60))
        assertEquals(-120, correction?.deltaPx)
        assertEquals(-60, correction?.scrollCorrectionPx)
    }

    @Test
    fun repeatedRelayoutUsesTheLatestHeight() {
        val subject = ChatScrollAnchor()
        subject.onItemMeasured("m2", contentId = 7, heightPx = 500, anchor = anchor())
        subject.onItemMeasured("m2", contentId = 7, heightPx = 560, anchor = anchor())
        val correction = subject.onItemMeasured("m2", contentId = 7, heightPx = 540, anchor = anchor())
        assertEquals(-20, correction?.scrollCorrectionPx)
    }

    @Test
    fun resetMakesTheNextMeasurementBaselineAgain() {
        val subject = ChatScrollAnchor()
        subject.onItemMeasured("m2", contentId = 7, heightPx = 500, anchor = anchor())
        subject.reset()
        assertNull(subject.onItemMeasured("m2", contentId = 7, heightPx = 900, anchor = anchor()))
    }

    @Test
    fun tailItemGrowthIsLeftToAutoFollow() {
        val subject = ChatScrollAnchor()
        val anchor = ChatListAnchor("m2", scrolledPastPx = 120, hasItemsBelow = false)
        subject.onItemMeasured("m2", contentId = 7, heightPx = 500, anchor = anchor)
        assertNull(subject.onItemMeasured("m2", contentId = 7, heightPx = 641, anchor = anchor))
    }

    @Test
    fun correctionKeepsFullyVisibleAnchorInPlace() {
        assertEquals(0, correctionFor(0, 120))
        assertEquals(141, correctionFor(141, 120))
        assertEquals(-80, correctionFor(-80, 120))
        assertEquals(-120, correctionFor(-800, 120))
        assertEquals(0, correctionFor(-50, 0))
    }
}
