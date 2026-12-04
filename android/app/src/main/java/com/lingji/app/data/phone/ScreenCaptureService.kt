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
    val captureMs: Long = 0L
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

        @Volatile
        var isActive: Boolean = false
            private set

        @Volatile
        private var reader: ImageReader? = null

        /** 采集和坐标换算共用的真实输入空间；旋转/分辨率变化时整体重建。 */
        @Volatile
        private var activeSpace: InputDisplaySpace? = null

        /**
         * 显示代次：每次重建 VirtualDisplay/ImageReader 或停止采集时自增。
         * 截图里携带取帧时的代次，ScreenCaptureManager 用它拒绝旧帧换算。
         */
        @Volatile
        var displayGeneration: Long = 0L
            private set

        private val captureLock = Any()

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

        private fun captureLocked(markScreenX: Int?, markScreenY: Int?): CapturedFrame? {
            val startedAt = System.currentTimeMillis()
            val r = reader ?: return null
            val space = activeSpace ?: return null
            val generation = displayGeneration
            val image = try {
                r.acquireLatestImage()
            } catch (t: Throwable) {
                Log.w(TAG, "acquire frame failed", t)
                null
            } ?: return null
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
                if (markScreenX != null && markScreenY != null) {
                    // 截图与 tap 都以输入空间为原点，含系统栏；标记按 screen->image 比例画，不扣 inset。
                    drawPointerMarker(
                        Canvas(scaled),
                        markScreenX.toFloat() * scaled.width / space.width,
                        markScreenY.toFloat() * scaled.height / space.height,
                        scaled.width,
                        scaled.height
                    )
                }
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                val imageWidth = scaled.width
                val imageHeight = scaled.height
                scaled.recycle()
                if (width != space.width || height != space.height) {
                    PointerTrace.log {
                        "frame-buffer-mismatch buffer=${width}x$height ${space.logText("input")}"
                    }
                }
                PointerTrace.log {
                    "capture ${space.logText("frame")} image=${imageWidth}x$imageHeight gen=$generation"
                }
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

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        if (isActive) return START_NOT_STICKY
        return try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(resultCode, resultData)
                ?: run {
                    stopSelf()
                    return START_NOT_STICKY
                }
            projection = proj
            // Android 14+ 要求先注册回调再创建 VirtualDisplay
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            }, null)
            // 输入空间权威：Display.getRealMetrics（wm size 的 Physical/Override 生效值），
            // 含状态栏/导航栏；不能拿 resources.displayMetrics 给采集定尺寸。
            val space = InputDisplaySpaceReader.read(this)
            synchronized(captureLock) {
                installVirtualDisplayLocked(proj, space, "start")
            }
            isActive = true
            registerDisplayListener()
            // 采集启动与监听注册之间可能刚好发生旋转，补一次校验。
            rebuildForDisplayChange("start-verify")
            START_NOT_STICKY
        } catch (t: Throwable) {
            Log.w(TAG, "start capture failed", t)
            stopSelf()
            START_NOT_STICKY
        }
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
            } catch (t: Throwable) {
                Log.w(TAG, "rebuild capture failed", t)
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
        // 新 Surface 生效后再关闭旧 ImageReader，避免旋转瞬间读空缓冲。
        oldReader?.close()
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
        isActive = false
        displayListener?.let { listener ->
            runCatching {
                getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener)
            }
        }
        displayListener = null
        // ImageReader 持有 Surface/缓冲区，不关闭会在反复开关捕获时泄漏
        synchronized(captureLock) {
            reader?.close()
            reader = null
            virtualDisplay?.release()
            virtualDisplay = null
            activeSpace = null
            // 停止后旧截图全部作废；重新授权会拿到新的代次。
            displayGeneration += 1
        }
        projection?.stop()
        projection = null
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
