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

/** 一次屏幕共享授权请求。`id` 递增，保证上一个对话残留的请求不会把新对话的弹窗吞掉。 */
data class CaptureConsentRequest(
    val id: Long,
    /** true 表示用户曾经授权过、现在已失效，需要「重新」授权；false 是首次开启。 */
    val expired: Boolean
)

/** 采集不可用的原因，决定给模型和用户的提示措辞。 */
enum class CaptureUnavailable {
    /** 从没开过屏幕共享。 */
    NEVER_AUTHORIZED,

    /** 开过但已失效（系统回收了投影 / 重建失败 / 会话从未出过帧），必须重新授权。 */
    EXPIRED,

    /** 授权弹窗已经发起，正在等用户点。 */
    PENDING_CONSENT
}

/**
 * 屏幕捕获的授权与状态管理。MediaProjection 需要用户在系统弹窗里同意，
 * 工具层不能直接拉起授权——screenshot 工具置位授权请求，
 * MainActivity 观察后弹说明框，用户确认再走系统授权流程。
 *
 * 权限归属：**应用级共享资源**。整个进程只有这一个管理器，采集会话本身活在
 * [ScreenCaptureService] 的前台服务里；每个对话问的都是同一个会话的状态，
 * 不各自持有授权 token、也不各自建投影。新对话进来时若已有可用会话就直接复用，
 * 若上一个对话留下了僵尸会话则由服务用新授权接管重建（见 [ScreenCaptureSessionPolicy]）。
 */
