package com.lingji.app.data.phone

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 「设备操作录制」的决策层：只做算术与状态判断，**不碰任何 Android API**。
 *
 * 与 [ScreenCaptureSessionPolicy] 同构——把「该不该录、录到什么时候、镜像还在不在送帧」
 * 这些容易写错又很难在现场复现的判断抽出来，才能在纯 JVM 单测里把边界一次覆盖掉：
 * 1GB 上限的判定、断流告警、编码尺寸取偶、文件名生成，靠真机一遍遍试代价太高，
 * 而编码器与 MediaMuxer 本身在模拟器上又验不了画面（见 [ScreenRecorder] 的说明），
 * 所以能算对的部分一律先在这里算对。
 *
 * 规格里几条硬约束都落在这一层，改之前先看清后果：
 * - **单文件不切段**：[isSizeCapReached] 命中就停止整段录制，绝不滚动新建文件；
 *   切段会让用户拿到一串需要自己拼的碎片，也已经明确否决。
 * - **上限按 muxer 实际写入字节判定**：累加的是 [sampleBytes]（每帧 `BufferInfo.size`），
 *   不是「时长 × 码率」的估算——后者在静止屏幕上会严重高估（P 帧只有十几字节），
 *   在剧烈滑动时又低估，用它当上限等于把 1GB 变成随机值。
 * - **默认关**：[shouldStartRecording] 第一眼看总开关，关掉时连帧源都不订阅，
 *   不占编码器也不产生任何文件。
 */
object ScreenRecordingPolicy {

    /** 单文件体积上限：1 GiB。到达即自动停止并提示用户（不做时长上限、不分段）。 */
    const val MAX_OUTPUT_BYTES = 1_073_741_824L

    /** 编码分辨率短边上限：**同时**是统一帧源的短边上限——截图本来也压到这一档，一路帧喂两家。 */
    const val MAX_ENCODE_SHORT_EDGE = 720

    /** 帧率与码率：屏幕内容大多是静止的，15fps + VBR 足够流畅，且把体积留给真正变化的时刻。 */
    const val FRAME_RATE = 15
    const val BITRATE_BPS = 8_000_000
    const val I_FRAME_INTERVAL_SECONDS = 2.0f

    /** 探针日志节奏：每 5 秒一行，既能在现场判断「镜像还在不在喂帧」，又不至于刷屏。 */
    const val PROBE_INTERVAL_MS = 5_000L

    /**
     * 停止后等编码器把队列里的帧吐完（等到 EOS）的上限。
     *
     * 超时就用手上已有的样本收尾：MediaMuxer 只有 stop() 才写 moov，
     * 早一步 stop 至少保住前面那段，比一直等下去最后整段丢干净要好。
     */
    const val EOS_WAIT_MS = 4_000L

    /** 连续这么久没有新样本，判定镜像断流（截图路径的「静止屏幕没有新帧」在这里同样成立，所以只告警不停录）。 */
    const val STALL_WARN_MS = 10_000L

    /** 落盘位置：`Movies/灵记/`，API 29+ 走 MediaStore 无需额外存储权限。 */
    const val MOVIES_RELATIVE_PATH = "Movies/灵记/"
    const val FILE_PREFIX = "lingji_screen_"
    const val FILE_SUFFIX = ".mp4"
    const val MIME_TYPE = "video/avc"

    /** 录制器进程级状态。[RecorderState.STARTING] 与 [RUNNING] 都算「已经有一路在录」。 */
    enum class RecorderState {
        /** 从没起过，或已经收尾完毕。 */
        IDLE,

        /** 线程已起、编码器还在建：此时再调一次开始必须被忽略，否则会起两路抢同一个投影。 */
        STARTING,

        /** 编码器与虚拟屏都建好了，正在出样本。 */
        RUNNING,

        /** 已请求停止、正在等 EOS 收尾；允许新的会话起录（接管场景），旧线程只收尾自己的资源。 */
        STOPPING,

        /** 文件已收尾（或被丢弃）。 */
        FINISHED
    }

