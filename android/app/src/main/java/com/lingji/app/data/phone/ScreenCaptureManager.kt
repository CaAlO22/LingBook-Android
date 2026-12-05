package com.lingji.app.data.phone

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.toolError
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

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

    /**
     * 最近一次截图及其换算器；tap/swipe 凭它把图片坐标换算回屏幕坐标。
     * 只保存与当前 displayGeneration 匹配的帧，旋转/分辨率/密度重建后自动失效。
     */
    @Volatile
    private var lastFrame: CapturedFrame? = null

    @Volatile
    private var lastMapper: FrameCoordinateMapper? = null

    /** 曾有帧但已因显示变化失效；此时坐标点击应先重新截图，不能拿旧图坐标硬点。 */
    @Volatile
    private var staleFrame: Boolean = false

    val isCapturing: Boolean get() = ScreenCaptureService.isActive

    fun requestConsent() {
        _requestPending.value = true
    }

    fun dismissRequest() {
        _requestPending.value = false
    }

    /**
     * 信息岛：手机操作前的授权等待。
     * 弹出授权说明后轮询屏幕捕获是否已开启，避免工具/工作流在用户还没点「开始」时
     * 就判定失败并继续盲操作。超时未授权返回 false，由调用方给出明确提示。
     */
    suspend fun awaitConsent(timeoutMs: Long = CONSENT_TIMEOUT_MS): Boolean {
        if (isCapturing) return true
        requestConsent()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isCapturing) return true
            delay(CONSENT_POLL_MS)
        }
        return isCapturing
    }

    fun consentIntent(): Intent {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        return mpm.createScreenCaptureIntent()
    }

    fun startCapture(resultCode: Int, data: Intent) {
        ScreenCaptureService.start(context, resultCode, data)
        dismissRequest()
    }

    /** 截图前临时收起全局运行岛（含标注层），避免悬浮窗被一并录进画面。 */
    suspend fun capture(): CapturedFrame? =
        captureValid { ScreenCaptureService.capture() }

    /** 截取全屏并在屏幕坐标处画十字/圆环（pre_click 定位）。 */
    suspend fun captureMarked(screenX: Int, screenY: Int): CapturedFrame? =
        captureValid { ScreenCaptureService.capture(screenX, screenY) }

    /**
     * 取帧并确认它属于当前显示代次；若取帧期间刚好发生旋转/改分辨率，重试一次。
     * 旧代次的帧不能用于后续坐标换算，否则仍会按旧尺寸点击。
     */
    private suspend fun captureValid(block: suspend () -> CapturedFrame?): CapturedFrame? {
        repeat(2) {
            val frame = overlayController.withSuppressed(SuppressReason.ScreenCapture) { block() } ?: return null
            if (frame.displayGeneration != ScreenCaptureService.displayGeneration) {
                invalidateFrame("显示代次在取帧期间变化")
                return@repeat
            }
            lastFrame = frame
            lastMapper = FrameCoordinateMapper(
                imageWidth = frame.imageWidth,
                imageHeight = frame.imageHeight,
                screenWidth = frame.screenWidth,
                screenHeight = frame.screenHeight
            )
            staleFrame = false
            PointerTrace.log {
                "frame-ready image=${frame.imageWidth}x${frame.imageHeight} " +
                    "screen=${frame.screenWidth}x${frame.screenHeight} gen=${frame.displayGeneration} " +
                    "captureMs=${frame.captureMs}"
            }
            return frame
        }
        return null
    }

    private fun invalidateFrame(reason: String) {
        val hadFrame = lastFrame != null || lastMapper != null
        lastFrame = null
        lastMapper = null
        if (hadFrame) staleFrame = true
        PointerTrace.log { "frame-invalidated reason=$reason stale=$staleFrame" }
    }

    /** 有帧时校验代次；显示变化后旧帧立即作废。 */
    private fun refreshFrameValidity() {
        val frame = lastFrame ?: return
        if (frame.displayGeneration != ScreenCaptureService.displayGeneration) {
            invalidateFrame("displayGeneration ${frame.displayGeneration} -> ${ScreenCaptureService.displayGeneration}")
        }
    }

    /**
     * 坐标换算不可用时返回错误；从未截过图时不拦截，保持旧的裸坐标兜底行为。
     * index 点击不依赖截图，不走这个检查。
     */
    fun coordinateError(): String? {
        refreshFrameValidity()
        if (staleFrame && lastMapper == null) {
            return toolError(
                ToolErrorCode.INVALID_PARAMETER,
                "屏幕方向或分辨率已变化，上一张截图的坐标已失效",
                "suggestion" to "重新 screenshot 获取新图片，再按新图片的像素坐标操作"
            )
        }
        return null
    }

    /** 调试用：现场日志里附上当前帧与代次。 */
    fun debugFrameText(): String = lastFrame?.let {
        "image=${it.imageWidth}x${it.imageHeight} screen=${it.screenWidth}x${it.screenHeight} " +
            "gen=${it.displayGeneration}/${ScreenCaptureService.displayGeneration}"
    } ?: "frame=null stale=$staleFrame gen=${ScreenCaptureService.displayGeneration}"

    /**
     * 回放上一次点击前的画面并补画落点。只做图像标记，不更新 [lastFrame]，
     * 避免回放影响后续坐标换算。
     */
    suspend fun markCached(frame: CapturedFrame, screenX: Int, screenY: Int): CapturedFrame? =
        withContext(Dispatchers.Default) {
            val imageX = screenX.toFloat() * frame.imageWidth / frame.screenWidth
            val imageY = screenY.toFloat() * frame.imageHeight / frame.screenHeight
            val marked = ScreenshotMarker.mark(frame.dataUri, imageX, imageY) ?: return@withContext null
            frame.copy(dataUri = marked, captureMs = 0L)
        }

    /**
     * 把模型在截图上看到的像素坐标换算为屏幕坐标。
     * 截图按短边 720px 压缩；图片与屏幕坐标都含状态栏/导航栏，只做比例换算，不扣 inset。
     * 若帧已失效，返回原坐标并拒绝换算，由 [coordinateError] 在点击前拦住。
     */
    fun toScreenX(x: Int): Int {
        refreshFrameValidity()
        val mapper = lastMapper
        val screenX = mapper?.toScreenX(x) ?: x
        PointerTrace.log {
            "map-x image_x=$x screen_x=$screenX ${mapper?.logText() ?: "no-mapper"} ${debugFrameText()}"
        }
        return screenX
    }

    fun toScreenY(y: Int): Int {
        refreshFrameValidity()
        val mapper = lastMapper
        val screenY = mapper?.toScreenY(y) ?: y
        PointerTrace.log {
            "map-y image_y=$y screen_y=$screenY ${mapper?.logText() ?: "no-mapper"} ${debugFrameText()}"
        }
        return screenY
    }

    private companion object {
        /** 授权弹窗等待上限：足够用户读完说明并点同意，又不会让 agent 长时间空转。 */
        const val CONSENT_TIMEOUT_MS = 60_000L
        const val CONSENT_POLL_MS = 300L
    }
}
