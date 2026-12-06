package com.lingji.app.data.phone

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lingji.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.min
import kotlin.math.roundToInt

/** 一帧截图：压缩后的图片尺寸 + 原始屏幕尺寸，供工具层把图片坐标换算回屏幕坐标。 */
data class CapturedFrame(
    val dataUri: String,
    val imageWidth: Int,
    val imageHeight: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    /** 取帧时的显示代次；旋转/分辨率变化重建后自增，旧帧不得再用于换算。 */
    val displayGeneration: Long = 0L,
    /** 取帧 + 缩放 + JPEG 压缩的耗时（毫秒），用于 AI 岛展示截屏延时。 */
    val captureMs: Long = 0L,
    /**
     * 这一帧是「上一帧的复用」。屏幕没有变化时 ImageReader 不会产生新帧，
     * 直接报失败会把「画面静止」误说成「读不到屏」；这里回传旧帧并标出年龄，
     * 让模型知道画面其实没变，同时保留坐标换算能力。
     */
    val fromCache: Boolean = false,
    /** 兜底帧距今多久（毫秒）；`fromCache` 为 false 时恒为 0。 */
    val frameAgeMs: Long = 0L
)

/** 服务内保留的上一帧（未画标记），只在同一 displayGeneration 内有效。 */
private data class RetainedFrame(
    val dataUri: String,
    val imageWidth: Int,
    val imageHeight: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val frameAtMs: Long,
    val displayGeneration: Long
)