    /** 一次录制的可观测事实，由 [ScreenRecorder] 填报。 */
    data class RecorderSnapshot(
        val masterEnabled: Boolean = false,
        val state: RecorderState = RecorderState.IDLE,
        val writtenBytes: Long = 0L,
        val framesMuxed: Int = 0
    )

    /**
     * 该不该为这次新建的采集会话起一路录制。
     *
     * 只在 IDLE / FINISHED / STOPPING 时放行：STOPPING 也放行是刻意的——通知栏「停止」之后
     * 立刻又授权一次（接管路径）时，旧那路还在等 EOS，新的会话必须能接着录，
     * 否则会出现「授权明明成功了却没有录」的空档；两路各自持有自己的编码器与文件，
     * 旧的一路只负责把自己那段收尾，退订之后才不会把帧同时投给两边。
     */
    fun shouldStartRecording(snapshot: RecorderSnapshot): Boolean =
        snapshot.masterEnabled &&
            when (snapshot.state) {
                RecorderState.IDLE, RecorderState.FINISHED, RecorderState.STOPPING -> true
                RecorderState.STARTING, RecorderState.RUNNING -> false
            }

    /** 该不该停：只有真的在起或在录才需要收尾，重复调 stop 必须是无副作用的。 */
    fun shouldStopRecording(state: RecorderState): Boolean =
        state == RecorderState.STARTING || state == RecorderState.RUNNING

    /**
     * 一个样本计入上限的实际字节数。
     *
     * `MediaCodec.BufferInfo.size` 理论上非负，但降级路里它来自我们自己填的长度；
     * 负数或 0 一律按 0 计，免得一个异常值把已写体积算歪、把 1GB 判定提前触发。
     */
    fun sampleBytes(size: Int): Long = if (size > 0) size.toLong() else 0L

    /** 是否已到达 1GB 上限（按 muxer 实际写入的样本字节累计，不看时长）。 */
    fun isSizeCapReached(writtenBytes: Long): Boolean = writtenBytes >= MAX_OUTPUT_BYTES

    /** 距离上限还剩多少字节；已到上限返回 0，不给负数。 */
    fun remainingBytes(writtenBytes: Long): Long = (MAX_OUTPUT_BYTES - writtenBytes).coerceAtLeast(0L)

    /**
     * 编码尺寸：短边压到 [MAX_ENCODE_SHORT_EDGE] 以内，并且**长宽都取偶**。
     *
     * 取偶有两个理由：H.264 的 4:2:0 色度按 2x2 采样，奇数边长会让部分编码器直接 configure 失败；
     * 降级路要自己按 stride 摆 YUV，奇数宽高还会把最后一行列算歪。
     */
    fun encoderSize(width: Int, height: Int, maxShortEdge: Int = MAX_ENCODE_SHORT_EDGE): EncoderSize {
        val shortEdge = min(width, height)
        val scale = if (maxShortEdge in 1 until shortEdge) maxShortEdge.toFloat() / shortEdge else 1f
        val w = evenAtLeast((width * scale).toLong().toInt(), 2)
        val h = evenAtLeast((height * scale).toLong().toInt(), 2)
        return EncoderSize(w, h)
    }

    private fun evenAtLeast(value: Int, floor: Int): Int {
        val safe = if (value < floor) floor else value
        return if (safe % 2 == 0) safe else safe - 1
    }

    /** 编码器输入帧的字节数：I420 = stride × sliceHeight × 3 / 2。 */
    fun i420FrameSize(stride: Int, sliceHeight: Int): Long =
        if (stride <= 0 || sliceHeight <= 0) 0L else stride.toLong() * sliceHeight.toLong() * 3L / 2L

    /**
     * 录制是否要跟着截图那次 Surface 重建走。
     *
     * **统一链路之后这个问题已经不存在**：录制不再有自己那条虚拟屏（同一投影上的第二条显示会让
     * 系统判定授权被复用并停掉整个投影，见 [CaptureFrameHub] 的类注释），它只是共享帧源的
     * 一个订阅者。共享帧源换绑时，录制照旧从下一帧继续写同一个文件——
     * 换的是帧的来路，不是编码几何，因此仍然不构成切段。
     */
    fun followsSharedFrameSource(): Boolean = true

