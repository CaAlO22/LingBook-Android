package com.lingji.app.data.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 统一采集链路的拓扑回归。
 *
 * 这次线上问题的根因是「同一个 MediaProjection 上建了第二条 VirtualDisplay」：内置录屏自己
 * 开一条显示走编码器，agent 读屏又开一条显示走 ImageReader。AOSP android14 对 targetSdk 34+
 * 把这件事判成**授权被复用**，直接 `mProjectionGrant.stop()` 并抛 SecurityException——
 * 现场表现就是用户报的「刚点完开始共享，系统的共享通知立刻消失，灵记卡在等待授权」。
 * 所以这里守的不是风格，是系统硬约束：**一路采集只有一条显示**。
 *
 * 「录制与读屏同时工作」正是以前会建出第二条显示的那条路，因此 [onlyOneDisplayEvenWithBothConsumers]
 * 是本次重构的核心用例。
 */
class CaptureFrameHubTest {

    // ------------------------------------------------------------ 只有一条显示

    /** 核心用例：录制与读屏**同时**工作，链路里也只有一条投影、一条显示、一个帧源。 */
    @Test
    fun `onlyOneDisplayEvenWithBothConsumers`() {
        val screenshotOnly = CaptureFrameHub.topology(recorderSubscribed = false)
        assertEquals(1, screenshotOnly.projections)
        assertEquals(1, screenshotOnly.virtualDisplays)
        assertEquals(1, screenshotOnly.frameReaders)
        assertEquals(listOf(CaptureFrameHub.Sink.SCREENSHOT), screenshotOnly.sinks)

        val both = CaptureFrameHub.topology(recorderSubscribed = true)
        assertEquals("两个消费者也只共用一份授权", 1, both.projections)
        assertEquals("两个消费者也只共用一条虚拟屏", 1, both.virtualDisplays)
        assertEquals("两个消费者也只共用一个帧源", 1, both.frameReaders)
        assertEquals(
            listOf(CaptureFrameHub.Sink.SCREENSHOT, CaptureFrameHub.Sink.RECORDER),
            both.sinks
        )
    }

    /** 会话还没建起来时不虚报资源；建起来之后三项资源恒等于 1，不因订阅者数量而变。 */
    @Test
    fun `topology_reports_no_resources_before_the_session_is_installed`() {
        val idle = CaptureFrameHub.topology(recorderSubscribed = false, sessionInstalled = false)
        assertEquals(0, idle.projections)
        assertEquals(0, idle.virtualDisplays)
        assertEquals(0, idle.frameReaders)

        val pendingRecorder = CaptureFrameHub.topology(recorderSubscribed = true, sessionInstalled = false)
        assertEquals(0, pendingRecorder.virtualDisplays)
        assertEquals(2, pendingRecorder.sinks.size)
    }

    /** 系统上限本身就是 1，不是我们选的余量。 */
    @Test
    fun `the_one_display_rule_is_a_system_limit`() {
        assertEquals(1, CaptureFrameHub.MAX_VIRTUAL_DISPLAYS_PER_PROJECTION)
        assertTrue(CaptureFrameHub.canCreateVirtualDisplay(displayAlreadyCreated = false))
        assertFalse(
            "第二次 createVirtualDisplay 会让系统判定授权被复用并停掉整个投影",
            CaptureFrameHub.canCreateVirtualDisplay(displayAlreadyCreated = true)
        )
    }

    /**
     * 结构性回归：录制拿不到 MediaProjection，就在类型上不可能再去建第二条显示。
     * 任何人想把投影对象重新塞回录制这条路，这个用例必须先红。
     */
    @Test
    fun `recorder_cannot_touch_the_projection_anymore`() {
        val offenders = ScreenRecorder::class.java.declaredMethods
            .filter { method ->
                method.parameterTypes.any { type -> type.name.contains("MediaProjection") } ||
                    method.returnType.name.contains("MediaProjection") ||
                    method.name.contains("MediaProjection")
            }
            .map { it.name }
        assertTrue("录制侧不允许再出现 MediaProjection：$offenders", offenders.isEmpty())
        // 订阅入口只吃输入空间，返回一个帧出口
        val subscribe = ScreenRecorder::class.java.declaredMethods
            .first { it.name == "subscribeForSession" }
        assertEquals(
            listOf("android.content.Context", "com.lingji.app.data.phone.InputDisplaySpace"),
            subscribe.parameterTypes.map { it.name }
        )
        assertEquals("com.lingji.app.data.phone.SharedFrameSink", subscribe.returnType.name)
    }