@Singleton
class ScreenCaptureManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val overlayController: AgentOverlayController
) {
    private val requestSeq = java.util.concurrent.atomic.AtomicLong()

    private val _consentRequest = MutableStateFlow<CaptureConsentRequest?>(null)
    val consentRequest: StateFlow<CaptureConsentRequest?> = _consentRequest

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

    /**
     * 采集是否可用。**不等于「服务起过」**：投影被系统回收、重建失败、
     * 或这次会话从未出过帧时都算不可用，从而让新对话能重新发起授权而不是空转。
     */
    val isCapturing: Boolean get() = ScreenCaptureService.isActive

    /** 采集不可用的原因；返回 null 表示当前可用。用于把「没开过」和「已失效」分开提示。 */
    fun unavailableReason(): CaptureUnavailable? {
        val pending = _consentRequest.value != null
        val snapshot = ScreenCaptureService.snapshot(consentRequested = pending)
        if (ScreenCaptureSessionPolicy.isSessionUsable(snapshot)) return null
        return when {
            // 曾授权又失效排在「弹窗正在等」之前：用户看得懂的行动指令比「正在等确认」更有用，
            // 而模型拿到的措辞也不会掩盖真实原因（自己已经授权过、是被系统收回了）。
            ScreenCaptureSessionPolicy.hadPriorAuthorization(snapshot) -> CaptureUnavailable.EXPIRED
            pending -> CaptureUnavailable.PENDING_CONSENT
            else -> CaptureUnavailable.NEVER_AUTHORIZED
        }
    }

    fun requestConsent() {
        // 每次都发一个新的请求对象：旧实现用 Boolean，上一个对话残留的 true
        // 会让新对话的授权请求不再触发弹窗，用户根本看不到要他点什么。
        _consentRequest.value = CaptureConsentRequest(
            id = requestSeq.incrementAndGet(),
            expired = ScreenCaptureSessionPolicy.hadPriorAuthorization(
                ScreenCaptureService.snapshot()
            )
        )
    }

    fun dismissRequest() {
        _consentRequest.value = null
    }

    /**
     * 工具执行前的采集门禁。可用返回 null；不可用则发起授权请求并给出对应错误串。
     *
     * 「已失效」与「未开启」必须分开说：前者用户以为自己在设置里漏开了开关，
     * 实际只需在弹窗里重新点一次同意，而且同意之后所有对话共用同一个会话。
     */
    fun captureGateError(): String? {
        val reason = unavailableReason() ?: return null
        // 只问一次：弹窗还挂着时不再重复推，否则用户正看着的对话框会被重置。
        if (_consentRequest.value == null) requestConsent()
        return captureErrorText(reason)
    }

    /**
     * 当前不可用原因的措辞，**不再重复发起授权请求**。用于取帧落空、以及 `awaitConsent`
     * 等待超时之后——那时弹窗已经问过一轮，再推一次只会把用户正看着的弹窗重置。
     * 会话仍可用时给出的是「画面静止、带 wait_ms 重试」。
     */
    fun captureStatusError(): String = captureErrorText(unavailableReason())

    private fun captureErrorText(reason: CaptureUnavailable?): String = when (reason) {
        CaptureUnavailable.EXPIRED -> toolError(
            ToolErrorCode.SCREEN_CAPTURE_EXPIRED,
            "屏幕共享授权已失效（系统回收了之前建立的投影），已向用户重新请求授权",
            "suggestion" to "告诉用户屏幕共享不是每个对话单独授权，之前那次已被系统收回，" +
                "请在弹窗里重新点「开始捕获」；同意后所有对话共用同一个采集会话。授权前不要继续盲操作"
        )
        CaptureUnavailable.PENDING_CONSENT -> toolError(
            ToolErrorCode.SCREEN_CAPTURE_DISABLED,
            "屏幕共享授权弹窗已展示，正在等待用户确认",
            "suggestion" to "提醒用户在弹窗中点「开始捕获」（灵记在后台时弹窗不可见，需要先回到灵记），完成后重试本工具"
        )
        CaptureUnavailable.NEVER_AUTHORIZED -> toolError(
            ToolErrorCode.SCREEN_CAPTURE_DISABLED,
            "屏幕捕获未开启，已向用户弹出授权请求",
            "suggestion" to "请用户在弹窗中允许屏幕捕获，授权完成后重试本工具"
        )
        null -> toolError(
            ToolErrorCode.EXECUTION_FAILED,
            "未取到屏幕画面：这次投影还没送出过任何一帧，也没有可复用的上一帧",
            "suggestion" to "带 wait_ms 等界面刷新后重试一次；仍取不到就改用 get_screen 读控件树，" +
                "并提示用户屏幕共享虽然还挂着但已不送帧，需要在弹窗里重新授权"
        )
    }

    /**
     * 信息岛：手机操作前的授权等待。
     * 弹出授权说明后轮询屏幕捕获是否已开启，避免工具/工作流在用户还没点「开始」时
     * 就判定失败并继续盲操作。超时未授权返回 false，由调用方给出明确提示。
     *
     * `isCapturing` 现在反映会话真实可用性：上一个对话留下的僵尸会话会走到这里
     * 重新发起授权，用户点完后由服务接管重建。
     */
    suspend fun awaitConsent(timeoutMs: Long = CONSENT_TIMEOUT_MS): Boolean {
        if (isCapturing) return true
        // 弹窗已经在等就不要再推一次，只等结果
        if (_consentRequest.value == null) requestConsent()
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

    /**
     * 截图前临时收起全局运行岛（含标注层），避免悬浮窗被一并录进画面。
     * 屏幕静止时服务回传上一帧并标 `fromCache`，不再把它当成失败。
     */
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
            val frame = overlayController.withSuppressed(SuppressReason.ScreenCapture) { block() }
                ?: return onFrameMiss()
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

    /**
     * 取不到帧时让会话自愈：服务已按空帧次数判定投影是否真的还活着，
     * 一旦失效就立刻发起重新授权。旧实现只返回 null，工具层报「稍后重试」，
     * 用户和模型都以为等一下就好，实际是旧会话已经死了却没人替换它。
     */
    private fun onFrameMiss(): CapturedFrame? {
        if (_consentRequest.value != null) return null
        when (unavailableReason()) {
            CaptureUnavailable.EXPIRED, CaptureUnavailable.NEVER_AUTHORIZED -> requestConsent()
            else -> Unit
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