    /** 帧被等比放进固定编码画布的位置（居中，四周留边）。 */
    data class FitRect(val x: Int, val y: Int, val width: Int, val height: Int)

    /** 这一帧需不需要重采样摆进编码画布（典型只有旋转之后才会）。 */
    fun needsFit(codecWidth: Int, codecHeight: Int, frameWidth: Int, frameHeight: Int): Boolean =
        codecWidth != frameWidth || codecHeight != frameHeight

    /**
     * 共享帧源的帧几何与编码器几何不一致时（旋转把宽高对调了），把这帧等比放进固定画布。
     *
     * 为什么在这里软件算而不再给录制单独 resize 一条虚拟屏：MediaMuxer 的轨道参数建轨后不能改，
     * 编码几何必须钉死在起录那一刻；而统一后的显示属于采集会话，它要跟随真实屏幕尺寸变，
     * 否则截图画面会带黑边、点击换算就偏。两边都不能让步，于是由录制这一侧适配——
     * 结果与以前「SF 把内容塞进固定尺寸 Surface」看到的画面一致（黑边 + 等比内容），
     * 文件仍然连续，不构成切段。
     */
    fun fitForFrameSize(
        codecWidth: Int,
        codecHeight: Int,
        frameWidth: Int,
        frameHeight: Int
    ): FitRect {
        if (codecWidth <= 0 || codecHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) {
            return FitRect(0, 0, maxOf(codecWidth, 0), maxOf(codecHeight, 0))
        }
        if (codecWidth == frameWidth && codecHeight == frameHeight) {
            return FitRect(0, 0, codecWidth, codecHeight)
        }
        val scale = minOf(
            codecWidth.toFloat() / frameWidth.toFloat(),
            codecHeight.toFloat() / frameHeight.toFloat()
        )
        val w = (frameWidth * scale).roundToInt().coerceIn(1, codecWidth)
        val h = (frameHeight * scale).roundToInt().coerceIn(1, codecHeight)
        return FitRect((codecWidth - w) / 2, (codecHeight - h) / 2, w, h)
    }

    /** 带时间戳的文件名；[timestamp] 由调用方按设备本地时间格式化。 */
    fun displayName(timestamp: String): String {
        // 保留下划线：时间戳格式本身是 yyyyMMdd_HHmmss，剔掉会把日期和时间黏成一坨。
        // 其余非字母数字（`/`、`\`、`:`、空格、标点）一律剔除，避免拼出非法或越界的路径。
        val stamp = timestamp.filter { it.isLetterOrDigit() || it == '_' }
        return if (stamp.isEmpty()) FILE_PREFIX + "record" + FILE_SUFFIX else FILE_PREFIX + stamp + FILE_SUFFIX
    }

    /**
     * 「镜像还在不在喂帧」探针。
     *
     * 判定依据是 PTS：VirtualDisplay 的帧时间戳来自系统单调时钟，样本间隔与真实时间间隔
     * 应当一致。两者之差 [FeedProbe.driftMs] 明显拉大，就说明中间有一段时间系统根本没排新帧
     * （熄屏、投影被回收、镜像通路断了）——这比「文件在长」更可靠：
     * 编码器收到重复帧时也会吐出体积很小、PTS 却不前进的样本。
     */
    fun buildProbe(
        firstPtsUs: Long,
        lastPtsUs: Long,
        startedAtMs: Long,
        nowMs: Long,
        lastSampleAtMs: Long?,
        framesMuxed: Int,
        writtenBytes: Long
    ): FeedProbe {
        // 「没有基线」由调用方用 -1 表示；PTS 恰好为 0 是合法的首帧时间戳，不能当成哨兵。
        val ptsSpanMs = if (firstPtsUs < 0L || lastPtsUs <= firstPtsUs) 0L else (lastPtsUs - firstPtsUs) / 1000L
        val wallSpanMs = (nowMs - startedAtMs).coerceAtLeast(0L)
        val sinceLast = lastSampleAtMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: (wallSpanMs)
        return FeedProbe(
            frames = framesMuxed,
            ptsSpanMs = ptsSpanMs,
            wallSpanMs = wallSpanMs,
            driftMs = abs(ptsSpanMs - wallSpanMs),
            idleMs = sinceLast,
            writtenBytes = writtenBytes,
            stalled = lastSampleAtMs == null || sinceLast >= STALL_WARN_MS
        )
    }

