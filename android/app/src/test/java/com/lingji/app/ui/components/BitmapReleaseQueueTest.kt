package com.lingji.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 位图释放策略的纯逻辑测试（不碰 android.graphics.Bitmap，所以是普通 JVM 单测）。
 *
 * 覆盖崩溃类的三条规则：延迟到 dispose 之后的帧、共享位图永不回收、同一实例不重复回收。
 */
class BitmapReleaseQueueTest {

    private class FakeBitmap : Releaseable {
        var recycleCalls = 0
        override val sharedKey: Any get() = this
        override var recycled = false
        override fun doRecycle() {
            recycleCalls++
            recycled = true
        }
    }

    @Test
    fun `release 推迟到第 N 帧，之前的帧都不能回收`() {
        val queue = BitmapReleaseQueue(framesBeforeRelease = 2)
        val bitmap = FakeBitmap()

        assertTrue(queue.release(bitmap))
        assertFalse("第 0 帧就回收会撞上本帧绘制", bitmap.recycled)

        assertEquals(0, queue.advanceFrame())
        assertFalse("推迟一帧仍不足以让已提交的绘制跑完", bitmap.recycled)

        assertEquals(1, queue.advanceFrame())
        assertTrue("第二帧才允许回收", bitmap.recycled)
        assertEquals(0, queue.pendingCount())
    }

    @Test
    fun `共享缓存持有的位图永不回收`() {
        val queue = BitmapReleaseQueue(framesBeforeRelease = 1)
        val shared = FakeBitmap()

        queue.adoptShared(shared)
        assertTrue(queue.isShared(shared))
        assertFalse("登记为共享后释放请求必须被挡下", queue.release(shared))

        queue.advanceFrame()
        assertFalse("快照图被气泡绘制中，回收它就是 use-after-recycle", shared.recycled)
        assertEquals(0, shared.recycleCalls)
    }

    @Test
    fun `同一实例重复释放只排队一次且不重复回收`() {
        val queue = BitmapReleaseQueue(framesBeforeRelease = 1)
        val bitmap = FakeBitmap()

        assertTrue(queue.release(bitmap))
        assertFalse(queue.release(bitmap))
        assertEquals(1, queue.pendingCount())

        assertEquals(1, queue.advanceFrame())
        assertEquals("回收只能发生一次", 1, bitmap.recycleCalls)
        assertEquals(0, queue.advanceFrame())
        assertFalse("已回收的实例不再进入队列", queue.release(bitmap))
    }

    @Test
    fun `空引用与已回收实例都是无害的`() {
        val queue = BitmapReleaseQueue(framesBeforeRelease = 1)
        assertFalse(queue.release(null))

        val dead = FakeBitmap().apply { recycled = true }
        assertFalse(queue.release(dead))
        assertEquals(0, queue.pendingCount())
        assertEquals(0, queue.advanceFrame())
    }

    @Test
    fun `多个位图各自按自己的帧数释放`() {
        val queue = BitmapReleaseQueue(framesBeforeRelease = 2)
        val first = FakeBitmap()
        val second = FakeBitmap()

        queue.release(first)
        queue.advanceFrame()
        queue.release(second)
        queue.advanceFrame()

        assertTrue("先进队列的应在第二帧释放", first.recycled)
        assertFalse("后进队列的要再等两帧", second.recycled)

        queue.advanceFrame()
        assertTrue(second.recycled)
        assertEquals(0, queue.pendingCount())
    }

    @Test
    fun `帧回调停摆时按上限兜底，待释放列表不无界增长`() {
        val queue = BitmapReleaseQueue(framesBeforeRelease = 99)
        val bitmaps = List(BitmapReleaseQueue.MAX_PENDING + 5) { FakeBitmap() }

        bitmaps.forEach { queue.release(it) }

        assertTrue(
            "超出上限必须就地释放最老的，否则队列无界增长",
            queue.pendingCount() <= BitmapReleaseQueue.MAX_PENDING
        )
        assertTrue(bitmaps.first().recycled)
        assertFalse("仍在队列里的不能被回收", bitmaps.last().recycled)
    }

    @Test
    fun `同一个位图本体的两次包装释放也只排队一次`() {
        val queue = BitmapReleaseQueue(framesBeforeRelease = 1)
        val bitmap = FakeBitmap()

        fun wrapper() = object : Releaseable {
            override val sharedKey: Any get() = bitmap
            override val recycled: Boolean get() = bitmap.recycled
            override fun doRecycle() = bitmap.doRecycle()
        }

        assertTrue(queue.release(wrapper()))
        assertFalse("生产端每次 dispose 都会新建句柄，必须按本体去重", queue.release(wrapper()))
        assertEquals(1, queue.pendingCount())
        assertEquals(1, queue.advanceFrame())
        assertEquals("回收只能发生一次", 1, bitmap.recycleCalls)
    }

    @Test
    fun `已排队之后再转成共享，也要撤销回收`() {
        val queue = BitmapReleaseQueue(framesBeforeRelease = 2)
        val bitmap = FakeBitmap()

        assertTrue(queue.release(bitmap))
        // 真实场景：位图先被 dispose 排进队列，同一张图又被放进了共享缓存（快照 LruCache）。
        queue.adoptShared(bitmap)

        // 到帧时出队，但因为已转共享而不计一次回收、也不碰位图本体。
        assertEquals(0, queue.advanceFrame())
        assertEquals(0, queue.advanceFrame())
        assertEquals(0, queue.pendingCount())
        assertFalse("转共享后即使排到了帧也必须放过", bitmap.recycled)
        assertEquals(0, bitmap.recycleCalls)
    }

    @Test
    fun `共享登记表用位图本体做键，不是包装对象`() {
        val queue = BitmapReleaseQueue(framesBeforeRelease = 1)
        val bitmap = FakeBitmap()

        queue.adoptShared(bitmap)
        // 换一个包装实例登记同一张本体：仍然必须识别成共享，否则免疫形同虚设。
        assertFalse(queue.release(object : Releaseable {
            override val sharedKey: Any get() = bitmap
            override val recycled: Boolean get() = false
            override fun doRecycle() = Unit
        }))
    }

    @Test
    fun `recycle 抛异常不影响队列继续推进`() {
        val queue = BitmapReleaseQueue(framesBeforeRelease = 1)
        val angry = object : Releaseable {
            override val sharedKey: Any get() = this
            override val recycled: Boolean get() = false
            override fun doRecycle() = throw IllegalStateException("boom")
        }
        val normal = FakeBitmap()

        queue.release(angry)
        queue.release(normal)
        queue.advanceFrame()

        assertTrue("坏实例不能拖累同批待释放的位图", normal.recycled)
        assertEquals(0, queue.pendingCount())
    }
}
