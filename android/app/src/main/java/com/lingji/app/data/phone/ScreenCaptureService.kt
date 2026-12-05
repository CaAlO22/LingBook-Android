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
         * 录制用只读入口：把当前会话的投影与输入空间交给 [ScreenRecorder]。
         *
         * 这里**刻意不加 captureLock**：取到的引用可能下一瞬就被释放，录制侧必须自己兜住异常
         * （它本来就全靠 runCatching）。加锁反而会让设置页拨开关这条用户路径去抢截图的锁。
         */
        internal fun recordingSource(): Pair<MediaProjection, InputDisplaySpace>? {
            val proj = projection ?: return null
            if (projectionStopped) return null
            val space = activeSpace ?: return null
            return proj to space
        }

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            ContextCompat.startForegroundService(context, intent)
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
            val next = runCatching {
                ImageReader.newInstance(space.width, space.height, PixelFormat.RGBA_8888, 2)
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
            PointerTrace.log {
                "surface-heal attempt=$surfaceHealAttempts source=new-reader " +
                    "size=${space.width}x${space.height} gen=$displayGeneration"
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

        private fun captureLocked(markScreenX: Int?, markScreenY: Int?): CapturedFrame? {
            val startedAt = System.currentTimeMillis()
            // 上一轮换绑留下的旧 ImageReader 不能无限攒着（每个都占两组全屏缓冲）：
            // 攒到两个就先关掉，正常路径靠「新帧到达」来关。
            if (pendingClose.size >= 2) closePendingReadersLocked("pending-limit")
            val r = reader ?: return noteMissLocked(markScreenX, markScreenY)
            val space = activeSpace ?: return noteMissLocked(markScreenX, markScreenY)
            val generation = displayGeneration
            val image = try {
                r.acquireLatestImage()
            } catch (t: Throwable) {
                Log.w(TAG, "acquire frame failed", t)
                null
            } ?: return noteMissLocked(markScreenX, markScreenY)
            return image.use {
                val plane = it.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val width = it.width
                val height = it.height
                val rowPadding = rowStride - pixelStride * width
                val bitmap = Bitmap.createBitmap(
                    width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888
                )
                bitmap.copyPixelsFromBuffer(buffer)
                val cropped = if (rowPadding > 0) {
                    Bitmap.createBitmap(bitmap, 0, 0, width, height).also { bitmap.recycle() }
                } else bitmap
                val shortEdge = min(width, height)
                val scaled = if (shortEdge > MAX_SHORT_EDGE) {
                    val scale = MAX_SHORT_EDGE.toFloat() / shortEdge
                    Bitmap.createScaledBitmap(
                        cropped,
                        (width * scale).roundToInt().coerceAtLeast(1),
                        (height * scale).roundToInt().coerceAtLeast(1),
                        true
                    ).also { cropped.recycle() }
                } else {
                    cropped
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
                    frameAtMs = startedAt,
                    displayGeneration = generation
                )
                // 新帧确实到了，说明当前 Surface 是通的：换绑时挂起的旧 ImageReader 可以安全关闭，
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
                if (width != space.width || height != space.height) {
                    PointerTrace.log {
                        "frame-buffer-mismatch buffer=${width}x$height ${space.logText("input")}"
                    }
                }
                PointerTrace.log {
                    "capture ${space.logText("frame")} image=${imageWidth}x$imageHeight gen=$generation"
                }
                // 出过帧就是「投影确实还活着」的最硬证据：此后即使画面静止取到空帧，
                // 也不能把这个会话判死，否则会把正常会话误杀成反复要授权。
                lastFrameAtMs = startedAt
                consecutiveMisses = 0
                CapturedFrame(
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
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        // 由 startForegroundService 拉起就必须尽快 startForeground：放在任何提前 return 之前，
        // 否则「授权 Intent 没带上」这条分支会让系统抛 RemoteServiceException 直接崩掉服务。
        startForegroundCompat()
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
                synchronized(captureLock) { releaseSessionLocked("takeover") }
            }
        }
        return try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(resultCode, resultData)
                ?: run {
                    Log.w(TAG, "getMediaProjection returned null, reauthorization required")
                    stopSelf()
                    return START_NOT_STICKY
                }
            projection = proj
            projectionStopped = false
            lastFrameAtMs = null
            consecutiveMisses = 0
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
                    markProjectionStopped("system-stop")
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
            // 「设备操作录制」总开关开着才起录：录制生命周期 = 采集会话生命周期，
            // 工作流不参与启停。开关关着时这里直接返回，一条虚拟屏都不建、不占编码器。
            activeSpace?.let { ScreenRecorder.startForSession(this, proj, it) }
            START_NOT_STICKY
        } catch (t: Throwable) {
            Log.w(TAG, "start capture failed", t)
            // 必须自报失败：异常此前只写 logcat，工具层只能看到「未取到屏幕画面」。
            // 释放后会话判定为不可用，下一次请求会明确弹出重新授权。
            synchronized(captureLock) { releaseSessionLocked("start-failed") }
            projectionStopped = true
            stopSelf()
            START_NOT_STICKY
        }
    }

    /** 投影已被系统回收：立刻让对外状态与事实一致。可重入，供回调与 onDestroy 共用。 */
    private fun markProjectionStopped(reason: String) {
        projectionStopped = true
        synchronized(captureLock) { releaseSessionLocked(reason) }
    }

    /**
     * 释放本次采集会话的全部原生资源并让代次自增。必须在 captureLock 内调用。
     *
     * 旧会话只有在这一刻才真正把 `reader` 和投影交出来：接管路径必须连 `projection` 一起
     * stop，否则上一个对话遗留的活跃投影会占住系统名额，新授权反而建不起来。
     * 已随进程/服务一起走掉的投影，重复 stop 是安全的。
     */
    private fun releaseSessionLocked(reason: String) {
        val hadResources = reader != null || virtualDisplay != null || activeSpace != null || projection != null
        // 录制必须赶在 projection.stop() 之前收到停止指令：投影一停，录制那条虚拟屏立刻断流，
        // 编码器再也吐不出 EOS 之前的帧。stopForSession 只置标志位、不等收尾，
        // 文件由 ScreenRecorder 的工作线程异步 finalize——在这里等会把 captureLock 占住几秒，
        // 连带把正在进行的截图一起堵死。
        ScreenRecorder.stopForSession(reason)
        reader?.close()
        reader = null
        virtualDisplay?.release()
        virtualDisplay = null
        activeSpace = null
        runCatching { projection?.stop() }.onFailure { Log.w(TAG, "stop projection failed", it) }
        projection = null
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
                // 录制那条虚拟屏**不跟随**上面的换绑（换 surface 等于切段，规格禁止），
                // 但真实尺寸/旋转已经变了，只给它 resize 一次：Surface 与编码器配置都不动，
                // 文件继续连着写。见 ScreenRecordingPolicy.shouldFollowCaptureRebuild。
                ScreenRecorder.onDisplaySpaceChanged(latest)
            } catch (t: Throwable) {
                Log.w(TAG, "rebuild capture failed", t)
                // 重建失败后旧 ImageReader 仍指向 setSurface 已失败的 VirtualDisplay，
                // 取帧会永远为空。这里把会话判死并释放，让下一次请求走重新授权/接管，
                // 而不是留一个 isActive 仍为 true 的空壳。
                projectionStopped = true
                releaseSessionLocked("rebuild-failed")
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
        val imageReader = ImageReader.newInstance(
            space.width, space.height, PixelFormat.RGBA_8888, 2
        )
        try {
            val existing = virtualDisplay
            if (existing == null) {
                val display = proj.createVirtualDisplay(
                    "lingji-screen-capture",
                    space.width, space.height, space.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.surface, null, null
                ) ?: error("createVirtualDisplay returned null")
                virtualDisplay = display
            } else {
                existing.resize(space.width, space.height, space.densityDpi)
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
        activeSpace = space
        displayGeneration += 1
        PointerTrace.log {
            "install reason=$reason ${space.logText("input")} gen=$displayGeneration " +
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
        synchronized(captureLock) { releaseSessionLocked("service-destroy") }
        super.onDestroy()
    }

    private fun startForegroundCompat() {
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
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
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