    /**
     * 写给 muxer 的样本 PTS。
     *
     * 配置帧（csd-0/csd-1）的原始 PTS 恒为 0，必须固定写 0：它既不能参与「归零」，
     * 更不能拿来当基线——一旦当基线，后面所有真实帧都会按开机单调时钟原值写进去，
     * 文件时长直接变成几十小时（模拟器实测踩过）。
     * 视频帧归零后至少留 1µs，避免与配置帧的 0 撞在同一时刻。
     */
    fun muxSamplePtsUs(rawPtsUs: Long, basePtsUs: Long, isCodecConfig: Boolean): Long =
        if (isCodecConfig) 0L else (rawPtsUs - basePtsUs).coerceAtLeast(1L)

    /** 只有第一帧真实视频样本才有权设定 PTS 基线。 */
    fun shouldSetPtsBase(isCodecConfig: Boolean, basePtsUs: Long): Boolean =
        !isCodecConfig && basePtsUs < 0L

    /** 一帧编码尺寸（已取偶）。 */
    data class EncoderSize(val width: Int, val height: Int) {
        val pixels: Int get() = width * height
    }

    /** 探针结果，纯数据 + 一行日志文本（放在这里是为了让日志格式也能被单测钉住）。 */
    data class FeedProbe(
        val frames: Int,
        val ptsSpanMs: Long,
        val wallSpanMs: Long,
        val driftMs: Long,
        val idleMs: Long,
        val writtenBytes: Long,
        val stalled: Boolean
    ) {
        /** 一行紧凑探针：`probe frames=… written=…MB ptsSpan=…ms wallSpan=…ms drift=…ms idle=…ms[ stalled]` */
        fun logText(): String = buildString {
            append("probe frames=").append(frames)
            append(" writtenMb=").append(formatProbeMb(writtenBytes))
            append(" ptsSpanMs=").append(ptsSpanMs)
            append(" wallSpanMs=").append(wallSpanMs)
            append(" driftMs=").append(driftMs)
            append(" idleMs=").append(idleMs)
            if (stalled) append(" stalled=true")
        }
    }
}

/** 体积换算成 MB 的一行文本，凑整到 0.1MB；单独抽出以便单测固定格式。 */
internal fun formatProbeMb(bytes: Long): String {
    val tenths = (bytes * 10L / (1024L * 1024L)).toInt()
    return "${tenths / 10}.${tenths % 10}"
}

/**
 * 通知文案里的体积。
 *
 * 短录制往往只有几十 KB，按 MB 取整会印成「0MB」，用户读到的是「没录上」；
 * 1MB 以下改用 KB，以上保留一位小数。
 */
internal fun formatHumanSize(bytes: Long): String = when {
    bytes <= 0L -> "0KB"
    bytes < 1_048_576L -> "${(bytes + 1023L) / 1024L}KB"
    else -> "${formatProbeMb(bytes)}MB"
}

/**
 * 这份摆位是不是「原样铺满」画布：尺寸相等且没有偏移。
 *
 * 是的话逐行整块搬即可，不必重采样。统一链路里正常情况都走这一支
 * （共享帧源的尺寸就是 [CaptureFrameHub.frameSize] 取的值），只有旋转之后才会真的需要缩放。
 */
internal fun ScreenRecordingPolicy.FitRect.covers(canvasWidth: Int, canvasHeight: Int): Boolean =
    x == 0 && y == 0 && width == canvasWidth && height == canvasHeight
