package com.lingji.app.data.phone

/**
 * 统一采集链路的拓扑与仲裁（纯 JVM，不碰 Android API）。
 *
 * 这一层存在的理由是一条系统硬约束。AOSP android14 的
 * `MediaProjectionManagerService.MediaProjection` 里：
 *
 * ```java
 * // Set if MediaProjection#createVirtualDisplay has been invoked previously
 * // (it should only be called once).
 * private int mVirtualDisplayId = INVALID_DISPLAY;
 * ...
 * final boolean virtualDisplayCreated = mVirtualDisplayId != INVALID_DISPLAY;
 * final boolean isValid = !hasTimedOut && (mCountStarts <= 1) && !virtualDisplayCreated;
 * if (!isValid) {
 *     if (mInjector.shouldMediaProjectionPreventReusingConsent(mProjectionGrant)) {
 *         mProjectionGrant.stop();      // 通知栏那条投屏提示就是在这一步消失的
 *         throw new SecurityException("... Don't take multiple captures by invoking "
 *             + "MediaProjection#createVirtualDisplay multiple times on the same instance.");
 *     }
 * }
 * ```
 *
 * 而 `DisplayManagerService.createVirtualDisplayInternal` 在建每条投影虚拟屏时都会
 * `projection.isValid()`，并在成功后 `projection.notifyVirtualDisplayCreated(displayId)`
 * ——注释写得很直白："Indicate that this projection has been used to record, and can't be
 * used again."。兼容开关 `MEDIA_PROJECTION_PREVENTS_REUSING_CONSENT` 是
 * `@EnabledSince(targetSdkVersion = UPSIDE_DOWN_CAKE)`，本应用 targetSdk 34 因此**必然生效**。
 *
 * 结论：同一个 MediaProjection 上建第二条 VirtualDisplay 不是「挤掉第一条」，而是**整个投影被判为
 * 复用了授权并当场被系统停掉**。所以这条链路只有一个投影、一条显示、一个帧源，
 * 截图与录制都只是它的消费者。上面那段约束在这里落成可断言的形状：
 * [topology] 永远只报一条显示，[canCreateVirtualDisplay] 对第二次建显示一律说不。
 *
 * 顺带一条同类约束的正面用法：帧源只有一条 Surface，因此「谁在什么时候取帧」必须仲裁清楚
 * （见 [screenshotRoute]），否则两边会互相把对方的那一帧 `acquireLatestImage()` 走。
 */
internal object CaptureFrameHub {

    /** 一个投影在一个会话生命周期内允许的虚拟屏数量——这是系统上限，不是风格偏好。 */
    const val MAX_VIRTUAL_DISPLAYS_PER_PROJECTION = 1

    /** 截图这一帧从哪来。 */
    enum class ScreenshotRoute {
        /** 没挂录制：截图线程直接向唯一帧源取帧（与统一之前完全一致的行为）。 */
        DIRECT_PULL,

        /** 挂了录制：帧由采集泵独占取走并分发，截图吃泵缓存。 */
        PUMP_CACHE
    }

    /** 同一条帧源上的消费者。 */
    enum class Sink { SCREENSHOT, RECORDER }

    /**
     * 当前链路的形状。用来把「只有一条显示」这件事变成可测的断言，
     * 而不只是文档里的一句承诺：任何人再加第二条显示，这里就会对不上。
     */
    data class Topology(
        val projections: Int,
        val virtualDisplays: Int,
        val frameReaders: Int,
        val sinks: List<Sink>
    )

    /** @param recorderSubscribed 录制是否已订阅帧源；@param sessionInstalled 会话是否已建好显示与帧源 */
    fun topology(recorderSubscribed: Boolean, sessionInstalled: Boolean = true): Topology {
        val sinks = ArrayList<Sink>(2)
        sinks.add(Sink.SCREENSHOT)
        if (recorderSubscribed) sinks.add(Sink.RECORDER)
        val resources = if (sessionInstalled) 1 else 0
        return Topology(
            projections = resources,
            virtualDisplays = resources,
            frameReaders = resources,
            sinks = sinks
        )
    }