/**
 * 屏幕捕获前台服务（mediaProjection 类型）。用户授权后常驻，
 * screenshot 工具按需取最新一帧；通知栏提供「停止」随时结束捕获。
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCapture"
        private const val CHANNEL_ID = "screen_capture"
        private const val NOTIFICATION_ID = 0x0CA
        private const val ACTION_STOP = "com.lingji.app.STOP_SCREEN_CAPTURE"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val EXTRA_STOP_REASON = "stop_reason"

        /** 视觉模型不需要全分辨率：短边压到 720px 足够看清界面，token 与上传体积显著下降。 */
        private const val MAX_SHORT_EDGE = 720

        /**
         * 前台服务实例是否还在。**不能用它代表「授权可用」**——服务活着不代表投影还活着，
         * 旧实现正是把这两件事混成一个 `isActive`，让僵尸会话一直谎报已授权。
         */
        @Volatile
        private var serviceRunning: Boolean = false

        /** MediaProjection 是否已停（系统回收或我们主动 stop）。建立成功时置 false。 */
        @Volatile
        private var projectionStopped: Boolean = true

        /** 本会话最近一次真正取到帧的时间；null 表示这个会话从未出过帧。 */
        @Volatile
        private var lastFrameAtMs: Long? = null

        /** 本会话连续取空帧的次数，出帧即清零。 */
        @Volatile
        private var consecutiveMisses: Int = 0

        /**
         * 本进程内是否成功建立过投影会话。随 [snapshot] 交给策略层的
         * `hadPriorAuthorization`，用于把提示文案分成「从没开过屏幕共享」和
         * 「开过但已失效」——用户看到第二种说法才知道要重新点一次授权。
         */
        @Volatile
        private var hadPriorAuthorization: Boolean = false

        /**
         * 最近一次收尾的**动因**（`user-stop` / `screen-read-off` / `takeover` / …）。
         * `CaptureStopKind` 只能说「谁调的 stop」，说不清是不是用户本意：
         * 用户点通知栏「停止」和接管时我们拆旧会话都是 `RELEASED_BY_US`，
         * 而只有前者该压制后续弹窗。
         */
        @Volatile
        private var closeReason: String = ""

        /** 采集是否可用：由会话归属策略判定，僵尸会话一律算不可用，从而触发重新授权或接管。 */
        val isActive: Boolean get() = ScreenCaptureSessionPolicy.isSessionUsable(snapshot())

        @Volatile
        private var reader: ImageReader? = null

        /** 采集和坐标换算共用的真实输入空间；旋转/分辨率变化时整体重建。 */
        @Volatile
        private var activeSpace: InputDisplaySpace? = null

        /**
         * 投影与 VirtualDisplay 引用同样必须是进程级状态——它们和 `reader`/`activeSpace`
         * 是同一份会话，拆开放就会残留引用：服务实例被换掉（stopSelf 与新 start 交错、
         * 或 onDestroy 未投递）时，旧实例持有的 projection/VirtualDisplay 再也拿不到，
         * 旧投影继续占住应用唯一的名额、旧镜像继续占住 SurfaceFlinger 的送帧通路，
         * 新会话即便建了 VirtualDisplay 也一帧都收不到——表现出来就是
         * 「权限明明还在，就是读不到屏」。放在 companion 里，任何路径都能把它彻底释放。
         */
        @Volatile
        private var projection: MediaProjection? = null

        @Volatile
        private var virtualDisplay: VirtualDisplay? = null

        @Volatile
        private var displayListener: DisplayManager.DisplayListener? = null

        /**
         * 本代次的上一帧（未画标记的原始画面）。静止界面上 ImageReader 不会产生新帧，
         * 有它才能把「没有变化」如实回传，而不是报「获取屏幕内容失败」。
         */
        private var retained: RetainedFrame? = null

        /**
         * 换绑 Surface 后被替换下来的旧 ImageReader：不能当场 close——
         * `VirtualDisplay.setSurface()` 落到 SurfaceFlinger 是异步事务，立刻销毁旧 Surface
         * 会让这次换绑失效，投影还活着却再也不来帧。新帧到达或次数超限时再关。
         */
        private val pendingClose = ArrayList<ImageReader>()

        /** 已经为这个会话重绑过几次 Surface，建会话时清零。 */
        private var surfaceHealAttempts: Int = 0

        /** 上一次重绑 Surface 的时间，用于 [ScreenCaptureSessionPolicy.HEAL_COOLDOWN_MS] 节流。 */
        private var lastHealAtMs: Long = 0L

        /**
         * 最近一次会话收尾的原因。用户报「刚点完开始共享，系统通知就没了」时，
         * 是系统停的投影、还是我们自己的失败路径（建 VirtualDisplay 抛异常 / 前台服务起不来 /
         * 同一 token 二次投递）把它拆的，全靠这个字段区分；对外措辞与恢复动作都按它来。
         */
        @Volatile
        private var stopKind: CaptureStopKind = CaptureStopKind.NONE

        /** 最近一次收尾时刻；授权等待策略用它判断「这次停止是否属于刚才那次授权」。 */
        @Volatile
        private var stoppedAtMs: Long = 0L

        /** 最近那个投影从建立到停止活了多久；-1 表示还没有过完整记录。 */
        @Volatile
        private var projectionAliveMs: Long = -1L

        /** 当前投影的建立时刻；0 表示没有已建立的投影。 */
        @Volatile
        private var projectionStartedAtMs: Long = 0L

        /** 最近一次收尾时帧源上挂了几路消费者（[CaptureStopSignal.recorderAttached] 的来源）。 */
        @Volatile
        private var stopRecorderAttached: Boolean = false

        /**
         * 这个会话有没有把「设备操作录制」挂在共享帧源上。
         *
         * 统一链路之后它**只是订阅计数**，不再是断流的头号嫌疑：录制已经拿不到投影对象，
         * 也就不可能再建第二条虚拟屏。留着它是为了现场留证——「授权后立刻断流」时
         * 日志要能说清当时到底有几路消费者在吃这条帧源，收尾时抄进 [stopRecorderAttached]。
         */
        @Volatile
        private var recorderAttached: Boolean = false

        /** 录制这一路的帧出口（由 [ScreenRecorder.subscribeForSession] 给出）。 */
        @Volatile
        private var recorderSink: SharedFrameSink? = null

        /** 泵帧线程：只在有订阅者时存在，独占 [reader] 的 `acquireLatestImage()`。 */
        private var pumpThread: HandlerThread? = null
        private var pumpHandler: Handler? = null

        /** 统一帧源的几何（= [CaptureFrameHub.frameSize] 作用于 [activeSpace]），显示与 ImageReader 共用。 */
        @Volatile
        private var frameWidth: Int = 0

        @Volatile
        private var frameHeight: Int = 0

        /** 泵当前帧的像素缓冲，逐帧复用；订阅者只能在回调期间读它（见 [SharedFrame]）。 */
        private var pumpPixels = IntArray(0)

        /** 截图吃的缓存帧：泵写入、[captureLocked] 读取，两边都在 captureLock 内。 */
        private var cachePixels = IntArray(0)
        private var cacheWidth = 0
        private var cacheHeight = 0
        private var cacheGeneration = 0L
        private var cacheAtMs = 0L
        private var cacheFilled = false

        /**
         * 上一次交给服务的授权结果。只按对象身份比对，用来挡住「同一份结果被投了两次」
         * 这条会让前一个投影当场失效的路径；换 App 重启后 Intent 重建属于另一回事，
         * 那时进程级状态本来也已清空。
         */
        @Volatile
        private var lastDeliveredData: Intent? = null

        @Volatile
        private var lastDeliveredCode: Int = 0

        /**
         * 显示代次：每次重建 VirtualDisplay/ImageReader 或停止采集时自增。
         * 截图里携带取帧时的代次，ScreenCaptureManager 用它拒绝旧帧换算。
         */
        @Volatile
        var displayGeneration: Long = 0L
            private set

        private val captureLock = Any()

        /**
         * 把当前可观测事实交给策略层。`freshTokenAvailable` / `consentRequested`
         * 属于调用方语境（有没有刚回来的授权、弹窗是否已在等），由调用方补。
         */
        fun snapshot(
            freshTokenAvailable: Boolean = false,
            consentRequested: Boolean = false
        ): ScreenCaptureSessionPolicy.CaptureSnapshot = synchronized(captureLock) {
            ScreenCaptureSessionPolicy.CaptureSnapshot(
                serviceRunning = serviceRunning,
                projectionStopped = projectionStopped,
                frameSourceReady = reader != null && activeSpace != null,
                consecutiveMisses = consecutiveMisses,
                lastFrameAtMs = lastFrameAtMs,
                consentRequested = consentRequested,
                freshTokenAvailable = freshTokenAvailable,
                everAuthorized = hadPriorAuthorization,
                retainedAgeMs = retained?.let {
                    (System.currentTimeMillis() - it.frameAtMs).coerceAtLeast(0L)
                } ?: ScreenCaptureSessionPolicy.NO_RETAINED_FRAME,
                surfaceHealAttempts = surfaceHealAttempts,
                msSinceLastHeal = if (lastHealAtMs == 0L) Long.MAX_VALUE
                else (System.currentTimeMillis() - lastHealAtMs).coerceAtLeast(0L)
            )
        }

        /**
         * 上一次会话是怎么收尾的：原因、时刻、那个投影活了多久、当时有没有同时挂录制。
         * 授权等待策略（[ScreenCaptureConsentPolicy]）靠它把「刚授权完就断」和「用久了被回收」
         * 分开，并给出可归因的失败措辞，而不是所有情况都推一句「授权已失效」。
         */
        fun stopSignal(): CaptureStopSignal = CaptureStopSignal(
            stopKind = stopKind,
            stoppedAtMs = stoppedAtMs.takeIf { it > 0L },
            projectionAliveMs = projectionAliveMs,
            recorderAttached = stopRecorderAttached,
            everProducedFrame = lastFrameAtMs != null,
            closeReason = closeReason
        )

        /**
         * 记录一次会话收尾。**必须在 captureLock 内或明确单线程处调用**，
         * 时刻取当前时间；投影寿命按建立时刻推算，没建立过投影（如授权结果直接被拒）就是 -1。
         *
         * `reason` 是「谁让它收尾的」：`user-stop` / `screen-read-off` / `takeover` /
         * `service-destroy` …… 策略层要靠它分清**用户主动关闭**与**系统回收**——
         * 前者不能再自动弹授权窗，后者才可以（见 [CaptureAvailabilityPolicy.closeSource]）。
         */
        private fun recordStop(kind: CaptureStopKind, reason: String = "") {
            val now = System.currentTimeMillis()
            stopKind = kind
            stoppedAtMs = now
            closeReason = reason
            // 收尾那一刻到底挂着几路消费者：这是现场留证用的，不再参与任何决策
            // （统一之后录制建不了显示，也就不是断流的原因了）。
            stopRecorderAttached = recorderAttached
            projectionAliveMs = if (projectionStartedAtMs > 0L) {
                (now - projectionStartedAtMs).coerceAtLeast(0L)
            } else {
                // 已经没有「正在计时的投影」：保留上一次算出的寿命，
                // 否则随后的 release 会把「投影到底活了多久」这条关键证据抹掉。
                projectionAliveMs
            }
            projectionStartedAtMs = 0L
            PointerTrace.log { "session-stop kind=$kind aliveMs=$projectionAliveMs gen=$displayGeneration" }
        }

        /** 新投影建立：清掉上一次的收尾记录，开始计算寿命。 */
        private fun markProjectionStartedLocked() {
            projectionStartedAtMs = System.currentTimeMillis()
            stopKind = CaptureStopKind.NONE
            stoppedAtMs = 0L
            // 动因也要一起清：留着上一次是「用户自己停的」这条记录，
            // 会让新会话期间任何一次读数都被归因成用户主动关闭，从而拒绝再弹授权。
            closeReason = ""
            projectionAliveMs = -1L
        }

        /**
         * 把「设备操作录制」挂到**同一条帧源**上：这是统一采集链路唯一的订阅入口。
         *
         * 3.4.2 之前这里传的是 `MediaProjection`，录制拿它再建一条虚拟屏——系统把整份授权判成
         * 复用并当场 `stop()`（见 [CaptureFrameHub] 的类注释），于是「刚点完开始共享，
         * 通知栏的共享提示就没了，agent 也读不到屏」。现在录制只能拿到帧回调，
         * 建不了任何显示，也 stop 不掉任何东西。
         *
         * 订阅成功后泵才会开起来（[CaptureFrameHub.shouldPump]）：没有订阅者时截图继续按需直接取帧，
         * 静止屏幕零额外开销，行为与统一之前完全一致。
         * 幂等：已经有订阅者时只补记一次状态，不会起第二路。
         */
        internal fun attachRecorder(context: Context) {
            val app = context.applicationContext
            if (!ScreenRecordSettings.isEnabled(app)) {
                PointerTrace.log { "recorder-not-attached reason=master-off" }
                return
            }
            val space = synchronized(captureLock) { activeSpace?.takeIf { !projectionStopped } }
            if (space == null) {
                PointerTrace.log { "recorder-not-attached reason=no-session" }
                return
            }
            if (recorderSink != null) {
                Log.i(TAG, "recorder already attached gen=$displayGeneration")
                return
            }
            val sink = runCatching { ScreenRecorder.subscribeForSession(app, space) }
                .onFailure { Log.w(TAG, "subscribe recorder failed", it) }
                .getOrNull()
            if (sink == null) {
                PointerTrace.log { "recorder-not-attached reason=subscribe-refused" }
                return
            }
            recorderSink = sink
            recorderAttached = true
            synchronized(captureLock) { startPumpLocked() }
            Log.i(TAG, "recorder attached to shared frame source gen=$displayGeneration frame=${frameWidth}x$frameHeight")
            PointerTrace.log { "recorder-attached gen=$displayGeneration frame=${frameWidth}x${frameHeight}" }
        }

        /** 输入空间的只读快照，供设置页判断「现在有没有可用采集会话」。 */
        internal fun sessionSpace(): InputDisplaySpace? = activeSpace?.takeIf { isActive }

        /**
         * 对外入口的退订：总开关关闭、或录制自己收尾（触顶 1GB、编码器崩）时调用。
         *
         * 不退订的话泵会一直白泵帧（截图仍然能用缓存，所以不会表现为故障，只是白耗一次
         * 逐像素拷贝）。幂等。
         */
        internal fun detachRecorder(reason: String) {
            synchronized(captureLock) { detachRecorderLocked(reason) }
        }

        /**
         * 摘掉录制订阅。必须在 captureLock 内调用（与 [releaseSessionLocked] / [stopPumpLocked] 同一把锁），
         * 泵线程只是退出 Looper，录制那一路的编码器与文件由它自己收尾。
         */
        private fun detachRecorderLocked(reason: String) {
            if (recorderSink == null && !recorderAttached && pumpThread == null) return
            recorderSink = null
            recorderAttached = false
            cacheFilled = false
            stopPumpLocked()
            Log.i(TAG, "recorder detached reason=$reason gen=$displayGeneration")
        }

        /** 开泵：录制要连续帧，而这条 ImageReader 只能有一个取帧者，所以截图改吃缓存。 */
        private fun startPumpLocked() {
            if (pumpThread != null) return
            val readerNow = reader ?: return
            val thread = HandlerThread("lingji-frame-pump").also { it.start() }
            pumpThread = thread
            pumpHandler = Handler(thread.looper)
            runCatching { readerNow.setOnImageAvailableListener(pumpListener, pumpHandler) }
                .onFailure { Log.w(TAG, "bind pump failed", it) }
            PointerTrace.log { "pump-start gen=$displayGeneration" }
        }

        /** 关泵。线程只是退出 Looper，重资源（编码器/文件）由录制自己收尾，这里不等它。 */
        private fun stopPumpLocked() {
            val thread = pumpThread ?: return
            pumpThread = null
            val handler = pumpHandler
            pumpHandler = null
            runCatching { reader?.setOnImageAvailableListener(null, null) }
            runCatching { thread.quitSafely() }
            cacheFilled = false
            PointerTrace.log { "pump-stop gen=$displayGeneration" }
        }

        /** 换绑/重建帧源之后重新把泵挂到**当前**那条 ImageReader 上（旧的已进 pendingClose）。 */
        private fun rebindPumpLocked(next: ImageReader) {
            if (pumpHandler == null) return
            runCatching { next.setOnImageAvailableListener(pumpListener, pumpHandler) }
                .onFailure { Log.w(TAG, "rebind pump failed", it) }
        }

        /**
         * 泵线程回调：把这一帧从唯一帧源取出来，分发给订阅者。
         *
         * 帧源几何（[frameWidth] / [frameHeight]）只由 [installVirtualDisplayLocked] 写：
         * 显示、ImageReader、录制编码器三处必须同源，否则要么截图带黑边（点击换算就偏），
         * 要么录制每帧都得重采样。旋转时那里跟着重建，代次同时自增。
         */
        private val pumpListener = ImageReader.OnImageAvailableListener { source ->
            val frame = synchronized(captureLock) { pumpFrameLocked(source) }
            if (frame != null) {
                // 锁外分发：编码器一次转换是几毫秒到十几毫秒，占着截图锁会把读屏一起拖慢。
                runCatching { recorderSink?.onFrame(frame) }
                    .onFailure { Log.w(TAG, "recorder frame failed", it) }
            }
        }

        /**
         * 取一帧并写入缓存。必须在 captureLock 内调用。
         *
         * 「出帧」这件事在这里记账与直接取帧那条路完全一致（`lastFrameAtMs` /
         * 连续取空清零 / 重绑计数归零 / 关闭挂起的旧 reader），所以会话死活判定、
         * 自愈探针这些已经验过的行为不会因为多了一个订阅者而变样。
         */
        private fun pumpFrameLocked(source: ImageReader): SharedFrame? {
            if (recorderSink == null) return null
            // 只认当前那条帧源：换绑/重建后旧 reader 的回调可能还在队列里，
            // 让它写缓存会把上一代次的画面冒充成新代次。
            if (source !== reader) return null
            val space = activeSpace ?: return null
            val image = runCatching { source.acquireLatestImage() }.getOrNull()
                ?: return null
            val now = System.currentTimeMillis()
            return try {
                val plane = image.planes[0]
                val width = image.width
                val height = image.height
                val count = width * height
                if (count <= 0) return null
                if (pumpPixels.size < count) pumpPixels = IntArray(count)
                RgbaToI420.readRows(plane.buffer, width, height, plane.rowStride, plane.pixelStride, pumpPixels)
                if (cachePixels.size < count) cachePixels = IntArray(count)
                System.arraycopy(pumpPixels, 0, cachePixels, 0, count)
                cacheWidth = width
                cacheHeight = height
                cacheGeneration = displayGeneration
                cacheAtMs = now
                cacheFilled = true
                lastFrameAtMs = now
                consecutiveMisses = 0
                surfaceHealAttempts = 0
                lastHealAtMs = 0L
                closePendingReadersLocked("pump-frame")
                if (width != frameWidth || height != frameHeight) {
                    PointerTrace.log {
                        "pump-frame-mismatch buffer=${width}x$height source=$frameWidth x$frameHeight"
                    }
                }
                SharedFrame(
                    pixels = pumpPixels,
                    width = width,
                    height = height,
                    ptsUs = image.timestamp / 1000,
                    displayGeneration = displayGeneration
                )
            } catch (t: Throwable) {
                Log.w(TAG, "pump frame failed", t)
                null
            } finally {
                runCatching { image.close() }
            }
        }

        fun start(context: Context, resultCode: Int, data: Intent) {
            // 读屏总开关关着就不接这份授权：用户可能是几秒前才在设置里把它关掉，
            // 而系统授权弹窗的结果投递还在路上。这时候建会话等于违背用户刚做的选择，
            // 也会让「关闭后不再弹窗」这件事从根上失效。
            if (!ScreenReadSettings.isEnabled(context)) {
                Log.i(TAG, "ignoring capture result: screen read switch is off")
                PointerTrace.log { "start-ignored reason=screen-read-off" }
                return
            }
            // 同一份授权结果只能换一次投影：`getMediaProjection` 第二次用同一个 resultData，
            // 系统会先把前一个投影停掉（通知栏那条投屏提示就是这时消失的）。
            // 因此重复投递必须拦在前面，绝不能让它走到建投影那一步。
            val reused = lastDeliveredData === data && lastDeliveredCode == resultCode
            lastDeliveredData = data
            lastDeliveredCode = resultCode
            if (reused) {
                Log.w(TAG, "ignoring duplicated media-projection result intent")
                PointerTrace.log {
                    "token-reused usable=$isActive gen=$displayGeneration -> fresh consent required"
                }
                if (!isActive) {
                    // 会话本来就不行，而旧 token 又不能再用：把原因记下来，
                    // 让等待授权的策略明确告诉用户「需要重新点一次同意」，而不是继续空等。
                    recordStop(CaptureStopKind.TOKEN_REUSED, "token-reused")
                }
                return
            }
            val intent = Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            ContextCompat.startForegroundService(context, intent)
        }

        /**
         * 从应用侧停止采集会话（设置里关掉读屏开关时调用）。
         *
         * 走的是与通知栏「停止」完全相同的一条路，只是动因不同：只有共用同一个释放点，
         * 才不会出现「开关关了但前台服务与投影还挂着」这种半死状态。
         */
        fun stop(context: Context, reason: String) {
            // 服务没在跑就没有要拆的东西：这里不能 startForegroundService，
            // 否则等于把一个已经不在前台的会话拉起来、再逼它在 5 秒内 startForeground。
            if (!serviceRunning) {
                PointerTrace.log { "stop-requested reason=$reason but no service running" }
                return
            }
            context.startService(
                Intent(context, ScreenCaptureService::class.java)
                    .setAction(ACTION_STOP)
                    .putExtra(EXTRA_STOP_REASON, reason)
            )
        }

        /**
         * 取最新一帧，压缩到短边 720px 后返回 JPEG data URI；无可用帧时返回 null。
         * markScreenX/Y 为屏幕坐标，用于 pre_click 在截图上画十字/圆环标记。
         *
         * 帧里记录的 screenWidth/Height 来自真实输入空间，而不是 ImageReader 的
         * 临时尺寸；换算与采集因此始终使用同一套屏幕坐标。
         */
        suspend fun capture(markScreenX: Int? = null, markScreenY: Int? = null): CapturedFrame? =
            withContext(Dispatchers.IO) {
                synchronized(captureLock) {
                    captureLocked(markScreenX, markScreenY)
                }
            }

        /**
         * 取空帧：累计次数，供策略层判断会话是否真的还活着；能兜底就兜底，该重绑就重绑。
         * 必须在 captureLock 内调用。
         *
         * 关键：屏幕没有变化时 SurfaceFlinger 根本不会给镜像虚拟屏排新帧，
         * `acquireLatestImage()` 于是返回 null。旧实现把这件事直接当失败抛给工具层，
         * 于是「上一个对话已经把最后一帧取走 + 新对话面对静止画面」必然报
         * 「获取屏幕内容失败」，而授权其实好好地挂着。
         */
        private fun noteMissLocked(markScreenX: Int?, markScreenY: Int?): CapturedFrame? {
            consecutiveMisses += 1
            val snap = snapshot()
            PointerTrace.log {
                "capture-miss consecutive=$consecutiveMisses everFrames=${lastFrameAtMs != null} " +
                    "reader=${reader != null} space=${activeSpace != null} " +
                    "retained=${retained != null} heals=$surfaceHealAttempts gen=$displayGeneration " +
                    "retainedAge=${snap.retainedAgeMs}"
            }
            // 重绑探针全部用完还是探不到帧：这不是「屏幕静止」，是镜像真的断了（系统收回投影、
            // 被别的录屏挤掉、换绑事务没落地都会这样）。3.3.0 在这里继续把同一张旧帧当现状回给
            // 模型，而且要到 600 秒才算会话已死——用户看到的就是「读屏永远是刚授权那个界面」。
            // 现在立刻把会话判为不可用：不再回旧帧，对外 isCapturing=false，
            // 下一次取帧会明确报「授权已失效」并弹重新授权，接管路径顺带释放旧投影。
            if (ScreenCaptureSessionPolicy.isSurfaceDead(snap)) {
                projectionStopped = true
                recordStop(CaptureStopKind.FRAME_STARVED, "frame-starved")
                Log.w(
                    TAG,
                    "capture frame-starved: heals=$surfaceHealAttempts misses=$consecutiveMisses " +
                        "retainedAge=${snap.retainedAgeMs}ms -> reauthorization required"
                )
                PointerTrace.log {
                    "frame-starved heals=$surfaceHealAttempts misses=$consecutiveMisses " +
                        "retainedAge=${snap.retainedAgeMs} gen=$displayGeneration"
                }
                return null
            }
            val served = retainedFrameLocked(markScreenX, markScreenY)
            // 一路取空：很可能是换绑 Surface 的异步事务没生效，投影与服务都还活着但镜像断了。
            // 有兜底帧也照样重绑——重绑只换帧来源、不改尺寸也不涨代次，兜底帧继续有效；
            // 镜像真断了时这是唯一不打扰用户的救法，同时也是「镜像还通不通」的探针。
            if (ScreenCaptureSessionPolicy.shouldHealSurface(snap)) healSurfaceLocked()
            return served
        }

        /**
         * 用保留的上一帧回话，并按需在副本上补画点击标记。
         * 只认同一代次：旋转/重建之后的旧画面尺寸已经对不上坐标换算，宁可不给。
         */
        private fun retainedFrameLocked(markScreenX: Int?, markScreenY: Int?): CapturedFrame? {
            val kept = retained ?: return null
            val generation = displayGeneration
            if (kept.displayGeneration != generation) return null
            if (!ScreenCaptureSessionPolicy.shouldRetainFrame(snapshot())) return null
            val ageMs = (System.currentTimeMillis() - kept.frameAtMs).coerceAtLeast(0L)
            val uri = if (markScreenX != null && markScreenY != null) {
                ScreenshotMarker.mark(
                    kept.dataUri,
                    markScreenX.toFloat() * kept.imageWidth / kept.screenWidth,
                    markScreenY.toFloat() * kept.imageHeight / kept.screenHeight
                ) ?: kept.dataUri
            } else kept.dataUri
            PointerTrace.log { "capture-retained age=${ageMs}ms image=${kept.imageWidth}x${kept.imageHeight} gen=$generation" }
            return CapturedFrame(
                dataUri = uri,
                imageWidth = kept.imageWidth,
                imageHeight = kept.imageHeight,
                screenWidth = kept.screenWidth,
                screenHeight = kept.screenHeight,
                displayGeneration = generation,
                captureMs = 0L,
                fromCache = true,
                frameAgeMs = ageMs
            )
        }

        /**
         * 重绑帧来源：给同一个 VirtualDisplay 换上一个**全新的 ImageReader**（= 新 Surface）。
         *
         * 为什么不是 `setSurface(null)` 再设回同一个 Surface：SurfaceFlinger 是按 surface 的
         * generation id 判断有没有换绑的，同一个对象来回切几乎等于没动；而挂一个新 Surface 上去时，
         * 它名下一个缓冲都没有，SF 必然重新合成一帧——这是「投影与服务都还活着、镜像却不送帧」时
         * 唯一不打扰用户的救法，代价只有一次 binder 调用。
         *
         * 尺寸取自当前 [activeSpace]，与换绑前完全一致，因此：
         * 显示代次不动（[retained] 兜底帧继续可用）、坐标换算不受影响；
         * 旧 ImageReader 交给 [pendingClose]，等新帧真的到达再关，避免异步事务期间彻底没有来源。
         * 取空计数也不清零——判死看的是「重绑用尽之后仍然取不到帧」。
         */
        private fun healSurfaceLocked() {
            val display = virtualDisplay ?: return
            val space = activeSpace ?: return
            // 尺寸沿用统一帧源的几何：换的是帧来源，不是显示参数，所以代次与坐标换算都不受影响，
            // [retained] 兜底帧继续有效。
            val size = CaptureFrameHub.frameSize(space)
            val next = runCatching {
                ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 2)
            }.getOrNull() ?: return
            runCatching { display.setSurface(next.surface) }.onFailure {
                Log.w(TAG, "heal capture surface failed", it)
                runCatching { next.close() }
                return
            }
            surfaceHealAttempts += 1
            lastHealAtMs = System.currentTimeMillis()
            reader?.let { pendingClose.add(it) }
            reader = next
            rebindPumpLocked(next)
            PointerTrace.log {
                "surface-heal attempt=$surfaceHealAttempts source=new-reader " +
                    "size=${size.width}x${size.height} gen=$displayGeneration"
            }
        }

        /** 关掉换绑时挂起的旧 ImageReader；出过帧或数量超限时才关，避免长期占着缓冲。 */
        private fun closePendingReadersLocked(reason: String) {
            if (pendingClose.isEmpty()) return
            val count = pendingClose.size
            pendingClose.forEach { old -> runCatching { old.close() }.onFailure { Log.w(TAG, "close old reader failed", it) } }
            pendingClose.clear()
            PointerTrace.log { "pending-readers-closed count=$count reason=$reason" }
        }

        /**
         * 取一帧：统一链路下有两种来路，由 [CaptureFrameHub.screenshotRoute] 决定。
         *
         * - 没挂录制：直接向那条唯一的 ImageReader 取（与统一之前逐行相同的行为）。
         * - 挂了录制：ImageReader 归采集泵独占（两边各自 `acquireLatestImage` 会互相把对方
         *   那一帧取走），截图吃泵缓存；缓存与直接取帧走的是**同一个** [encodePixelsLocked]，
         *   所以压缩、兜底帧、坐标元数据这些都不存在两套实现。
         */
        private fun captureLocked(markScreenX: Int?, markScreenY: Int?): CapturedFrame? {
            val startedAt = System.currentTimeMillis()
            // 上一轮换绑留下的旧 ImageReader 不能无限攒着（每个都占两组全屏缓冲）：
            // 攒到两个就先关掉，正常路径靠「新帧到达」来关。
            if (pendingClose.size >= 2) closePendingReadersLocked("pending-limit")
            val space = activeSpace ?: return noteMissLocked(markScreenX, markScreenY)
            val generation = displayGeneration
            if (CaptureFrameHub.screenshotRoute(recorderSink != null) ==
                CaptureFrameHub.ScreenshotRoute.PUMP_CACHE
            ) {
                val cached = cachedPixelsLocked(generation)
                val cacheAge = System.currentTimeMillis() - cacheAtMs
                if (cached == null || cacheAge >= ScreenCaptureSessionPolicy.STALE_RETAINED_MS) {
                    // 缓存不新鲜就等于「取到空帧」：泵是靠回调醒着的，镜像断了它只会安静下来，
                    // 不会像直接取帧那样返回 null。不补这一笔计数的话，自愈探针在录制挂着时
                    // 永远轮不到触发，会话就变成「一直回同一张旧图」。
                    PointerTrace.log { "capture-cache-stale age=${cacheAge}ms filled=$cacheFilled gen=$generation" }
                    return noteMissLocked(markScreenX, markScreenY)
                }
                return encodePixelsLocked(
                    cached, cacheWidth, cacheHeight, space, generation,
                    markScreenX, markScreenY, startedAt, frameAtMs = cacheAtMs
                )
            }
            val r = reader ?: return noteMissLocked(markScreenX, markScreenY)
            val image = try {
                r.acquireLatestImage()
            } catch (t: Throwable) {
                Log.w(TAG, "acquire frame failed", t)
                null
            } ?: return noteMissLocked(markScreenX, markScreenY)
            return image.use {
                val plane = it.planes[0]
                val width = it.width
                val height = it.height
                val count = width * height
                if (count <= 0) return@use noteMissLocked(markScreenX, markScreenY)
                if (pumpPixels.size < count) pumpPixels = IntArray(count)
                // 与录制吃的是同一份平面数据、同一个读取实现：rowStride 填充列的坑只处理一次。
                // 复用 pumpPixels 是安全的：泵取帧同样在 captureLock 内，且 FrameMailbox 会自己拷一份。
                RgbaToI420.readRows(plane.buffer, width, height, plane.rowStride, plane.pixelStride, pumpPixels)
                encodePixelsLocked(
                    pumpPixels, width, height, space, generation,
                    markScreenX, markScreenY, startedAt, frameAtMs = startedAt
                )
            }
        }

        /** 泵缓存能否当作本次截图的帧：代次必须对得上，否则返回 null 走取空/自愈那套路。 */
        private fun cachedPixelsLocked(generation: Long): IntArray? {
            if (!CaptureFrameHub.cacheUsable(cacheGeneration, generation, cacheFilled)) return null
            return cachePixels
        }


        /**
         * 一份像素 → 短边 720 的 JPEG + 坐标元数据，并顺带把这一帧记成会话健康的证据。
         *
         * 直接取帧与泵缓存两条路共用它，因此「静止屏幕回上一帧」「旋转后旧帧作废」
         * 这些既有的判定只有一套实现。必须在 captureLock 内调用。
         */
        private fun encodePixelsLocked(
            pixels: IntArray,
            width: Int,
            height: Int,
            space: InputDisplaySpace,
            generation: Long,
            markScreenX: Int?,
            markScreenY: Int?,
            startedAt: Long,
            /** 这一帧真正被采到的时刻：直接取帧就是 now，吃泵缓存时是缓存写入时刻（不能假装刚拍到）。 */
            frameAtMs: Long
        ): CapturedFrame {
            val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            val shortEdge = min(width, height)
            val scaled = if (shortEdge > MAX_SHORT_EDGE) {
                val scale = MAX_SHORT_EDGE.toFloat() / shortEdge
                Bitmap.createScaledBitmap(
                    bitmap,
                    (width * scale).roundToInt().coerceAtLeast(1),
                    (height * scale).roundToInt().coerceAtLeast(1),
                    true
                ).also { bitmap.recycle() }
            } else {
                bitmap
            }
            val imageWidth = scaled.width
            val imageHeight = scaled.height
            // 先按原样压一份：这是「未画标记的干净帧」，既要缓存兜底，也是无标记时的返回体。
            val plain = ByteArrayOutputStream().also {
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, it)
            }.toByteArray()
            retained = RetainedFrame(
                dataUri = "data:image/jpeg;base64," + Base64.encodeToString(plain, Base64.NO_WRAP),
                imageWidth = imageWidth,
                imageHeight = imageHeight,
                screenWidth = space.width,
                screenHeight = space.height,
                frameAtMs = frameAtMs,
                displayGeneration = generation
            )
            // 这一帧确实到了，说明当前 Surface 是通的：换绑时挂起的旧 ImageReader 可以安全关闭，
            // 重绑计数也归零。
            closePendingReadersLocked("frame-arrived")
            surfaceHealAttempts = 0
            // 真收到帧说明镜像是通的：探针计时也归零，下次再断流可以立刻重绑
            lastHealAtMs = 0L
            val out = ByteArrayOutputStream()
            if (markScreenX != null && markScreenY != null) {
                // 截图与 tap 都以输入空间为原点，含系统栏；标记按 screen->image 比例画，不扣 inset。
                drawPointerMarker(
                    Canvas(scaled),
                    markScreenX.toFloat() * imageWidth / space.width,
                    markScreenY.toFloat() * imageHeight / space.height,
                    imageWidth,
                    imageHeight
                )
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            } else {
                out.write(plain)
            }
            scaled.recycle()
            if (width != frameWidth || height != frameHeight) {
                PointerTrace.log { "frame-buffer-mismatch buffer=${width}x$height frame=${frameWidth}x$frameHeight ${space.logText("input")}" }
            }
            PointerTrace.log {
                "capture ${space.logText("frame")} image=${imageWidth}x$imageHeight gen=$generation " +
                    "route=${if (recorderSink != null) "pump-cache" else "direct-pull"} frameAge=${startedAt - frameAtMs}"
            }
            // 出过帧就是「投影确实还活着」的最硬证据：此后即使画面静止取到空帧，
            // 也不能把这个会话判死，否则会把正常会话误杀成反复要授权。
            lastFrameAtMs = frameAtMs
            consecutiveMisses = 0
            return CapturedFrame(
                dataUri = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP),
                imageWidth = imageWidth,
                imageHeight = imageHeight,
                screenWidth = space.width,
                screenHeight = space.height,
                displayGeneration = generation,
                captureMs = System.currentTimeMillis() - startedAt
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // 用户主动停止不是故障，但对外状态必须一起复位，否则还会继续宣称「采集中」。
            // 动因要跟着 Intent 传进来：设置里关读屏开关与通知栏点「停止」走的是同一条 ACTION_STOP，
            // 而策略层必须分得开两者（前者是开关状态，后者只是这一次会话）。
            val reason = intent.getStringExtra(EXTRA_STOP_REASON) ?: CaptureAvailabilityPolicy.USER_STOP_REASON
            synchronized(captureLock) { releaseSessionLocked(reason, CaptureStopKind.RELEASED_BY_US) }
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        // 由 startForegroundService 拉起就必须尽快 startForeground：放在任何提前 return 之前，
        // 否则「授权 Intent 没带上」这条分支会让系统抛 RemoteServiceException 直接崩掉服务。
        // 起前台服务这件事本身在 Android 14+ 也可能失败（类型约束 / 通知权限），
        // 失败必须变成可归因的会话状态，而不是让服务在授权刚回来后无声崩掉。
        if (!startForegroundCompat()) {
            if (isActive) {
                // 另有一个可用会话正挂着前台通知：这次投递挂不上前台服务不代表要拆它，
                // 服务本身已在前台状态，放弃这次授权结果即可。
                Log.w(TAG, "startForeground failed but a usable session exists, drop this auth result")
                return START_NOT_STICKY
            }
            // 没有可依赖的前台状态，这次授权一定建不起会话：记下原因（对外是
            // 「前台服务没能起来」，而不是含糊的「未开启」），再收掉服务。
            synchronized(captureLock) {
                recordStop(CaptureStopKind.FOREGROUND_SERVICE_FAILED, "fgs-failed")
                projectionStopped = true
            }
            stopSelf()
            return START_NOT_STICKY
        }
        serviceRunning = true
        if (resultData == null) {
            // 只放弃这一次投递。旧实现在这里 stopSelf()，会把另一个对话正在用的可用采集一起拆掉。
            Log.w(TAG, "start capture without result data, keep current session")
            return START_NOT_STICKY
        }
        // 授权 token 是一次性的，且同一应用同一时刻只能有一个真正可用的投影会话。
        // 这里按「会话是否真的可用」决定复用还是接管：可用就丢弃新 token，
        // 不可用就先释放旧投影再重建——旧实现只看服务起过没起过，僵尸会话永远占着位置。
        val snapshot = snapshot(freshTokenAvailable = true)
        when (ScreenCaptureSessionPolicy.actionFor(snapshot)) {
            ScreenCaptureSessionPolicy.CaptureAction.REUSE_SESSION -> {
                PointerTrace.log { "auth-result-discarded reason=session-usable gen=$displayGeneration" }
                return START_NOT_STICKY
            }
            else -> {
                PointerTrace.log {
                    "auth-takeover reason=session-unusable running=${snapshot.serviceRunning} " +
                        "stopped=${snapshot.projectionStopped} frames=${snapshot.lastFrameAtMs != null} " +
                        "misses=${snapshot.consecutiveMisses}"
                }
                // 接管是「先拆旧的、再用刚拿到的 token 重建」：这次释放不是本次授权的失败，
                // 记成 RELEASED_BY_US，且随后 markProjectionStartedLocked 会把记录清空。
                synchronized(captureLock) {
                    releaseSessionLocked("takeover", CaptureStopKind.RELEASED_BY_US)
                }
            }
        }
        return try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(resultCode, resultData)
                ?: run {
                    // 授权结果被系统拒绝：以前这里只 stopSelf()，对外变成一句笼统的「未开启/已失效」，
                    // 用户看不到「这次同意没被接受」，也不知道再点一次就好。
                    Log.w(TAG, "getMediaProjection returned null, reauthorization required")
                    PointerTrace.log { "token-rejected resultCode=$resultCode gen=$displayGeneration" }
                    synchronized(captureLock) { recordStop(CaptureStopKind.TOKEN_REJECTED, "token-rejected") }
                    projectionStopped = true
                    stopSelf()
                    return START_NOT_STICKY
                }
            synchronized(captureLock) {
                projection = proj
                projectionStopped = false
                lastFrameAtMs = null
                consecutiveMisses = 0
                markProjectionStartedLocked()
            }
            // Android 14+ 要求先注册回调再创建 VirtualDisplay
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    // 系统已经回收投影：立刻把会话打成不可用并释放缓冲，不要只 stopSelf()。
                    // stopSelf() 不会复位采集状态，onDestroy 未被投递的窗口里旧实现仍对外
                    // 宣称「已授权」，于是新对话跳过授权却永远取不到帧。
                    // 已经处理过就不再走一遍：releaseSessionLocked 里的 projection.stop()
                    // 万一同步回调回来，会形成自我递归。
                    // 身份校验同样不可省：接管时我们主动 stop 了旧投影，它的 onStop 会稍后投到
                    // 主线程，而那时新会话已经建好——不认身份就会把刚拿到的会话拆掉。
                    if (projection !== proj || projectionStopped) return
                    markProjectionStopped("system-stop", CaptureStopKind.SYSTEM_STOP)
                    stopSelf()
                }
            }, null)
            // 输入空间权威：Display.getRealMetrics（wm size 的 Physical/Override 生效值），
            // 含状态栏/导航栏；不能拿 resources.displayMetrics 给采集定尺寸。
            val space = InputDisplaySpaceReader.read(this)
            synchronized(captureLock) {
                installVirtualDisplayLocked(proj, space, "start")
            }
            hadPriorAuthorization = true
            registerDisplayListener()
            // 采集启动与监听注册之间可能刚好发生旋转，补一次校验。
            rebuildForDisplayChange("start-verify")
            // 「设备操作录制」总开关开着，就把录制**订阅到这条帧源上**（见 [attachRecorder]）。
            // 统一之前这里是「先记一笔 recorderArmed，等首帧到了再让录制去建第二条虚拟屏」，
            // 而那条虚拟屏正是「刚点完开始共享，系统共享通知立刻消失」的元凶——同一份投影
            // 建第二条显示会被系统判成复用授权并 stop 整个投影（[CaptureFrameHub] 类注释）。
            // 现在录制拿不到投影对象，也就没有「绕行方案」这回事了。
            attachRecorder(this)
            START_NOT_STICKY
        } catch (t: Throwable) {
            Log.w(TAG, "start capture failed", t)
            // 必须自报失败：异常此前只写 logcat，工具层只能看到「未取到屏幕画面」。
            // 释放后会话判定为不可用，下一次请求会明确弹出重新授权。
            synchronized(captureLock) {
                releaseSessionLocked("start-failed", CaptureStopKind.START_FAILED)
            }
            projectionStopped = true
            stopSelf()
            START_NOT_STICKY
        }
    }

    /** 投影已被系统回收：立刻让对外状态与事实一致。可重入，供回调与 onDestroy 共用。 */
    private fun markProjectionStopped(reason: String, kind: CaptureStopKind = CaptureStopKind.SYSTEM_STOP) {
        synchronized(captureLock) { releaseSessionLocked(reason, kind) }
    }

    /**
     * 会话收尾时把「读屏已经不可用」这句话挂进待投递队列（[CaptureNoticeRelay]）。
     *
     * 这一步是整个「信息不同步」问题的落点：用户从通知栏点了停止、或系统把投影收了，
     * 通知栏的共享提示当场消失，而模型要等到下一次工具调用超时才反应过来——中间它可能已经
     * 按上一个画面点了三四下。这里不查 `declinedAtMs`（那是弹窗那一路的事，归
     * [ScreenCaptureManager]），只按服务侧事实归因，两处来源各自入队、只留最新一条。
     */
    private fun offerCloseNoticeLocked(reason: String, kind: CaptureStopKind) {
        val source = CaptureAvailabilityPolicy.closeSource(
            settingsOff = !ScreenReadSettings.isEnabled(this),
            sessionUsable = false,
            everAuthorized = hadPriorAuthorization,
            stopKind = kind,
            closeReason = reason,
            nowMs = System.currentTimeMillis()
        )
        val detail = if (projectionAliveMs >= 0L) "上一次共享持续了 ${(projectionAliveMs / 1000L)} 秒" else ""
        val offered = CaptureNoticeRelay.offer(
            CaptureAvailabilityPolicy.noticeKey(source, displayGeneration),
            CaptureAvailabilityPolicy.noticeFor(source, detail)
        )
        if (offered) {
            PointerTrace.log { "close-notice source=$source reason=$reason kind=$kind gen=$displayGeneration" }
        }
    }

    /**
     * 释放本次采集会话的全部原生资源并让代次自增。必须在 captureLock 内调用。
     *
     * 旧会话只有在这一刻才真正把 `reader` 和投影交出来：接管路径必须连 `projection` 一起
     * stop，否则上一个对话遗留的活跃投影会占住系统名额，新授权反而建不起来。
     * 已随进程/服务一起走掉的投影，重复 stop 是安全的。
     *
     * `kind` 同时写进停止记录：对外到底是「系统回收了投影」还是「我们自己没建起来」，
     * 取决于这里传的是什么，UI 的恢复措辞也据此分开。
     */
    private fun releaseSessionLocked(
        reason: String,
        kind: CaptureStopKind = CaptureStopKind.RELEASED_BY_US
    ) {
        val hadResources = reader != null || virtualDisplay != null || activeSpace != null || projection != null
        val wasLive = ScreenCaptureSessionPolicy.isSessionUsable(snapshot())
        projectionStopped = true
        recordStop(kind, reason)
        // 读屏是「正在被用着」时断掉的，必须当场把这句话交给 agent：等它下一次工具调用自己去
        // 探状态，中间那段时间模型还以为屏幕在手上（用户已经看到共享通知消失了）。
        // 从没建起过会话的收尾（例如投递了一份空授权）不算「关闭」，由等待策略自己归因。
        if (wasLive || hadResources) offerCloseNoticeLocked(reason, kind)
        // 先摘订阅、再停录制、最后才 release 显示：顺序反过来的话泵可能在 reader 关闭后
        // 再回调一次，往已经作废的代次写缓存。
        detachRecorderLocked(reason)
        // 录制线程只收尾自己的编码器与文件（stopForSession 只置标志、不等它跑完）：
        // 在这里等 finalize 会把 captureLock 占住几秒，连带把正在进行的截图一起堵死。
        ScreenRecorder.stopForSession(reason)
        reader?.close()
        reader = null
        virtualDisplay?.release()
        virtualDisplay = null
        activeSpace = null
        runCatching { projection?.stop() }.onFailure { Log.w(TAG, "stop projection failed", it) }
        projection = null
        frameWidth = 0
        frameHeight = 0
        cacheWidth = 0
        cacheHeight = 0
        cacheGeneration = 0L
        cacheAtMs = 0L
        lastFrameAtMs = null
        consecutiveMisses = 0
        surfaceHealAttempts = 0
        lastHealAtMs = 0L
        // 兜底帧随会话一起作废：新投影建好前的旧画面不能跨会话回给模型。
        retained = null
        closePendingReadersLocked("session-released")
        // 停止后旧截图全部作废；重新授权会拿到新的代次。
        if (hadResources) displayGeneration += 1
        PointerTrace.log { "session-released reason=$reason gen=$displayGeneration had=$hadResources" }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rebuildForDisplayChange("configuration")
    }

    /**
     * 旋转、分辨率或密度变化后重建 VirtualDisplay/ImageReader。
     * 必须整体重建并让 displayGeneration 自增：旧 ImageReader 的缓冲区尺寸
     * 和新输入空间不再对应，继续用旧帧会把点击算到错误位置。
     */
    private fun rebuildForDisplayChange(reason: String) {
        if (!isActive) return
        val proj = projection ?: return
        val previous = activeSpace ?: return
        val next = InputDisplaySpaceReader.read(this)
        if (!spaceChanged(previous, next)) return
        synchronized(captureLock) {
            if (!isActive) return@synchronized
            val current = activeSpace ?: return@synchronized
            // 在锁内重新读取，避免监听回调排队期间显示又变了一次。
            val latest = InputDisplaySpaceReader.read(this)
            if (!spaceChanged(current, latest)) return@synchronized
            try {
                // 复用同一个 VirtualDisplay，只换尺寸/Surface 和 ImageReader：
                // Android 14+ 对 MediaProjection 的 VirtualDisplay 生命周期更严格，
                // 避免反复 release/create 触发限制。
                installVirtualDisplayLocked(proj, latest, reason)
                // 录制不需要「另外通知一次」：它只是这条帧源的订阅者，[installVirtualDisplayLocked]
                // 里 rebind 完就从下一帧继续写同一个文件。编码几何在起录时已钉死，
                // 旋转造成的尺寸不一致由录制侧软件摆位（ScreenRecordingPolicy.fitForFrameSize），
                // 换的是帧的来路，不构成切段。
            } catch (t: Throwable) {
                Log.w(TAG, "rebuild capture failed", t)
                // 重建失败后旧 ImageReader 仍指向 setSurface 已失败的 VirtualDisplay，
                // 取帧会永远为空。这里把会话判死并释放，让下一次请求走重新授权/接管，
                // 而不是留一个 isActive 仍为 true 的空壳。
                projectionStopped = true
                releaseSessionLocked("rebuild-failed", CaptureStopKind.START_FAILED)
                stopSelf()
            }
        }
    }

    private fun installVirtualDisplayLocked(
        proj: MediaProjection,
        space: InputDisplaySpace,
        reason: String
    ) {
        val oldReader = reader
        // 统一帧源的尺寸：短边 ≤720 且边长取偶（[CaptureFrameHub.frameSize]）。
        // 截图本来就会压到这一档，录制的编码几何又必须是偶数边长，一条尺寸同时喂两家——
        // 比原先「截图吃全屏 + 录制再开一条 720 的显示」少一整组全屏缓冲。
        val size = CaptureFrameHub.frameSize(space)
        frameWidth = size.width
        frameHeight = size.height
        val imageReader = ImageReader.newInstance(
            size.width, size.height, PixelFormat.RGBA_8888, 2
        )
        try {
            val existing = virtualDisplay
            if (existing == null) {
                val display = proj.createVirtualDisplay(
                    "lingji-screen-capture",
                    size.width, size.height, space.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.surface, null, null
                ) ?: error("createVirtualDisplay returned null")
                virtualDisplay = display
            } else {
                // 本会话**只有这一条**显示：AOSP 对同一份投影的第二次 createVirtualDisplay 会
                // 判定授权被复用并 stop 整个投影（见 [CaptureFrameHub] 类注释与
                // [CaptureFrameHub.canCreateVirtualDisplay]），所以旋转/分辨率变化一律
                // resize + setSurface 复用，绝不另建一条。
                existing.resize(size.width, size.height, space.densityDpi)
                existing.setSurface(imageReader.surface)
            }
        } catch (t: Throwable) {
            imageReader.close()
            throw t
        }
        reader = imageReader
        // 旧 ImageReader 先挂着，等新 Surface 真的出帧再关：setSurface 的事务是异步下发的，
        // 当场销毁旧 Surface 会让这次换绑失效——投影、服务、通知栏全都还在，画面却再也不来，
        // 正是「授权没被回收但新对话读不到屏」的一种成因。
        oldReader?.let { pendingClose.add(it) }
        // 泵还开着的话把它挪到新帧源上，否则录制会在换绑之后彻底断粮。
        rebindPumpLocked(imageReader)
        activeSpace = space
        displayGeneration += 1
        cacheFilled = false
        PointerTrace.log {
            "install reason=$reason ${space.logText("input")} frame=${size.width}x${size.height} " +
                "gen=$displayGeneration displays=1 sinks=${if (recorderSink != null) 2 else 1} " +
                "resources=${resources.displayMetrics.widthPixels}x${resources.displayMetrics.heightPixels}"
        }
    }

    private fun registerDisplayListener() {
        if (displayListener != null) return
        val manager = getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) rebuildForDisplayChange("display-changed")
            }
        }
        manager.registerDisplayListener(listener, null)
        displayListener = listener
    }

    private fun spaceChanged(previous: InputDisplaySpace, next: InputDisplaySpace): Boolean =
        previous.width != next.width ||
            previous.height != next.height ||
            previous.densityDpi != next.densityDpi ||
            previous.rotation != next.rotation

    override fun onCreate() {
        super.onCreate()
        // 采集会话的全部状态都在 companion 里（进程级），服务实例本身不需要被别处持有：
        // 录制现在也只是帧源订阅者，靠 [ScreenRecorder.stopForSession] 收尾，不再需要实例 Context。
    }

    override fun onDestroy() {
        // 先落状态再释放资源：对外可见的「可用」必须与实例真实生命周期同步，
        // 否则服务已走开而 companion 里的静态位还说在采集。
        serviceRunning = false
        projectionStopped = true
        displayListener?.let { listener ->
            runCatching {
                getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener)
            }
        }
        displayListener = null
        // ImageReader 持有 Surface/缓冲区，projection 也必须在同一步里交出来；
        // releaseSessionLocked 会 stop projection，重复 stop 是安全的。
        // 服务被系统拆掉不算「我们主动释放」的故障，但一定要留下收尾时刻：
        // 用户看到的「通知栏投屏消失」和这里的记录能对上，才解释得了之后的失败措辞。
        synchronized(captureLock) {
            releaseSessionLocked("service-destroy", CaptureStopKind.RELEASED_BY_US)
        }
        super.onDestroy()
    }

    /**
     * 起前台服务。返回 false 表示没挂上——Android 14+ 这条路径确实会失败
     * （媒体投影类型要求先有用户同意、通知渠道/权限被拒等），而失败若直接抛出去，
     * 服务会在用户刚点完「开始共享」之后崩掉，表现就是系统投屏通知立刻消失。
     * 因此这里把异常收下来，交给调用方按 [CaptureStopKind.FOREGROUND_SERVICE_FAILED] 归因。
     */
    private fun startForegroundCompat(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager?.getNotificationChannel(CHANNEL_ID) == null) {
                manager?.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        getString(R.string.screen_capture_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply { description = getString(R.string.screen_capture_channel_desc) }
                )
            }
        }
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_todo)
            .setContentTitle(getString(R.string.screen_capture_running))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .addAction(0, getString(R.string.screen_capture_stop), stopIntent)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        return runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            true
        }.getOrElse { t ->
            Log.e(TAG, "startForeground(mediaProjection) failed", t)
            PointerTrace.log { "fgs-failed ${t.javaClass.simpleName}:${t.message}" }
            false
        }
    }
}