    // ------------------------------------------------------------ 取帧仲裁

    @Test
    fun `recorder_subscription_moves_screenshot_onto_the_pump_cache`() {
        assertEquals(
            CaptureFrameHub.ScreenshotRoute.DIRECT_PULL,
            CaptureFrameHub.screenshotRoute(recorderSubscribed = false)
        )
        assertEquals(
            CaptureFrameHub.ScreenshotRoute.PUMP_CACHE,
            CaptureFrameHub.screenshotRoute(recorderSubscribed = true)
        )
        // 没挂录制时不常驻泵帧：静止屏幕零额外开销，行为与统一之前一致
        assertFalse(CaptureFrameHub.shouldPump(recorderSubscribed = false))
        assertTrue(CaptureFrameHub.shouldPump(recorderSubscribed = true))
    }

    @Test
    fun `cache_only_serves_the_current_display_generation`() {
        assertFalse(CaptureFrameHub.cacheUsable(cachedGeneration = 3L, currentGeneration = 3L, filled = false))
        assertFalse(
            "旋转之后的旧帧尺寸对不上新的输入空间，拿它换算点击会把助理点到别处",
            CaptureFrameHub.cacheUsable(cachedGeneration = 2L, currentGeneration = 3L, filled = true)
        )
        assertTrue(CaptureFrameHub.cacheUsable(3L, 3L, true))
    }

    // ------------------------------------------------------------ 统一帧源的尺寸

    /** 一条尺寸同时喂两个消费者：截图要短边 ≤720，编码器要偶数边长。 */
    @Test
    fun `frame_size_satisfies_both_consumers`() {
        val cases = listOf(
            intArrayOf(1080, 2400), intArrayOf(2400, 1080), intArrayOf(1440, 3200),
            intArrayOf(1081, 2403), intArrayOf(720, 1280), intArrayOf(600, 400)
        )
        cases.forEach { (width, height) ->
            val space = space(width, height)
            val size = CaptureFrameHub.frameSize(space)
            assertTrue("$width x $height 短边必须收到 720 以内：$size",
                minOf(size.width, size.height) <= ScreenRecordingPolicy.MAX_ENCODE_SHORT_EDGE)
            assertTrue("$width x $height 边长必须为偶：$size", size.width % 2 == 0 && size.height % 2 == 0)
            assertEquals("帧源尺寸必须等于录制编码尺寸", size, ScreenRecordingPolicy.encoderSize(width, height))
        }
    }

    /**
     * 帧源是缩放过的，不是屏幕的 1:1 位图——这条把事实钉在测试里，
     * 免得有人拿帧尺寸当屏幕尺寸去做点击换算（截图一直是按比例换算的）。
     */
    @Test
    fun `frame_geometry_is_scaled_from_the_input_space`() {
        val big = space(1080, 2400)
        val bigFrame = CaptureFrameHub.frameSize(big)
        assertEquals(720, bigFrame.width)
        assertEquals(1600, bigFrame.height)
        assertFalse(
            "大屏的帧不是屏幕的 1:1 位图：换算必须按「图像尺寸 / 输入空间尺寸」的比例走",
            CaptureFrameHub.frameMatchesSpace(bigFrame.width, bigFrame.height, big)
        )
        // 小屏不放大：帧几何与输入空间一致，这时才是 1:1
        val small = space(720, 1280)
        val smallFrame = CaptureFrameHub.frameSize(small)
        assertTrue(CaptureFrameHub.frameMatchesSpace(smallFrame.width, smallFrame.height, small))
    }

    // ------------------------------------------------------------ 帧信箱

    @Test
    fun `mailbox_hands_the_latest_frame_to_the_consumer`() {
        val box = FrameMailbox()
        val frame = SharedFrame(IntArray(4) { it + 1 }, 2, 2, ptsUs = 1_000L, displayGeneration = 7L)

        assertTrue(box.publish(frame))
        val delivered = box.awaitFrame(0L)
        assertNotNull(delivered)
        assertEquals(4, delivered!!.pixelCount)
        assertEquals(2, delivered.width)
        assertEquals(2, delivered.height)
        assertEquals(1_000L, delivered.ptsUs)
        assertEquals(7L, delivered.displayGeneration)
        assertEquals(listOf(1, 2, 3, 4), delivered.pixels.take(4))
        assertEquals(1L, box.published)
        assertEquals(0L, box.dropped)
    }