    /**
     * 这条投影还能不能再建一条虚拟屏。
     *
     * 已经有了一条就必须说不：第二条不会「顶掉」第一条，它会让系统判定授权被复用、
     * 直接 stop 整个投影（见类注释）。宁可少一路功能，也不能把正在用的读屏会话换掉。
     */
    fun canCreateVirtualDisplay(displayAlreadyCreated: Boolean): Boolean = !displayAlreadyCreated

    /**
     * 订阅录制后，截图改吃泵缓存：录制需要连续帧，泵必须独占 `acquireLatestImage()`，
     * 两边各自取帧只会互相偷帧。
     */
    fun screenshotRoute(recorderSubscribed: Boolean): ScreenshotRoute =
        if (recorderSubscribed) ScreenshotRoute.PUMP_CACHE else ScreenshotRoute.DIRECT_PULL

    /** 只有真的挂了录制才需要常驻泵帧：没挂时截图自己按需取，静止屏幕零开销，与统一之前一致。 */
    fun shouldPump(recorderSubscribed: Boolean): Boolean = recorderSubscribed

    /**
     * 泵缓存能不能当作本次截图的帧。
     *
     * 代次必须与当前显示一致：旋转/重建之后缓存里那张帧的尺寸已经对不上新的输入空间，
     * 拿它换算点击位置会把助理点到别处去——这条与上一帧兜底（`retainedFrameLocked`）的代次规则同源。
     */
    fun cacheUsable(cachedGeneration: Long, currentGeneration: Long, filled: Boolean): Boolean =
        filled && cachedGeneration == currentGeneration

    /**
     * 统一帧源的像素尺寸：**同时**满足两个消费者的那一档。
     *
     * 截图只需要短边 720（`MAX_SHORT_EDGE` 本来就会压到这个值），录制的编码尺寸短边上限也是 720
     * 且要求偶数边长，所以一条 `encoderSize` 就把两边都喂饱了——比原先「截图吃全屏、录制自己
     * 再开一条 720 的显示」省下一整组全屏缓冲。取这个值而不是屏幕原始分辨率的另一个好处是：
     * 编码几何与帧几何天然一致，正常情况下一条像素都不用重采样。
     */
    fun frameSize(space: InputDisplaySpace): ScreenRecordingPolicy.EncoderSize =
        ScreenRecordingPolicy.encoderSize(space.width, space.height)

    /**
     * 帧几何与显示几何的对应关系：帧源尺寸是按 [frameSize] 缩放的，
     * 因此 [InputDisplaySpace] 与帧像素之间存在一个统一比例，点击换算必须按它折算。
     *
     * 截图那边一直是按「图像尺寸 / 输入空间尺寸」比例换算的，这里只是把这个事实显式化，
     * 免得有人误以为帧就是 1:1 的屏幕位图。
     */
    fun frameMatchesSpace(frameWidth: Int, frameHeight: Int, space: InputDisplaySpace): Boolean =
        frameWidth == space.width && frameHeight == space.height
}

/**
 * 统一帧源分发出来的一份帧：像素副本 + 元数据。
 *
 * ⚠️ [pixels] 是泵持有的**复用缓冲**，只在 [SharedFrameSink.onFrame] 期间有效。
 * 消费者要留就自己拷走（录制是就地转 I420，正好不需要留）。之所以不做每帧一拷贝：
 * 720×1600 的 IntArray 是 4.6MB，按 15fps 拷给订阅者就是每秒 70MB 的纯垃圾。
 */
internal class SharedFrame(
    val pixels: IntArray,
    val width: Int,
    val height: Int,
    /** 系统单调时钟微秒，原样来自 `Image.timestamp / 1000`：录制用它当样本 PTS。 */
    val ptsUs: Long,
    /** 取帧时的显示代次，与 [CapturedFrame.displayGeneration] 同一套语义。 */
    val displayGeneration: Long
)

/** 帧源订阅者：实现必须**同步**消费完这份帧，不得把它存起来延后处理。 */
internal fun interface SharedFrameSink {
    fun onFrame(frame: SharedFrame)
}