/** 截图标记：白色描边 + 红色十字/圆环，保证深浅背景上都看得清。 */
private fun drawPointerMarker(canvas: Canvas, x: Float, y: Float, imageWidth: Int, imageHeight: Int) {
    val radius = (min(imageWidth, imageHeight) * 0.035f).coerceIn(14f, 40f)
    val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 7f
    }
    val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(230, 30, 45)
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    listOf(halo, core).forEach { paint ->
        canvas.drawCircle(x, y, radius, paint)
        canvas.drawLine(x - radius * 1.6f, y, x + radius * 1.6f, y, paint)
        canvas.drawLine(x, y - radius * 1.6f, x, y + radius * 1.6f, paint)
    }
    canvas.drawCircle(x, y, 3f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(230, 30, 45) })
}

/** 在已压缩的 data URI 上补画标记（用于回放上一次点击前的画面）。 */
internal object ScreenshotMarker {

    fun mark(dataUri: String, markX: Float, markY: Float): String? = runCatching {
        val payload = dataUri.substringAfter(',')
        val bytes = Base64.decode(payload, Base64.DEFAULT)
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val mutable = decoded.copy(Bitmap.Config.ARGB_8888, true) ?: return null
        if (mutable !== decoded) decoded.recycle()
        drawPointerMarker(Canvas(mutable), markX, markY, mutable.width, mutable.height)
        val out = ByteArrayOutputStream()
        mutable.compress(Bitmap.CompressFormat.JPEG, 80, out)
        mutable.recycle()
        "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()
}
