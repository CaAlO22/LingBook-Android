package com.lingji.app.data.phone

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.lingji.app.R
import com.lingji.app.data.phone.ScreenRecordingPolicy.RecorderState
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「设备操作录制」的执行层：统一采集链路里的**第二个帧消费者**。
 *
 * 3.4.2 之前它自己建一条虚拟屏（「同一个投影 → 第二条虚拟屏 → 编码器 → mp4」）。那是错的：
 * AOSP android14 的 `MediaProjectionManagerService` 把「已经建过 VirtualDisplay」当成
 * **授权被复用**，`isValid()` 直接返回 false，而 `shouldMediaProjectionPreventReusingConsent`
 * 对 targetSdk 34+ 恒为真 → 系统当场 `mProjectionGrant.stop()`（通知栏那条共享提示立刻消失）
 * 并抛 `SecurityException("… Don't take multiple captures by invoking
 * MediaProjection#createVirtualDisplay multiple times on the same instance.")`。
 * 现场表现就是用户报的「刚点完开始共享，共享通知就没了、agent 读不到屏」——
 * 停掉的不是第二条显示，是**整个投影**，截图和录制一起死。详见 [CaptureFrameHub] 的类注释。
 *
 * 现在这条路只剩「订阅共享帧源 → 转 I420 → 编码器 → mp4」：
 * 本对象**不再持有 MediaProjection**，也就在类型上不可能再去建第二条显示。
 *
 * 下面几条是刻意的，改动前请先读完理由：
 *
 * 1) **只跟采集会话同生死，不跟工作流。** 采集会话建立成功且总开关打开就订阅，
 *    会话释放（通知栏停止 / 系统回收 onStop / 接管 / 建立失败 / 开关关闭）就收尾。
 *    工作流既不控制启停、也不参与关联，助理在工作流之外的操作同样会被录下来——这是需求而不是疏漏。
 * 2) **消费者之间只靠一帧的拷贝相连，不共享锁。** 泵线程 [onSharedFrame] 只做一次像素拷贝，
 *    编码器慢就丢帧（[FrameMailbox] 是单槽信箱），绝不把采集泵堵住——截图与投影自愈都靠那条泵。
 *    反过来录制的任何失败也只影响这一路文件：所有出口都是 runCatching + 日志。
 * 3) **单文件不切段。** MediaMuxer 的轨道参数建轨后不能中途改，所以编码尺寸在起录时钉死。
 *    旋转之后共享帧源的尺寸会跟着真实屏幕变，这里用 [ScreenRecordingPolicy.fitForFrameSize]
 *    把新尺寸的帧等比摆进固定画布（黑边 + 缩放），与以前「SF 把内容塞进固定尺寸 Surface」
 *    看到的一致，文件继续连着写。见 [ScreenRecordingPolicy.followsSharedFrameSource]。
 * 4) **进程级状态放在本对象。** [ScreenCaptureService] 的会话状态本来就是 companion 里的静态位
 *    （服务实例被换掉时旧引用还得能释放），录制与它同构：重资源由工作线程独占，
 *    跨线程只有「要不要停」和「最新那一帧」这两件事。
 *
 * ⚠️ **模拟器上能验到什么、验不到什么**（MuMu Player 12 / Android 12）：
 * 可验——帧订阅只建一条显示、样本累计写入、EOS 与 moov 收尾、MediaStore 落盘与播放入口、
 * 开关默认关时零资源占用、探针连续。
 * **不可验——画面与码流内容**：byte-buffer 输入路在 MuMu 上应用写进去的字节根本到不了编码器
 * （spike 已定位，换 OMX.google.h264.encoder 结果逐字节相同）。所以画面正确性只有纯 JVM
 * 单测与离线 ffmpeg 核对支撑，真机验证另行安排。
 * 另外，统一链路后不再有「编码器 input surface 零拷贝」这条首选路：一路显示只有一条输出
 * Surface，它必须给 ImageReader（否则截图取不到帧），代价就是录制要自己算一次 RGBA→I420。
 */
internal object ScreenRecorder {

    private const val TAG = "ScreenRecorder"
    private const val CHANNEL_SAVED = "screen_record"
    private const val CHANNEL_ALERT = "screen_record_alert"
    private const val NOTIFY_SAVED = 0x0CB
    private const val NOTIFY_CAPPED = 0x0CC
    private const val MB = 1024L * 1024L

    /** 工作线程等一帧的最长时间：到点也顺手把编码器输出搬一次，静止屏幕期间不会攒着不写。 */
    private const val FRAME_WAIT_MS = 250L

    /** 一轮最多搬这么多输出样本：正常就是一条，多几条是编码器攒了，兜个上限免得空转。 */
    private const val DRAIN_BATCH = 32

