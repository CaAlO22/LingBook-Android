package com.lingji.app.data.phone

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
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
 * 「设备操作录制」的执行层：一路「同一个投影 → 第二条虚拟屏 → 编码器 → mp4」的连续录制。
 *
 * 下面几条是刻意的，改动前请先读完理由：
 *
 * 1) **只跟采集会话同生死，不跟工作流。** 采集会话建立成功就起录，会话释放（通知栏停止 /
 *    系统回收 onStop / 接管 / 建立失败）就收尾。工作流既不控制启停、也不参与关联，
 *    助理在工作流之外的操作同样会被录下来——这是需求而不是疏漏。
 * 2) **与截图路径完全解耦，不碰 captureLock。** 录制自建第二条 VirtualDisplay、自己一套
 *    编码器与 muxer；截图那边换 ImageReader、重绑 Surface、涨显示代次都影响不到它，
 *    反过来录制的任何失败也不会连累采集——本对象所有出口都是 runCatching + 日志，
 *    一路录失败最多就是没有文件，采集会话照旧可用。
 * 3) **单文件不切段。** MediaMuxer 的轨道参数建轨后不能中途改，所以「换 surface」等于切段，
 *    而规格明确禁止切段。因此真实尺寸/旋转变化只走 [VirtualDisplay.resize]
 *    （不动 Surface、不动编码器配置），确实必须换 surface 的情形一律先回报再定。
 * 4) **进程级状态放在本对象。** [ScreenCaptureService] 的会话状态本来就是 companion 里的静态位
 *    （服务实例被换掉时旧引用还得能释放），录制与它同构：重资源由工作线程独占，
 *    跨线程只有「要不要停」这一个标志。
 *
 * ⚠️ **模拟器上能验到什么、验不到什么**（MuMu Player 12 / Android 12）：
 * 可验——第二条虚拟屏持续喂帧、样本累计写入、EOS 与 moov 收尾、MediaStore 落盘与播放入口、
 * 开关默认关时零资源占用、显示扰动后探针仍连续。
 * **不可验——画面与码流内容**：MuMu 的 gralloc 拒绝编码器 input surface（首选路在模拟器上
 * 必然退化成降级路），而 byte-buffer 输入路在 MuMu 上应用写进去的字节根本到不了编码器
 * （spike 已定位，换 OMX.google.h264.encoder 结果逐字节相同）。所以画面正确性只有纯 JVM
 * 单测与离线 ffmpeg 核对支撑，真机验证另行安排。
 */
internal object ScreenRecorder {

    private const val TAG = "ScreenRecorder"
    private const val CHANNEL_SAVED = "screen_record"
    private const val CHANNEL_ALERT = "screen_record_alert"
    private const val NOTIFY_SAVED = 0x0CB
    private const val NOTIFY_CAPPED = 0x0CC
    private const val PUMP_POLL_TIMEOUT_US = 20_000
    private const val MB = 1024L * 1024L

    private val gate = Any()

    @Volatile
    private var state: RecorderState = RecorderState.IDLE

    /** 工作线程每轮检查的停止标志；[stopForSession] 只置位，不等线程收尾。 */
    @Volatile
    private var stopRequested = false

    @Volatile
    private var stopReason = ""

    /**
     * 会话代号：每次起录自增。工作线程只允许在代号仍是自己那一轮时回写 [state] 与
     * [activeHandle]——「停止后立刻重新授权」时旧线程正在收尾，晚一步回写就会把新那一路
     * 打成 FINISHED，对外表现成「明明在录却被当成没录」。
     */
    @Volatile
    private var sessionToken = 0L

    /** 已写进 muxer 的样本字节与帧数：按探针节奏回写，供对外展示与日志使用。 */
    @Volatile
    private var writtenBytes = 0L

    @Volatile
    private var framesMuxed = 0

    /** 当前那一路的重资源：只为 [onDisplaySpaceChanged] 的 resize 而暴露，其余仍由工作线程独占。 */
    @Volatile
    private var activeHandle: EncoderHandle? = null

    /**
     * 对外可见的录制状态（不含总开关：开关要带 Context 读 prefs，
     * 由 [startForSession] 自己取，这里只反映录制器自身）。
     */
    fun snapshot(): ScreenRecordingPolicy.RecorderSnapshot = ScreenRecordingPolicy.RecorderSnapshot(
        state = state, writtenBytes = writtenBytes, framesMuxed = framesMuxed
    )