/**
 * 单槽帧信箱：生产者是采集泵线程，消费者是录制线程。
 *
 * 之所以要这么一层，是因为两边的节奏完全不同：泵必须**永远不被堵住**（它一停，截图缓存、
 * 自愈探针、以及「这个会话到底还出不出帧」的判定全都停），而编码器会随机地慢一下
 * （`dequeueInputBuffer` 拿不到缓冲、码控在堆积时突然变慢）。所以这里只留最新一帧：
 * 录制没跟上就直接**丢帧**，绝不回压。丢帧对录制的代价只是那一瞬间没有新画面，
 * 对采集的代价如果是「整条读屏卡住」就完全不可接受了。
 *
 * [publish] 会把像素拷进信箱自己的缓冲，因此 [awaitFrame] 拿到的那份 [SharedFrame] 在
 * [complete] 之前不会被覆写（覆写窗口被 [busy] 挡住），录制不必每帧再自己拷一次。
 * 纯 JVM：单测可以直接钉住「忙时丢帧」「停止时唤醒等待者」这些容易写错的边界。
 */
internal class FrameMailbox {

    /** 一帧的可消费视图：像素缓冲由信箱持有，只在 busy 期间有效。 */
    class Delivered(
        val pixels: IntArray,
        val width: Int,
        val height: Int,
        val pixelCount: Int,
        val ptsUs: Long,
        val displayGeneration: Long
    )

    /** 必须是 `java.lang.Object`：Kotlin 的 `Any` 不暴露 wait/notifyAll。 */
    private val lock = java.lang.Object()

    /** 复用缓冲：容量按需增长，正常一路录制到底只分配一次。 */
    private var scratch = IntArray(0)

    private var armed = false
    private var busy = false
    private var armedWidth = 0
    private var armedHeight = 0
    private var armedCount = 0
    private var armedPtsUs = 0L
    private var armedGeneration = 0L

    @Volatile
    private var stopped = false

    /** 收到多少帧、丢了多少帧：录制探针与单测都靠它对账。 */
    @Volatile
    var published = 0L
        private set

    @Volatile
    var dropped = 0L
        private set

    val isStopped: Boolean get() = stopped

    /** 泵线程调用。返回 true 表示这帧被接走；false 表示录制还没空出来，丢掉。 */
    fun publish(frame: SharedFrame): Boolean {
        if (stopped) {
            dropped += 1
            return false
        }
        val count = frame.width * frame.height
        if (count <= 0) {
            dropped += 1
            return false
        }
        synchronized(lock) {
            // busy：录制正在读上一帧的缓冲，此刻覆写会给出「半新半旧」的画面，比丢一帧更糟。
            // armed：上一帧还没被取走，直接换掉它（只留最新，符合丢帧策略）。
            if (busy) {
                dropped += 1
                return false
            }
            if (scratch.size < count) scratch = IntArray(count)
            System.arraycopy(frame.pixels, 0, scratch, 0, count)
            armed = true
            armedWidth = frame.width
            armedHeight = frame.height
            armedCount = count
            armedPtsUs = frame.ptsUs
            armedGeneration = frame.displayGeneration
            published += 1
            lock.notifyAll()
            return true
        }
    }

    /**
     * 录制线程调用：等最多 [timeoutMs] 拿一帧。
     * 返回 null 表示这段时间没有新帧（或被停止），调用方应当照常搬运编码器输出。
     */
    fun awaitFrame(timeoutMs: Long): Delivered? = synchronized(lock) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!armed && !stopped) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0L) return null
            runCatching { lock.wait(left) }
        }
        if (!armed) return null
        armed = false
        busy = true
        Delivered(scratch, armedWidth, armedHeight, armedCount, armedPtsUs, armedGeneration)
    }

    /** 录制线程消费完这帧后调用，重新开放 [publish] 的覆写窗口。 */
    fun complete() {
        synchronized(lock) { busy = false }
    }

    /** 停止：唤醒等待者，之后的 [publish] 一律丢弃。幂等。 */
    fun requestStop() {
        synchronized(lock) {
            if (stopped) return
            stopped = true
            armed = false
            lock.notifyAll()
        }
    }
}