    private val gate = Any()

    @Volatile
    private var state: RecorderState = RecorderState.IDLE

    @Volatile
    private var stopReason = ""

    /**
     * 会话代号：每次订阅自增。工作线程只允许在代号仍是自己那一轮时回写 [state] 与
     * [activeMailbox]——「停止后立刻重新授权」时旧线程正在收尾，晚一步回写就会把新那一路
     * 打成 FINISHED，对外表现成「明明在录却被当成没录」。
     */
    @Volatile
    private var sessionToken = 0L

    /** 已写进 muxer 的样本字节与帧数：按探针节奏回写，供对外展示与日志使用。 */
    @Volatile
    private var writtenBytes = 0L

    @Volatile
    private var framesMuxed = 0

    /**
     * 最新那一路的帧信箱：泵线程只往它投递。
     *
     * 旧那一路收尾期间不再从这里取帧（接管时 [stopForSession] 已经把它置空并换新），
     * 所以「两路同时存在」不会互相偷帧，也不会把停止标志复位错对象——
     * 停止条件跟着信箱走，而不是跟着一个全局布尔走。
     */
    @Volatile
    private var activeMailbox: FrameMailbox? = null

    /** 对外可见的录制状态（不含总开关：开关要带 Context 读 prefs，由订阅方自己判）。 */
    fun snapshot(): ScreenRecordingPolicy.RecorderSnapshot = ScreenRecordingPolicy.RecorderSnapshot(
        state = state, writtenBytes = writtenBytes, framesMuxed = framesMuxed
    )

    /**
     * 采集会话可用且总开关打开时**订阅共享帧源**，返回挂在帧源上的 sink；
     * 没订阅成功（总开关关着 / 已有一路在录）返回 null，调用方不必再做任何事。
     *
     * 与 3.4.2 之前 `startForSession(context, projection, space)` 的区别不只是少了个参数：
     * 拿不到 [android.media.projection.MediaProjection]，就在类型上不可能再去建第二条
     * VirtualDisplay——那正是这次线上问题的根因（同投影建第二条显示会被系统判定为
     * 复用授权并停掉整个投影，见 [CaptureFrameHub]）。
     */
    fun subscribeForSession(context: Context, space: InputDisplaySpace): SharedFrameSink? {
        if (!ScreenRecordSettings.isEnabled(context)) {
            Log.i(TAG, "subscribe-skipped reason=master-off")
            return null
        }
        val box = FrameMailbox()
        val token = synchronized(gate) {
            if (!ScreenRecordingPolicy.shouldStartRecording(
                    ScreenRecordingPolicy.RecorderSnapshot(masterEnabled = true, state = state)
                )
            ) {
                Log.i(TAG, "subscribe-skipped reason=busy state=$state")
                return null
            }
            sessionToken += 1
            stopReason = ""
            writtenBytes = 0L
            framesMuxed = 0
            state = RecorderState.STARTING
            // 在 gate 内挂上信箱：否则并发的 stopForSession 可能先看到 null、
            // 再把这一路漏掉（既不停止也不摘除，白泵一帧都无人取）。
            activeMailbox = box
            sessionToken
        }
        val app = context.applicationContext
        Thread { runSession(app, space, box, token) }.apply {
            name = "lingji-screen-record"
            isDaemon = true
            start()
        }
        val size = CaptureFrameHub.frameSize(space)
        Log.i(TAG, "subscribed frame=${size.width}x${size.height} screen=${space.width}x${space.height}@${space.densityDpi}dpi token=$token")
        return SharedFrameSink { frame -> onSharedFrame(frame) }
    }

    /**
     * 采集泵线程调用：把这一帧交给录制。
     *
     * **绝不阻塞**：这条线程同时负责维护截图缓存与「镜像还通不通」的证据，被编码器堵住
     * 就等于把读屏一起拖死。信箱忙就直接丢帧（[FrameMailbox.publish]）。
     */
    fun onSharedFrame(frame: SharedFrame) {
        val box = activeMailbox ?: return
        runCatching { box.publish(frame) }.onFailure { Log.w(TAG, "publish-frame-failed", it) }
    }

    /** 当前是否有订阅在挂着帧源（服务侧据此决定要不要继续泵帧）。 */
    internal fun isSubscribed(): Boolean = activeMailbox != null