    /** 采集会话建立成功后调用。总开关关着时**连虚拟屏都不建**，不占编码器、不产生文件。 */
    fun startForSession(context: Context, projection: MediaProjection, space: InputDisplaySpace) {
        if (!ScreenRecordSettings.isEnabled(context)) {
            Log.i(TAG, "start-skipped reason=master-off")
            return
        }
        val token = synchronized(gate) {
            if (!ScreenRecordingPolicy.shouldStartRecording(
                    ScreenRecordingPolicy.RecorderSnapshot(masterEnabled = true, state = state)
                )
            ) {
                Log.i(TAG, "start-skipped reason=busy state=$state")
                return
            }
            sessionToken += 1
            stopRequested = false
            stopReason = ""
            writtenBytes = 0L
            framesMuxed = 0
            state = RecorderState.STARTING
            sessionToken
        }
        val app = context.applicationContext
        Thread { runSession(app, projection, space, token) }.apply {
            name = "lingji-screen-record"
            isDaemon = true
            start()
        }
        Log.i(TAG, "start-requested screen=${space.width}x${space.height}@${space.densityDpi}dpi token=$token")
    }

    /**
     * 采集会话释放时调用（releaseSessionLocked / 系统回收 / 服务销毁 / 总开关关闭）。
     *
     * **绝不阻塞**：调用方可能正握着 captureLock，或在 MediaProjection 回调里。等 EOS 收尾要
     * 几秒，同步等待会把截图一起堵死，所以这里只置停止标志，文件由工作线程异步收尾。
     * 重复调用无副作用。
     */
    fun stopForSession(reason: String) {
        synchronized(gate) {
            if (!ScreenRecordingPolicy.shouldStopRecording(state)) return
            stopRequested = true
            stopReason = reason
            state = RecorderState.STOPPING
        }
        Log.i(TAG, "stop-requested reason=$reason frames=$framesMuxed writtenMb=${writtenBytes / MB}")
    }

    /**
     * 设置页拨动总开关：关掉立刻收尾当前这一段；打开且已有可用采集会话时立即起录。
     *
     * 开关与会话是两个独立维度——用户可能先授权再打开关，也可能先打开关再授权，
     * 两个方向都要接得上，否则会出现「开了开关却整场没录」。
     */
    fun applyMasterSwitch(context: Context, enabled: Boolean) {
        ScreenRecordSettings.setEnabled(context, enabled)
        if (!enabled) {
            stopForSession("switch-off")
            return
        }
        val source = ScreenCaptureService.recordingSource()
        if (source == null) {
            // 关着又拨开、但当下没在共享：不报错也不空转，等 onStartCommand 那条路起录
            Log.i(TAG, "master-switch=on but no live capture session")
        } else {
            startForSession(context, source.first, source.second)
        }
    }

    /**
     * 真实显示尺寸/旋转变化后调整录制虚拟屏。
     *
     * 只 `resize`：换 Surface 会让编码器必须重建，那等于切段（规格禁止），dpi 变化则完全
     * 不用动（不改变帧的像素排布，动它只多冒一次断流风险）。resize 期间 Surface 与编码器
     * 配置不变，文件继续连着写。
     */
    fun onDisplaySpaceChanged(space: InputDisplaySpace) {
        val handle = activeHandle ?: return
        if (!ScreenRecordingPolicy.needsRecorderResize(
                handle.sourceWidth, handle.sourceHeight, handle.rotation,
                space.width, space.height, space.rotation
            )
        ) return
        val size = ScreenRecordingPolicy.encoderSize(space.width, space.height)
        runCatching { handle.display.resize(size.width, size.height, space.densityDpi) }
            .onSuccess {
                handle.updateSpace(space.width, space.height, space.rotation)
                Log.i(TAG, "record-display resized to=${size.width}x${size.height} rotation=${space.rotation}")
            }
            .onFailure { Log.w(TAG, "record-display resize failed", it) }
    }

    // ---------------------------------------------------------------- 工作线程