    /** 只留最新一帧：录制没来取时后一帧直接覆盖前一帧，绝不攒队列。 */
    @Test
    fun `mailbox_keeps_only_the_newest_frame`() {
        val box = FrameMailbox()
        box.publish(frameOf(1))
        box.publish(frameOf(2))
        box.publish(frameOf(3))
        val delivered = box.awaitFrame(0L)!!
        assertEquals("取到的必须是最新那帧", 3, delivered.pixels[0])
        assertEquals(3L, box.published)
    }

    /**
     * 消费者正在读上一帧（busy）时必须丢帧，而不是覆写：
     * 「半新半旧」的画面会让助理按一张并不在屏幕上的图去点，比丢一帧危险得多。
     */
    @Test
    fun `mailbox_drops_instead_of_overwriting_a_frame_under_read`() {
        val box = FrameMailbox()
        assertTrue(box.publish(frameOf(1)))
        box.awaitFrame(0L) // 取走但不 complete：模拟编码器正在这一帧上忙
        assertFalse("消费者还没 complete，覆写窗口是关着的", box.publish(frameOf(2)))
        assertEquals(1L, box.dropped)
        assertEquals(1L, box.published)
        box.complete()
        assertTrue(box.publish(frameOf(3)))
        assertEquals(3, box.awaitFrame(0L)!!.pixels[0])
    }

    @Test
    fun `mailbox_never_publishes_after_stop`() {
        val box = FrameMailbox()
        box.requestStop()
        assertTrue(box.isStopped)
        assertFalse(box.publish(frameOf(1)))
        assertNull(box.awaitFrame(0L))
        assertEquals(1L, box.dropped)
    }

    /** [FrameMailbox.requestStop] 必须唤醒正在等帧的录制线程，否则「停止录制」要拖到超时才生效。 */
    @Test
    fun `stop_wakes_a_waiting_consumer_immediately`() {
        val box = FrameMailbox()
        var result: Any? = NOT_RUN
        val waiter = Thread { result = box.awaitFrame(5_000L) }.apply {
            isDaemon = true
            start()
        }
        // 等它真的进到 wait 里（带超时的 wait 是 TIMED_WAITING），否则测不到「唤醒」这一件事
        val waitDeadline = System.currentTimeMillis() + 2_000L
        while (!waiter.state.isBlockedOnMonitor() && System.currentTimeMillis() < waitDeadline) {
            Thread.yield()
        }
        assertTrue("录制线程应当正阻塞在等帧上，实际 ${waiter.state}", waiter.state.isBlockedOnMonitor())
        val startedAt = System.currentTimeMillis()
        box.requestStop()
        waiter.join(2_000L)
        assertFalse("录制线程应该被唤醒并退出", waiter.isAlive)
        assertNull("被 stop 叫醒时给的是「没有帧」，不能凭空造一帧", result)
        assertTrue(
            "唤醒必须在毫秒级，不能等满 5 秒超时",
            System.currentTimeMillis() - startedAt < 1_000L
        )
    }

    /** 空信箱只能等到超时，不会凭空造出一帧。 */
    @Test
    fun `await_on_an_empty_mailbox_times_out_without_a_frame`() {
        val box = FrameMailbox()
        assertNull(box.awaitFrame(20L))
        assertEquals(0L, box.published)
        assertEquals(0L, box.dropped)
    }

    /** 非法帧（零面积）不进信箱。 */
    @Test
    fun `mailbox_rejects_an_empty_frame`() {
        val box = FrameMailbox()
        assertFalse(box.publish(SharedFrame(IntArray(0), 0, 0, 1L, 1L)))
        assertEquals(1L, box.dropped)
    }

    // ------------------------------------------------------------ 录制跟着共享帧源走

    @Test
    fun `recorder_follows_the_shared_frame_source`() {
        assertTrue(
            "录制不得自建显示，采集换绑时它只换帧的来路、不切段",
            ScreenRecordingPolicy.followsSharedFrameSource()
        )
    }

    /** 带超时的 `Object.wait` 落在 TIMED_WAITING，不带超时的是 WAITING。 */
    private fun Thread.State?.isBlockedOnMonitor(): Boolean =
        this == Thread.State.WAITING || this == Thread.State.TIMED_WAITING

    private fun frameOf(value: Int) = SharedFrame(IntArray(4) { value }, 2, 2, value.toLong() * 1_000L, 1L)

    private fun space(width: Int, height: Int) =
        InputDisplaySpace(width, height, 440, 0, "unit-test")

    private companion object {
        /** 「线程压根没跑」的哨兵，用来区分「等到了 null」与「没等到」。 */
        val NOT_RUN = Any()
    }
}