    /**
     * 采集会话释放 / 总开关关闭 / 建立失败时调用：退订并收尾。
     *
     * **绝不阻塞**：调用方可能正握着 captureLock，或在 MediaProjection 回调里。等 EOS 收尾要
     * 几秒，同步等待会把截图一起堵死，所以这里只关信箱，文件由工作线程异步收尾。
     * 重复调用无副作用。
     */
    fun stopForSession(reason: String) {
        val box = synchronized(gate) {
            if (!ScreenRecordingPolicy.shouldStopRecording(state) && activeMailbox == null) return
            stopReason = reason
            if (ScreenRecordingPolicy.shouldStopRecording(state)) state = RecorderState.STOPPING
            val current = activeMailbox
            activeMailbox = null
            current
        }
        box?.requestStop()
        Log.i(TAG, "stop-requested reason=$reason frames=$framesMuxed writtenMb=${writtenBytes / MB}")
    }

    /**
     * 设置页拨动总开关：关掉立刻收尾当前这一段；打开且已有可用采集会话时立即订阅帧源。
     *
     * 开关与会话是两个独立维度——用户可能先授权再打开关，也可能先打开关再授权，
     * 两个方向都要接得上，否则会出现「开了开关却整场没录」。
     * 起这一路的是 [ScreenCaptureService.attachRecorder]：它同时负责把采集泵开起来。
     */
    fun applyMasterSwitch(context: Context, enabled: Boolean) {
        ScreenRecordSettings.setEnabled(context, enabled)
        if (!enabled) {
            stopForSession("switch-off")
            // 一并把泵关掉：没有订阅者还留着泵帧线程，就是白白逐像素拷一帧。
            ScreenCaptureService.detachRecorder("switch-off")
            return
        }
        if (ScreenCaptureService.sessionSpace() == null) {
            // 关着又拨开、但当下没在共享：不报错也不空转，等采集会话建好那条路再订阅
            Log.i(TAG, "master-switch=on but no live capture session")
        } else {
            ScreenCaptureService.attachRecorder(context)
        }
    }

    // ---------------------------------------------------------------- 工作线程

    /** 工作线程主体：建编码器 → 从信箱取帧 → 搬样本 → 收尾落盘。任何一步失败都只是这一路录制没成，不影响采集。 */
    private fun runSession(app: Context, space: InputDisplaySpace, box: FrameMailbox, token: Long) {
        val size = CaptureFrameHub.frameSize(space)
        val startedAtMs = System.currentTimeMillis()
        var output: RecordingOutput? = null
        var handle: EncoderHandle? = null
        var capped = false
        var pump: Pump? = null
        // 只喂 EOS 用的最后一个原始 PTS；对账用的写盘时间戳在 Pump 里
        var lastPtsUs = -1L
        try {
            output = RecordingOutput.open(app, ScreenRecordingPolicy.displayName(timestamp()))
            if (output == null) {
                Log.w(TAG, "record-start-failed stage=output target=Movies/灵记")
                return
            }
            handle = openEncoder(size, output)
            if (handle == null) {
                output.discard(app)
                Log.w(TAG, "record-start-failed stage=encoder size=${size.width}x${size.height}")
                return
            }
            pump = Pump(output.muxer)
            publishState(token, RecorderState.RUNNING)
            Log.i(
                TAG, "recording size=${size.width}x${size.height} fps=${ScreenRecordingPolicy.FRAME_RATE} " +
                    "bitrate=${ScreenRecordingPolicy.BITRATE_BPS} path=shared-frame-source " +
                    "target=${output.logPath}"
            )

            val codec = handle.codec
            val frameSize = ScreenRecordingPolicy.i420FrameSize(handle.stride, handle.sliceHeight).toInt()
            val frame = if (frameSize > 0) ByteArray(frameSize) else ByteArray(0)
            var lastProbeAtMs = startedAtMs

            while (!box.isStopped) {
                val delivered = box.awaitFrame(FRAME_WAIT_MS)
                if (delivered != null) {
                    try {
                        val pts = feedOneFrame(handle, delivered, size, codec, frame)
                        if (pts != null) lastPtsUs = pts
                    } finally {
                        box.complete()
                    }
                }
                // 没有新帧也要把输出搬走：编码器输出缓冲有限，攒着会把输入侧卡死。
                if (drainAvailable(codec, pump)) break
                if (pump.capReached) {
                    capped = true
                    break
                }
                val now = System.currentTimeMillis()
                if (now - lastProbeAtMs >= ScreenRecordingPolicy.PROBE_INTERVAL_MS) {
                    lastProbeAtMs = now
                    writtenBytes = pump.writtenBytes
                    framesMuxed = pump.framesMuxed
                    Log.i(TAG, probeText(startedAtMs, now, pump, box))
                }
            }

            // 收尾：喂 EOS，把编码器队列里剩下的帧全部搬进文件——moov 只在 stop() 时写。
            queueEos(codec, lastPtsUs)
            val sawEos = pump.drainUntil(codec, ScreenRecordingPolicy.EOS_WAIT_MS)
            if (!sawEos) Log.w(TAG, "eos-timeout waitMs=${ScreenRecordingPolicy.EOS_WAIT_MS} frames=${pump.framesMuxed}")

            val durationMs = pump.durationMs()
            val saved = output.finish(app, pump.writtenBytes, durationMs, size)
            Log.i(
                TAG, "finalized reason=" + (if (capped) "size-cap" else stopReason.ifEmpty { "requested" }) +
                    " frames=${pump.framesMuxed} writtenMb=${pump.writtenBytes / MB} " +
                    "durationMs=$durationMs eos=$sawEos saved=${saved?.uri}"
            )
            Log.i(
                TAG, "frame-account fed=${box.published} dropped=${box.dropped} " +
                    "queued=${handle.framesQueued} no-input-buffer=${handle.encoderStalls} " +
                    "dup-pts=${handle.duplicated} muxer-pts=${pump.lastWrittenPtsUs}"
            )
            if (saved != null) notifySaved(app, saved.uri, pump.writtenBytes, durationMs, capped)
            if (saved == null) output.discard(app)
        } catch (t: Throwable) {
            Log.w(TAG, "record-session-failed", t)
            output?.discard(app)
        } finally {
            val live = pump
            if (live != null) {
                writtenBytes = live.writtenBytes
                framesMuxed = live.framesMuxed
            }
            releaseAll(handle)
            box.requestStop()
            publishState(token, RecorderState.FINISHED)
            // 录制自己收场（触顶 1GB、编码器崩、文件写不下去）也要把订阅摘掉，否则采集泵会一直白泵。
            // 只在「信箱还是本轮这一个」时摘：接管之后旧线程不得把新一路从帧源上拽下来。
            val mine = synchronized(gate) {
                if (activeMailbox !== box) false else {
                    activeMailbox = null
                    true
                }
            }
            if (mine) {
                runCatching { ScreenCaptureService.detachRecorder("recorder-ended") }
            }
        }
    }

