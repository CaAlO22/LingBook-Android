package com.lingji.app.data.phone

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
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

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            ContextCompat.startForegroundService(context, intent)
        }

        /** 取最新一帧，压缩到短边 720px 后返回 JPEG data URI；无可用帧时返回 null。 */
        suspend fun capture(): CapturedFrame? = withContext(Dispatchers.IO) {
            val startedAt = System.currentTimeMillis()
            val r = reader ?: return@withContext null
            val image = r.acquireLatestImage() ?: return@withContext null
            image.use {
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
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                val imageWidth = scaled.width
                val imageHeight = scaled.height
                scaled.recycle()
                CapturedFrame(
                    dataUri = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP),
                    imageWidth = imageWidth,
                    imageHeight = imageHeight,
                    screenWidth = width,
                    screenHeight = height,
                    captureMs = System.currentTimeMillis() - startedAt
                )
            }
        }
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null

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
            val metrics = resources.displayMetrics
            val imageReader = ImageReader.newInstance(
                metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 2
            )
            reader = imageReader
            virtualDisplay = proj.createVirtualDisplay(
                "lingji-screen-capture",
                metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface, null, null
            )
            isActive = true
            START_NOT_STICKY
        } catch (t: Throwable) {
            Log.w(TAG, "start capture failed", t)
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        isActive = false
        // ImageReader 持有 Surface/缓冲区，不关闭会在反复开关捕获时泄漏
        reader?.close()
        reader = null
        virtualDisplay?.release()
        virtualDisplay = null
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