    /** 工作线程主体：建资源 → 搬样本 → 收尾落盘。任何一步失败都只是这一路录制没成，不影响采集。 */
    private fun runSession(app: Context, projection: MediaProjection, space: InputDisplaySpace, token: Long) {
        val size = ScreenRecordingPolicy.encoderSize(space.width, space.height)
        val startedAtMs = System.currentTimeMillis()
        var output: RecordingOutput? = null
        var handle: EncoderHandle? = null
        var capped = false
        var pump: Pump? = null
        var callbackThread: HandlerThread? = null
        // 只喂 EOS 用的最后一个原始 PTS；对账用的写盘时间戳在 Pump 里
        var lastPtsUs = -1L
        try {
            output = RecordingOutput.open(app, ScreenRecordingPolicy.displayName(timestamp()))
            if (output == null) {
                Log.w(TAG, "record-start-failed stage=output target=Movies/灵记")
                return
            }
            // 虚拟屏回调必须有 Looper 可派发：工作线程本身是死循环，不能自带 Looper，
            // 所以另起一条 callback 线程专门收 onPaused/onResumed/onStopped。
            callbackThread = HandlerThread("lingji-screen-record-cb").also { it.start() }
            handle = openEncoder(projection, space, size, output, Handler(callbackThread.looper))
            if (handle == null) {
                output.discard(app)
                Log.w(TAG, "record-start-failed stage=encoder size=${size.width}x${size.height}")
                return
            }
            activeHandle = handle.takeIf { token == sessionToken }
            pump = Pump(output.muxer)
            publishState(token, RecorderState.RUNNING)
            Log.i(
                TAG, "recording size=${size.width}x${size.height} fps=${ScreenRecordingPolicy.FRAME_RATE} " +
                    "bitrate=${ScreenRecordingPolicy.BITRATE_BPS} " +
                    "path=" + (if (handle.surfaceInput) "input-surface" else "byte-buffer(模拟器不可验)") +
                    " target=${output.logPath}"
            )

            val codec = handle.codec
            val frameSize = ScreenRecordingPolicy.i420FrameSize(handle.stride, handle.sliceHeight).toInt()
            val frame = if (frameSize > 0) ByteArray(frameSize) else ByteArray(0)
            val pixels = IntArray(size.width * size.height)
            var lastProbeAtMs = startedAtMs

            while (!stopRequested) {
                if (!handle.surfaceInput) {
                    val pts = feedOneFrame(handle, size, codec, frame, pixels)
                    if (pts != null) lastPtsUs = pts
                }
                if (pump.drain(codec, PUMP_POLL_TIMEOUT_US)) break
                if (pump.capReached) {
                    capped = true
                    break
                }
                val now = System.currentTimeMillis()
                if (now - lastProbeAtMs >= ScreenRecordingPolicy.PROBE_INTERVAL_MS) {
                    lastProbeAtMs = now
                    writtenBytes = pump.writtenBytes
                    framesMuxed = pump.framesMuxed
                    Log.i(TAG, probeText(startedAtMs, now, pump))
                }
            }

            // 收尾：请求 EOS，把编码器队列里剩下的帧全部搬进文件——moov 只在 stop() 时写。
            if (handle.surfaceInput) {
                runCatching { codec.signalEndOfInputStream() }.onFailure { Log.w(TAG, "signal-eos-failed", it) }
            } else {
                queueEos(codec, lastPtsUs)
            }
            val sawEos = pump.drainUntil(codec, ScreenRecordingPolicy.EOS_WAIT_MS)
            if (!sawEos) Log.w(TAG, "eos-timeout waitMs=${ScreenRecordingPolicy.EOS_WAIT_MS} frames=${pump.framesMuxed}")

            val durationMs = pump.durationMs()
            val saved = output.finish(app, pump.writtenBytes, durationMs, size)
            Log.i(
                TAG, "finalized reason=" + (if (capped) "size-cap" else stopReason.ifEmpty { "requested" }) +
                    " frames=${pump.framesMuxed} writtenMb=${pump.writtenBytes / MB} " +
                    "durationMs=$durationMs eos=$sawEos saved=${saved?.uri}"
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
            // 虚拟屏已释放，回调线程没有别的活了；quitSafely 让已排队的回调先跑完。
            runCatching { callbackThread?.quitSafely() }
            publishState(token, RecorderState.FINISHED)
        }
    }

    /**
     * 「镜像还在不在喂帧」探针。
     *
     * PTS 取自**写进文件的样本**而不是本地喂帧时刻：首选路（input surface）的帧由编码器自己
     * 产生，我们手上根本没有逐帧时间戳。起点用第一个样本的时刻，否则编码器启动那一秒会被
     * 算成「PTS 落后于真实时间」，每轮都误报断流。
     */
    private fun probeText(startSessionMs: Long, nowMs: Long, pump: Pump): String {
        val baselineMs = pump.firstSampleAtMs ?: nowMs
        return ScreenRecordingPolicy.buildProbe(
            firstPtsUs = pump.firstWrittenPtsUs,
            lastPtsUs = pump.lastWrittenPtsUs,
            startedAtMs = baselineMs,
            nowMs = nowMs,
            lastSampleAtMs = pump.lastSampleAtMs,
            framesMuxed = pump.framesMuxed,
            writtenBytes = pump.writtenBytes
        ).logText() + if (pump.firstSampleAtMs == null) " no-sample-yet startMs=${nowMs - startSessionMs}" else ""
    }

    /**
     * 降级路（byte-buffer）喂一帧：取镜像最新帧 → RGBA 转 I420 → 送进编码器。
     *
     * 屏幕静止时虚拟屏不产生新帧，这里直接返回 null 而不补假帧——重复帧只会白撑体积。
     * 返回值是这帧的 PTS（微秒，系统单调时钟），供探针算跨度。
     */
    private fun feedOneFrame(
        handle: EncoderHandle,
        size: ScreenRecordingPolicy.EncoderSize,
        codec: MediaCodec,
        frame: ByteArray,
        pixels: IntArray
    ): Long? {
        val reader = handle.reader ?: return null
        if (frame.isEmpty()) return null
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return null
        return try {
            val index = runCatching { codec.dequeueInputBuffer(0) }.getOrDefault(-1)
            if (index < 0) return null
            val input = codec.getInputBuffer(index) ?: return null
            val plane = image.planes[0]
            RgbaToI420.convert(
                plane.buffer, size.width, size.height, plane.rowStride, plane.pixelStride,
                handle.stride, handle.sliceHeight, pixels, frame
            )
            input.clear()
            input.put(frame)
            val ptsUs = image.timestamp / 1000
            codec.queueInputBuffer(index, 0, frame.size, ptsUs, 0)
            ptsUs
        } catch (t: Throwable) {
            Log.w(TAG, "feed-frame-failed", t)
            null
        } finally {
            runCatching { image.close() }
        }
    }

    /** 降级路的 EOS：空样本 + BUFFER_FLAG_END_OF_STREAM。 */
    private fun queueEos(codec: MediaCodec, ptsUs: Long): Long {
        val index = runCatching { codec.dequeueInputBuffer(10_000) }.getOrDefault(-1)
        if (index >= 0) {
            runCatching { codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
                .onFailure { Log.w(TAG, "queue-eos-failed", it) }
        }
        return ptsUs
    }

    /**
     * 起编码器并接上第二条虚拟屏：先试首选路，失败才退降级路，两条都不通就放弃录制（不再重试）。
     */
    private fun openEncoder(
        projection: MediaProjection,
        space: InputDisplaySpace,
        size: ScreenRecordingPolicy.EncoderSize,
        output: RecordingOutput,
        callbackHandler: Handler
    ): EncoderHandle? =
        openSurfaceEncoder(projection, space, size, output, callbackHandler)
            ?: openBufferEncoder(projection, space, size, output, callbackHandler)

    /**
     * 首选路：编码器自己的 input surface 直接挂到虚拟屏（零拷贝，`screenrecord` 同源做法）。
     *
     * 模拟器上这条必挂——gralloc 拒绝为 codec 输入缓冲分配（`Failed to allocate … : 3`），
     * 表现为 [MediaCodec.createInputSurface] 抛 IllegalStateException；真机上是正常路径。
     */
    private fun openSurfaceEncoder(
        projection: MediaProjection,
        space: InputDisplaySpace,
        size: ScreenRecordingPolicy.EncoderSize,
        output: RecordingOutput,
        callbackHandler: Handler
    ): EncoderHandle? {
        var codec: MediaCodec? = null
        var surface: Surface? = null
        return try {
            codec = newCodec(size, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            surface = codec.createInputSurface()
            val display = createDisplay(projection, size, space.densityDpi, surface, callbackHandler)
            if (display == null) {
                releaseQuietly(surface = surface, codec = codec)
                null
            } else {
                EncoderHandle(codec, display, surface, null, size.width, size.height, space, output)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "surface-input-unavailable cause=${t.javaClass.simpleName}:${t.message}")
            releaseQuietly(surface = surface, codec = codec)
            null
        }
    }

    /** 降级路：虚拟屏挂 ImageReader，逐帧自己转 I420 喂 byte-buffer。模拟器上画面不可信。 */
    private fun openBufferEncoder(
        projection: MediaProjection,
        space: InputDisplaySpace,
        size: ScreenRecordingPolicy.EncoderSize,
        output: RecordingOutput,
        callbackHandler: Handler
    ): EncoderHandle? {
        var codec: MediaCodec? = null
        var reader: ImageReader? = null
        return try {
            codec = newCodec(size, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)
            reader = ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 4)
            val display = createDisplay(projection, size, space.densityDpi, reader.surface, callbackHandler)
            if (display == null) {
                runCatching { reader.close() }
                releaseQuietly(codec = codec)
                null
            } else {
                val format = runCatching { codec.inputFormat }.getOrNull()
                val stride = format?.let {
                    if (it.containsKey(MediaFormat.KEY_STRIDE)) it.getInteger(MediaFormat.KEY_STRIDE) else null
                }?.takeIf { it >= size.width } ?: size.width
                val sliceHeight = format?.let {
                    if (it.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) it.getInteger(MediaFormat.KEY_SLICE_HEIGHT) else null
                }?.takeIf { it >= size.height } ?: size.height
                Log.w(
                    TAG, "degraded-path=byte-buffer（模拟器不可验：MuMu 上应用写入的字节到不了编码器）" +
                        " stride=$stride sliceHeight=$sliceHeight"
                )
                EncoderHandle(codec, display, null, reader, stride, sliceHeight, space, output)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "byte-buffer-unavailable cause=${t.javaClass.simpleName}:${t.message}")
            runCatching { reader?.close() }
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

    /**
     * 录制专用的第二条虚拟屏：与截图那条互不影响，AUTO_MIRROR 保证内容就是当前屏幕。
     *
     * [callbackHandler] 不能省：`createVirtualDisplay` 一旦收到非空 callback，就会用
     * `Handler.myThread()` 兜底，而工作线程是纯死循环、没有 Looper——框架当场
     * `NullPointerException（Looper.mQueue 为 null）`，整条录制起不来（模拟器实测）。
     * 截图那条之所以能传 null，是因为它压根不注册 callback。
     */
    private fun createDisplay(
        projection: MediaProjection,
        size: ScreenRecordingPolicy.EncoderSize,
        densityDpi: Int,
        surface: Surface,
        callbackHandler: Handler
    ): VirtualDisplay? = try {
        projection.createVirtualDisplay(
            "lingji-screen-record",
            size.width, size.height, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            object : VirtualDisplay.Callback() {
                override fun onPaused() { Log.i(TAG, "record-display onPaused") }
                override fun onResumed() { Log.i(TAG, "record-display onResumed") }
                override fun onStopped() { Log.w(TAG, "record-display onStopped") }
            },
            callbackHandler
        ) ?: run {
            Log.w(TAG, "createVirtualDisplay(record) returned null")
            null
        }
    } catch (t: Throwable) {
        Log.w(TAG, "createVirtualDisplay(record) failed", t)
        null
    }

    private fun releaseAll(handle: EncoderHandle?) {
        if (handle == null) return
        runCatching { handle.display.release() }.onFailure { Log.w(TAG, "release record display failed", it) }
        runCatching { handle.output.closeMuxer() }.onFailure { Log.w(TAG, "close muxer failed", it) }
        runCatching { handle.codec.stop() }
        runCatching { handle.codec.release() }
        releaseQuietly(surface = handle.inputSurface)
        runCatching { handle.reader?.close() }
    }

    private fun releaseQuietly(surface: Surface? = null, codec: MediaCodec? = null) {
        runCatching { surface?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
    }

    /** 只有代号还是本轮时才回写，避免旧线程收尾把新那一路打成 FINISHED。 */
    private fun publishState(token: Long, next: RecorderState) {
        synchronized(gate) {
            if (token != sessionToken) return
            state = next
            if (next == RecorderState.FINISHED) activeHandle = null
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

    /** 编码器 + 虚拟屏 + 帧来源；除 resize 外只由工作线程持有。 */
    private class EncoderHandle(
        val codec: MediaCodec,
        val display: VirtualDisplay,
        val inputSurface: Surface?,
        val reader: ImageReader?,
        val stride: Int,
        val sliceHeight: Int,
        space: InputDisplaySpace,
        val output: RecordingOutput
    ) {
        /** true = 首选路（零拷贝 input surface）；false = 降级路（自己转 I420）。 */
        val surfaceInput: Boolean get() = inputSurface != null

        @Volatile
        var sourceWidth = space.width
            private set

        @Volatile
        var sourceHeight = space.height
            private set

        @Volatile
        var rotation = space.rotation
            private set

        fun updateSpace(width: Int, height: Int, rotation: Int) {
            sourceWidth = width
            sourceHeight = height
            this.rotation = rotation
        }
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