    /**
     * 「镜像还在不在喂帧」探针。
     *
     * PTS 取自**写进文件的样本**而不是本地喂帧时刻：编码器有输出队列延迟，拿喂帧时刻对账会
     * 把编码器启动那一秒算成断流。起点用第一个样本的时刻，帧数与丢帧数则来自信箱——
     * 统一链路后「录制掉帧」是正常现象（编码器跟不上就丢，绝不回压采集泵），
     * 只有 `published=0` 才说明共享帧源根本没送帧。
     */
    private fun probeText(startSessionMs: Long, nowMs: Long, pump: Pump, box: FrameMailbox): String {
        val baselineMs = pump.firstSampleAtMs ?: nowMs
        return ScreenRecordingPolicy.buildProbe(
            firstPtsUs = pump.firstWrittenPtsUs,
            lastPtsUs = pump.lastWrittenPtsUs,
            startedAtMs = baselineMs,
            nowMs = nowMs,
            lastSampleAtMs = pump.lastSampleAtMs,
            framesMuxed = pump.framesMuxed,
            writtenBytes = pump.writtenBytes
        ).logText() +
            (if (pump.firstSampleAtMs == null) " no-sample-yet startMs=${nowMs - startSessionMs}" else "") +
            " fed=${box.published} dropped=${box.dropped}"
    }

