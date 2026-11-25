package com.lingji.app.data.phone

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * 屏幕捕获的授权与状态管理。MediaProjection 需要用户在系统弹窗里同意，
 * 工具层不能直接拉起授权——screenshot 工具置位 requestPending，
 * MainActivity 观察后弹说明框，用户确认再走系统授权流程。
 */
@Singleton
class ScreenCaptureManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val overlayController: AgentOverlayController
) {
    private val _requestPending = MutableStateFlow(false)
    val requestPending: StateFlow<Boolean> = _requestPending

    /** 最近一次截图的缩放信息；tap/swipe 凭它把图片坐标换算回屏幕坐标。 */
    @Volatile
    private var lastFrame: CapturedFrame? = null

    val isCapturing: Boolean get() = ScreenCaptureService.isActive

    fun requestConsent() {
        _requestPending.value = true
    }

    fun dismissRequest() {
        _requestPending.value = false
    }

    fun consentIntent(): Intent {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        return mpm.createScreenCaptureIntent()
    }

    fun startCapture(resultCode: Int, data: Intent) {
        ScreenCaptureService.start(context, resultCode, data)
        dismissRequest()
    }

    /** 截图前临时隐藏全局运行岛，避免悬浮窗被一并录进画面。 */
    suspend fun capture(): CapturedFrame? =
        overlayController.withHidden { ScreenCaptureService.capture() }
            ?.also { lastFrame = it }

    /**
     * 把模型在截图上看到的像素坐标换算为屏幕坐标。
     * 截图已按短边 720px 压缩，若不换算，tap 会落在偏小的位置上。
     */
    fun toScreenX(x: Int): Int = lastFrame?.let {
        (x.toFloat() * it.screenWidth / it.imageWidth).roundToInt()
    } ?: x

    fun toScreenY(y: Int): Int = lastFrame?.let {
        (y.toFloat() * it.screenHeight / it.imageHeight).roundToInt()
    } ?: y
}