    /**
     * 喂一帧给编码器：共享帧源的像素 → I420 → byte-buffer 输入。
     *
     * 三条边界都是刻意的：
     * - **拿不到输入缓冲就丢这一帧**（`dequeueInputBuffer(0)`，超时给 0）：这里在录制线程上，
     *   阻塞虽然不会直接堵住采集泵（帧是拷进信箱的），但会让采集泵下一次 `publish` 撞上
     *   busy 而连续丢帧，还会拖慢退订时的收尾；丢帧对录制的代价只是那一瞬没有新画面；
     * - **帧几何与编码几何不一致时（旋转）先等比摆进固定画布**，见
     *   [ScreenRecordingPolicy.fitForFrameSize]，不动编码器也不切段；
     * - 屏幕静止时本来就没有新帧，这里不会被空转调用，也**不补假帧**——重复帧只会白撑体积。
     *
     * @return 这帧的 PTS（微秒，系统单调时钟），供收尾时喂 EOS；没喂出去就是 null
     */
    private fun feedOneFrame(
        handle: EncoderHandle,
        delivered: FrameMailbox.Delivered,
        size: ScreenRecordingPolicy.EncoderSize,
        codec: MediaCodec,
        frame: ByteArray
    ): Long? {
        if (frame.isEmpty() || delivered.pixelCount <= 0) return null
        return try {
            val index = runCatching { codec.dequeueInputBuffer(0) }.getOrDefault(-1)
            if (index < 0) {
                handle.encoderStalls += 1
                null
            } else {
                val input = codec.getInputBuffer(index) ?: return null
                val fit = ScreenRecordingPolicy.fitForFrameSize(
                    size.width, size.height, delivered.width, delivered.height
                )
                RgbaToI420.fitPixels(
                    delivered.pixels, delivered.width, delivered.height,
                    handle.canvas, size.width, size.height, fit
                )
                RgbaToI420.writeI420(
                    handle.canvas, size.width, size.height, handle.stride, handle.sliceHeight, frame
                )
                val ptsUs = delivered.ptsUs
                input.clear()
                input.put(frame)
                // 同一帧的 PTS 必须严格递增，重复时间戳会让 muxer 丢样本（见 Pump.write 的注释）；
                // 帧来自同一泵、时间戳单调，这里只兜住「两次 publish 撞上同一纳秒」的极端。
                if (ptsUs <= handle.lastQueuedPtsUs) {
                    // 不 queue 这个 index：缓冲区留在调用方手里，下次 dequeue 还会拿到它。
                    handle.duplicated += 1
                    null
                } else {
                    handle.lastQueuedPtsUs = ptsUs
                    runCatching { codec.queueInputBuffer(index, 0, frame.size, ptsUs, 0) }
                        .onFailure { Log.w(TAG, "queue-frame-failed", it) }
                    handle.framesQueued += 1
                    ptsUs
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "feed-frame-failed", t)
            null
        }
    }

    /**
     * 把编码器输出**能取多少取多少**地搬进 muxer；返回 true 表示已看到 EOS。
     *
     * 统一链路后新帧只在泵送时到达，不再有一条「一边取镜像一边搬输出」的死循环兜底，
     * 所以静止屏幕上也要有人搬输出，否则输出缓冲攒满就把输入侧卡死了。
     * [DRAIN_BATCH] 是上限而不是目标：正常情况下每轮就是一条。
     */
    private fun drainAvailable(codec: MediaCodec, pump: Pump): Boolean {
        repeat(DRAIN_BATCH) {
            if (pump.drain(codec, 0)) return true
            if (pump.capReached) return true
        }
        return false
    }

    /** 字节缓冲路的 EOS：空样本 + BUFFER_FLAG_END_OF_STREAM。 */
    private fun queueEos(codec: MediaCodec, ptsUs: Long): Long {
        val index = runCatching { codec.dequeueInputBuffer(10_000) }.getOrDefault(-1)
        if (index >= 0) {
            runCatching { codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
                .onFailure { Log.w(TAG, "queue-eos-failed", it) }
        }
        return ptsUs
    }

    /**
     * 起编码器。**只有一条 byte-buffer 路**：
     * 统一链路里那一帧要先给 ImageReader（截图与自愈探针都靠它），一条显示只有一条输出
     * Surface，因此「编码器 input surface 直挂虚拟屏」那条零拷贝首选路结构上就不成立了。
     * 代价是每帧多一次 RGBA→I420；换来的是投影不再被系统判成复用授权而整个停掉。
     */
    private fun openEncoder(
        size: ScreenRecordingPolicy.EncoderSize,
        output: RecordingOutput
    ): EncoderHandle? {
        var codec: MediaCodec? = null
        return try {
            codec = newCodec(size, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)
            val format = runCatching { codec.inputFormat }.getOrNull()
            val stride = format?.let {
                if (it.containsKey(MediaFormat.KEY_STRIDE)) it.getInteger(MediaFormat.KEY_STRIDE) else null
            }?.takeIf { it >= size.width } ?: size.width
            val sliceHeight = format?.let {
                if (it.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) it.getInteger(MediaFormat.KEY_SLICE_HEIGHT) else null
            }?.takeIf { it >= size.height } ?: size.height
            EncoderHandle(codec, stride, sliceHeight, size, output)
        } catch (t: Throwable) {
            Log.w(TAG, "encoder-unavailable cause=${t.javaClass.simpleName}:${t.message}")
            releaseQuietly(codec = codec)
            null
        }
    }

    private fun newCodec(size: ScreenRecordingPolicy.EncoderSize, colorFormat: Int): MediaCodec {
        val codec = MediaCodec.createEncoderByType(ScreenRecordingPolicy.MIME_TYPE)
        val format = MediaFormat.createVideoFormat(ScreenRecordingPolicy.MIME_TYPE, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
            setInteger(MediaFormat.KEY_BIT_RATE, ScreenRecordingPolicy.BITRATE_BPS)
            setInteger(MediaFormat.KEY_FRAME_RATE, ScreenRecordingPolicy.FRAME_RATE)
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, ScreenRecordingPolicy.I_FRAME_INTERVAL_SECONDS)
            // 屏幕内容绝大多数时间是静止的：VBR 让静止画面几乎不花钱（P 帧只有十几字节），
            // 1GB 预算因此能覆盖很长的会话；CBR 会把预算烧在填充上，反而更早触顶。
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        return codec
    }

    private fun releaseAll(handle: EncoderHandle?) {
        if (handle == null) return
        runCatching { handle.output.closeMuxer() }.onFailure { Log.w(TAG, "close muxer failed", it) }
        runCatching { handle.codec.stop() }
        runCatching { handle.codec.release() }
    }

    private fun releaseQuietly(codec: MediaCodec? = null) {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
    }

    /** 只有代号还是本轮时才回写，避免旧线程收尾把新那一路打成 FINISHED。 */
    private fun publishState(token: Long, next: RecorderState) {
        synchronized(gate) {
            if (token != sessionToken) return
            state = next
        }
    }

    private fun timestamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    // ---------------------------------------------------------------- 通知与播放入口

    private fun notifySaved(
        context: Context,
        uri: Uri,
        writtenBytes: Long,
        durationMs: Long,
        capped: Boolean
    ) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            ensureChannels(manager, context)
            val open = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, ScreenRecordingPolicy.MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pending = PendingIntent.getActivity(
                context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val minutes = durationMs / 60_000
            val seconds = durationMs % 60_000 / 1000
            val body = context.getString(
                if (capped) R.string.screen_record_capped_text else R.string.screen_record_saved_text,
                context.getString(R.string.screen_record_duration, minutes, seconds),
                formatHumanSize(writtenBytes)
            )
            val notification = NotificationCompat.Builder(
                context, if (capped) CHANNEL_ALERT else CHANNEL_SAVED
            )
                .setSmallIcon(R.drawable.ic_notification_todo)
                .setContentTitle(
                    context.getString(
                        if (capped) R.string.screen_record_capped_title else R.string.screen_record_saved_title
                    )
                )
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(if (capped) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            manager.notify(if (capped) NOTIFY_CAPPED else NOTIFY_SAVED, notification)
            if (capped) {
                // 1GB 是硬停，通知容易被顺手划掉，再补一条 Toast 明确「已经停了」
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        Toast.makeText(context, R.string.screen_record_capped_title, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }.onFailure { Log.w(TAG, "notify-saved-failed", it) }
    }

    private fun ensureChannels(manager: NotificationManager, context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            if (manager.getNotificationChannel(CHANNEL_SAVED) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_SAVED,
                        context.getString(R.string.screen_record_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply { description = context.getString(R.string.screen_record_channel_desc) }
                )
            }
            if (manager.getNotificationChannel(CHANNEL_ALERT) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ALERT,
                        context.getString(R.string.screen_record_channel_name),
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply { description = context.getString(R.string.screen_record_alert_channel_desc) }
                )
            }
        }
    }

    // ---------------------------------------------------------------- 内部类型

    /**
     * 编码器 + 固定画布；除计数器外只由录制工作线程持有。
     *
     * 这里**没有任何显示、Surface 或 ImageReader**：统一链路后录制只是共享帧源的订阅者，
     * 建显示这件事在类型上已经与本对象无关（见 [CaptureFrameHub]）。
     *
     * @param canvas 旋转适配用的复用画布：帧几何与编码几何不一致时，先把等比摆好的像素放这里，
     *   再交给 [RgbaToI420.writeI420]。尺寸相等时它也走同一条路径，逻辑只有一支。
     */
    private class EncoderHandle(
        val codec: MediaCodec,
        val stride: Int,
        val sliceHeight: Int,
        size: ScreenRecordingPolicy.EncoderSize,
        val output: RecordingOutput
    ) {
        val canvas: IntArray = IntArray(size.pixels)

        /** 探针用：喂出去的帧、拿不到输入缓冲的次数、时间戳重复被丢的次数。 */
        @Volatile
        var framesQueued = 0L

        @Volatile
        var encoderStalls = 0L

        @Volatile
        var duplicated = 0L

        /** MediaMuxer 要求样本时间严格递增，这里是最后一次成功入队的 PTS。 */
        @Volatile
        var lastQueuedPtsUs = -1L
    }

    /**
     * 编码器输出 → MediaMuxer 的搬运工。
     *
     * [writtenBytes] 是 1GB 上限的唯一依据：统计的是**真正写进文件的样本字节**（含 csd 与
     * 各帧 payload），不是「时长 × 码率」的估算——后者在静止屏幕上严重高估、剧烈滑动时又低估。
     */
    private class Pump(val muxer: MediaMuxer) {
        private val info = MediaCodec.BufferInfo()
        private var trackIndex = -1
        private var started = false
        private var basePtsUs = -1L

        /** 写进 muxer 的首/末样本 PTS（已归零）——首选路没有本地喂帧时刻，探针只能看这里。 */
        var firstWrittenPtsUs = -1L
            private set
        var lastWrittenPtsUs = -1L
            private set

        var writtenBytes = 0L
            private set
        var framesMuxed = 0
            private set
        var lastSampleAtMs: Long? = null
            private set

        /** 第一个写进文件的样本时刻：探针以它为起点，免得把编码器启动耗时算成断流。 */
        var firstSampleAtMs: Long? = null
            private set
        var capReached = false
            private set

        /** 文件时长：以写进 muxer 的 PTS 为准（已归零），与探针同源。 */
        fun durationMs(): Long = if (firstWrittenPtsUs in 0..lastWrittenPtsUs) {
            (lastWrittenPtsUs - firstWrittenPtsUs) / 1000
        } else 0L

        /** 搬一条样本；返回 true 表示已看到 EOS。 */
        fun drain(codec: MediaCodec, timeoutUs: Int): Boolean {
            // API 34 起 dequeueOutputBuffer 有 int/long 两个重载，显式给 Long 免得歧义
            val index = runCatching { codec.dequeueOutputBuffer(info, timeoutUs.toLong()) }
                .getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
            return when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> false
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // csd-0/csd-1 到齐后才有轨道信息；此后才能 start，之后的样本才写得进去。
                    if (!started) {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        started = true
                    }
                    false
                }
                index >= 0 -> {
                    val flags = info.flags
                    val isEnd = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    try {
                        if (started && info.size > 0) write(codec, index, flags)
                    } finally {
                        runCatching { codec.releaseOutputBuffer(index, false) }
                    }
                    isEnd
                }
                else -> false
            }
        }

        /** 停止后把剩余样本吐干净，最多等 [waitMs] 毫秒；超时也要正常收尾，别把已写的部分丢掉。 */
        fun drainUntil(codec: MediaCodec, waitMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + waitMs
            var sawEos = false
            while (System.currentTimeMillis() < deadline) {
                sawEos = drain(codec, 10_000)
                if (sawEos || capReached) break
            }
            return sawEos
        }

        private fun write(codec: MediaCodec, index: Int, flags: Int) {
            val buffer = codec.getOutputBuffer(index) ?: return
            val isConfig = flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            val rawPtsUs = info.presentationTimeUs
            if (ScreenRecordingPolicy.shouldSetPtsBase(isConfig, basePtsUs)) basePtsUs = rawPtsUs
            val ptsUs = ScreenRecordingPolicy.muxSamplePtsUs(rawPtsUs, basePtsUs, isConfig)
            // MediaMuxer 要求样本时间严格递增：同一帧被重复吐出（PTS 相同）时丢掉，
            // 否则 writeSampleData 抛 IllegalStateException，整段录制前功尽弃。
            // 两条配置帧都是 0，不受这条约束——它们是轨道初始化数据，缺了 SPS/PPS 就解不出画面。
            if (!isConfig && lastWrittenPtsUs >= 0 && ptsUs <= lastWrittenPtsUs) return
            runCatching { muxer.writeSampleData(trackIndex, buffer, info.also { it.presentationTimeUs = ptsUs }) }
                .onFailure { Log.w(TAG, "write-sample-failed config=$isConfig", it) }
                .onSuccess {
                    writtenBytes += ScreenRecordingPolicy.sampleBytes(info.size)
                    capReached = ScreenRecordingPolicy.isSizeCapReached(writtenBytes)
                    if (isConfig) return@onSuccess
                    lastWrittenPtsUs = ptsUs
                    if (firstWrittenPtsUs < 0L) {
                        firstWrittenPtsUs = ptsUs
                        firstSampleAtMs = System.currentTimeMillis()
                    }
                    framesMuxed += 1
                    lastSampleAtMs = System.currentTimeMillis()
                }
        }
    }

    /** 落好的录制文件。 */
    class SavedRecording internal constructor(val uri: Uri, val name: String)

    /**
     * 录制文件的出口。
     *
     * API 29+ 用 MediaStore 直接落 `Movies/灵记/`：不需要任何存储权限，用户在系统相册/文件管理器
     * 里就能看到，删除权也在用户手上。29 以下没有作用域存储，写公开目录要 WRITE_EXTERNAL_STORAGE
     * （本应用没申请），因此退到应用外部目录并用 FileProvider 暴露给播放器。
     *
     * 写入期间 MediaStore 行保持 `IS_PENDING`：进程被杀时不会在媒体库留下一条点开是空文件的记录。
     */
    private class RecordingOutput private constructor(
        private val pendingUri: Uri?,
        private val file: File?,
        private val descriptor: ParcelFileDescriptor?,
        val muxer: MediaMuxer,
        val name: String
    ) {
        val logPath: String get() = pendingUri?.toString() ?: file?.absolutePath ?: "-"

        /** 写完 moov、让文件对外可见；返回 null 表示这次没保住文件。 */
        fun finish(
            context: Context,
            writtenBytes: Long,
            durationMs: Long,
            size: ScreenRecordingPolicy.EncoderSize
        ): SavedRecording? = runCatching {
            runCatching { muxer.stop() }.onFailure { Log.w(TAG, "muxer-stop-failed", it) }
            closeHandles()
            val uri = resolveUri(context) ?: return@runCatching null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && writtenBytes > 0L) {
                runCatching {
                    context.contentResolver.update(
                        uri,
                        ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                            put(MediaStore.Video.VideoColumns.DURATION, durationMs)
                            put(MediaStore.Video.VideoColumns.WIDTH, size.width)
                            put(MediaStore.Video.VideoColumns.HEIGHT, size.height)
                            put(MediaStore.Video.VideoColumns.SIZE, writtenBytes)
                        },
                        null, null
                    )
                }.onFailure { Log.w(TAG, "mediastore-update-failed", it) }
            }
            SavedRecording(uri, name)
        }.onFailure { Log.w(TAG, "finish-failed", it) }.getOrNull()

        /** 录废了（起不来编码器、一个字节都没写）：删掉占位行/文件，别在相册里留空记录。 */
        fun discard(context: Context) {
            closeHandles()
            runCatching {
                val uri = pendingUri
                if (uri != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching {
                            context.contentResolver.update(
                                uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null
                            )
                        }
                    }
                    runCatching { context.contentResolver.delete(uri, null, null) }
                } else {
                    runCatching { file?.delete() }
                }
            }.onFailure { Log.w(TAG, "discard-failed", it) }
        }

        /** MediaMuxer 只 release 一次：release 之后再 stop 会抛「Released muxer」。 */
        fun closeMuxer() {
            if (muxerClosed) return
            muxerClosed = true
            runCatching { muxer.release() }
        }

        private var muxerClosed = false

        private fun closeHandles() {
            closeMuxer()
            runCatching { descriptor?.close() }
        }

        private fun resolveUri(context: Context): Uri? {
            pendingUri?.let { return it }
            // 局部变量才能带进 runCatching 的 lambda（成员属性在闭包里不做智能转换）
            val target = file ?: return null
            if (!target.exists()) return null
            return runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
            }.onFailure { Log.w(TAG, "fileprovider-failed", it) }.getOrNull()
        }

        companion object {

            fun open(context: Context, name: String): RecordingOutput? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) openMediaStore(context, name) else openAppDir(context, name)

            private fun openMediaStore(context: Context, name: String): RecordingOutput? {
                val values = ContentValues().apply {
                    put(MediaStore.Video.VideoColumns.DISPLAY_NAME, name)
                    put(MediaStore.Video.VideoColumns.MIME_TYPE, ScreenRecordingPolicy.MIME_TYPE)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, ScreenRecordingPolicy.MOVIES_RELATIVE_PATH)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = runCatching {
                    context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                }.onFailure { Log.w(TAG, "mediastore-insert-failed", it) }.getOrNull() ?: return null
                val descriptor = runCatching {
                    context.contentResolver.openFileDescriptor(uri, "rw")
                }.onFailure { Log.w(TAG, "open-file-descriptor-failed", it) }.getOrNull()
                if (descriptor == null) {
                    runCatching { context.contentResolver.delete(uri, null, null) }
                    return null
                }
                return runCatching {
                    RecordingOutput(
                        uri, null, descriptor,
                        MediaMuxer(descriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4),
                        name
                    )
                }.onFailure {
                    Log.w(TAG, "muxer-open-failed", it)
                    runCatching { descriptor.close() }
                    runCatching { context.contentResolver.delete(uri, null, null) }
                }.getOrNull()
            }

            private fun openAppDir(context: Context, name: String): RecordingOutput? {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(context.filesDir, "movies")
                val target = File(dir, name)
                return runCatching {
                    dir.mkdirs()
                    RecordingOutput(
                        null, target, null,
                        MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4),
                        name
                    )
                }.onFailure { Log.w(TAG, "muxer-open-file-failed", it) }.getOrNull()
            }
        }
    }
}
