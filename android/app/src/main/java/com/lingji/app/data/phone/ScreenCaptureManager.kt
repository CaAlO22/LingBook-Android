package com.lingji.app.data.phone

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.util.Log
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
 * 一次屏幕共享授权请求。`id` 递增，保证上一个对话残留的请求不会把新对话的弹窗吞掉。
 *
 * `interrupted` 与 `failure` 是给 UI 的归因信息：用户刚点完「开始共享」，系统那条投屏通知
 * 就消失了，此时把弹窗标题写成「屏幕捕获未开启」只会让人一头雾水（我明明点了），
 * 必须说清「这次同意没生效」并给出「再点一次」的恢复入口。
 */
data class CaptureConsentRequest(
    val id: Long,
    /** true 表示用户曾经授权过、现在已失效，需要「重新」授权；false 是首次开启。 */
    val expired: Boolean,
    /** true 表示上一轮授权在成功后很快被中断（或没建成），这次是重试。 */
    val interrupted: Boolean = false,
    /** 中断原因，只用于措辞细化与现场日志。 */
    val failure: ScreenCaptureConsentPolicy.FailureKind? = null
)

/** 采集不可用的原因，决定给模型和用户的提示措辞。 */
enum class CaptureUnavailable {
    /** 从没开过屏幕共享。 */
    NEVER_AUTHORIZED,

    /** 开过但已失效（系统回收了投影 / 重建失败 / 会话从未出过帧），必须重新授权。 */
    EXPIRED,

    /** 授权弹窗已经发起，正在等用户点。 */
    PENDING_CONSENT,

    /**
     * 用户已经点了「开始共享」，但投影在几秒内被停 / 会话没能建立。
     * 与 [EXPIRED] 的区别很重要：这不是「用久了被收回」，是这次授权本身没落地。
     */
    AUTHORIZATION_INTERRUPTED,

    /** 用户刚刚在授权弹窗里点了取消，短期内不再重复弹，避免变成催命弹窗。 */
    USER_DECLINED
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
     * 本轮授权的三个时刻：弹窗发起、用户点完同意回来、用户取消。
     * 「结算中」与「用户还没点」必须有时刻可查，否则 [awaitConsent] 只能靠 `isCapturing`
     * 猜——一猜错就在用户刚点完同意时又推一次弹窗并空转 60 秒，这就是「卡在等待授权」。
     */
    @Volatile
    private var requestedAtMs: Long? = null

    @Volatile
    private var answeredAtMs: Long? = null

    @Volatile
    private var declinedAtMs: Long? = null

    /** 最近一次「这轮授权确定没成」的归类与时刻，决定对用户怎么解释这次中断。 */
    @Volatile
    private var lastFailure: ScreenCaptureConsentPolicy.FailureKind? = null

    @Volatile
    private var failureAtMs: Long? = null

    /** 结算期主动取帧时置位：取不到帧由等待策略归类，不要顺手再推一次授权弹窗。 */
    private val probing = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 结算期主动取一帧：既验证「镜像真的在送帧」，也让首帧立刻可用于坐标换算。
     * 落空时不触发 [onFrameMiss] 的重新授权——那一刻还在等系统把会话建好，
     * 该不该判失败由 [ScreenCaptureConsentPolicy] 统一决定。
     */
    private suspend fun probeFrame(): Boolean {
        probing.set(true)
        val frame = try {
            captureValid { ScreenCaptureService.capture() }
        } finally {
            probing.set(false)
        }
        return frame != null
    }


    /**
     * 采集是否可用。**不等于「服务起过」**：投影被系统回收、重建失败、
     * 或这次会话从未出过帧时都算不可用，从而让新对话能重新发起授权而不是空转。
     */
    val isCapturing: Boolean get() = ScreenCaptureService.isActive

    /** 采集不可用的原因；返回 null 表示当前可用。用于把「没开过」和「已失效」分开提示。 */
    fun unavailableReason(): CaptureUnavailable? {
        val pending = _consentRequest.value != null
        val snapshot = ScreenCaptureService.snapshot(consentRequested = pending)
        if (ScreenCaptureSessionPolicy.isSessionUsable(snapshot)) {
            // 会话可用就说明这轮授权已经落地：把等待痕迹清掉，
            // 之后的失败/取消判定才不会被几小时前的旧时刻干扰。
            onAttemptSucceeded()
            return null
        }
        val now = System.currentTimeMillis()
        val failure = lastFailure
        return when {
            // 刚点完同意就断，排在「已失效」之前：这不是用久了被收回，而是这次授权没落地。
            // 只有窗口期内才算，超时后回到常规「已失效」口径，免得一句旧失败一直挡着新状态。
            failure != null &&
                ScreenCaptureConsentPolicy.isFailureFresh(failureAtMs ?: 0L, now) ->
                CaptureUnavailable.AUTHORIZATION_INTERRUPTED

            // 用户已点同意、系统正在把会话建起来：这既不是「还没点」也不是「已失效」。
            // 少了这一档，紧跟着的第二次工具调用会把它报成 EXPIRED 并再弹一次窗。
            answeredAtMs?.let { now - it < ScreenCaptureConsentPolicy.SETTLE_WINDOW_MS } == true ->
                CaptureUnavailable.PENDING_CONSENT

            // 用户刚点了取消，短期就照实说，不要伪装成「正在等确认」让模型继续空等。
            declinedAtMs?.let { now - it < DECLINE_COOLDOWN_MS } == true -> CaptureUnavailable.USER_DECLINED

            // 曾授权又失效排在「弹窗正在等」之前：用户看得懂的行动指令比「正在等确认」更有用，
            // 而模型拿到的措辞也不会掩盖真实原因（自己已经授权过、是被系统收回了）。
            ScreenCaptureSessionPolicy.hadPriorAuthorization(snapshot) -> CaptureUnavailable.EXPIRED
            pending -> CaptureUnavailable.PENDING_CONSENT
            else -> CaptureUnavailable.NEVER_AUTHORIZED
        }
    }

    /**
     * 弹出授权说明。带 `failure` 时是「上一轮没成、请再点一次」的重试弹窗，
     * UI 与工具措辞都据此换成明确说明中断原因的版本。
     */
    fun requestConsent(failure: ScreenCaptureConsentPolicy.FailureKind? = null) {
        // 每次都发一个新的请求对象：旧实现用 Boolean，上一个对话残留的 true
        // 会让新对话的授权请求不再触发弹窗，用户根本看不到要他点什么。
        requestedAtMs = System.currentTimeMillis()
        answeredAtMs = null
        declinedAtMs = null
        _consentRequest.value = CaptureConsentRequest(
            id = requestSeq.incrementAndGet(),
            expired = ScreenCaptureSessionPolicy.hadPriorAuthorization(
                ScreenCaptureService.snapshot()
            ),
            interrupted = failure != null,
            failure = failure
        )
    }

    /** 弹窗关闭：用户取消或按返回。记下时刻，短期内不再重复弹。 */
    fun dismissRequest() {
        declinedAtMs = System.currentTimeMillis()
        requestedAtMs = null
        answeredAtMs = null
        _consentRequest.value = null
    }

    /** 这轮授权有了结果（成功带回），弹窗职责结束——注意这与「用户取消」是两回事。 */
    private fun clearRequest() {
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
        // 只问一次：弹窗还挂着、正在结算、或用户刚取消过时不再重复推，
        // 否则用户正看着的对话框会被重置，甚至变成刚点完同意又弹一次。
        if (reason != CaptureUnavailable.PENDING_CONSENT &&
            reason != CaptureUnavailable.USER_DECLINED &&
            _consentRequest.value == null
        ) {
            requestConsent(lastFailureIfFresh())
        }
        return captureErrorText(reason)
    }

    /** 仍在窗口期内的上一轮失败原因，用来把重试弹窗写成「刚才那次被中断」而不是「未开启」。 */
    private fun lastFailureIfFresh(): ScreenCaptureConsentPolicy.FailureKind? {
        val failure = lastFailure ?: return null
        return if (ScreenCaptureConsentPolicy.isFailureFresh(failureAtMs ?: 0L, System.currentTimeMillis())) {
            failure
        } else {
            null
        }
    }

    /**
     * 当前不可用原因的措辞，**不再重复发起授权请求**。用于取帧落空、以及 `awaitConsent`
     * 等待超时之后——那时弹窗已经问过一轮，再推一次只会把用户正看着的弹窗重置。
     * 会话仍可用时给出的是「画面静止、带 wait_ms 重试」。
     */
    fun captureStatusError(): String = captureErrorText(unavailableReason())

    private fun captureErrorText(reason: CaptureUnavailable?): String = when (reason) {
        CaptureUnavailable.AUTHORIZATION_INTERRUPTED -> toolError(
            ToolErrorCode.SCREEN_CAPTURE_INTERRUPTED,
            "屏幕共享授权成功后采集会话没能保持（${captureInterruptDetail(lastFailure)}），已重新向用户请求授权",
            "interrupt_reason" to (lastFailure?.name ?: "UNKNOWN"),
            "suggestion" to "告诉用户刚才那次「开始捕获」没有生效、系统在共享开始后立刻把它停了，" +
                "请在弹窗里再点一次「开始捕获」；在会话恢复前不要盲操作，也不要反复调用本工具"
        )
        CaptureUnavailable.USER_DECLINED -> toolError(
            ToolErrorCode.SCREEN_CAPTURE_DISABLED,
            "用户刚刚取消了屏幕共享授权",
            "suggestion" to "先向用户确认是否愿意开启手机操作能力，不要连续弹窗催促；" +
                "用户同意后再重试本工具，或改用不依赖屏幕画面的方式"
        )
        CaptureUnavailable.EXPIRED -> toolError(
            ToolErrorCode.SCREEN_CAPTURE_EXPIRED,
            "屏幕共享授权已失效（系统回收了之前建立的投影），已向用户重新请求授权",
            "suggestion" to "告诉用户屏幕共享不是每个对话单独授权，之前那次已被系统收回，" +
                "请在弹窗里重新点「开始捕获」；同意后所有对话共用同一个采集会话。授权前不要继续盲操作"
        )
        CaptureUnavailable.PENDING_CONSENT -> toolError(
            ToolErrorCode.SCREEN_CAPTURE_DISABLED,
            "屏幕共享正在生效中：授权弹窗可能还在等用户点，或用户刚点完「开始捕获」、系统正在建立采集会话",
            "suggestion" to "不要重复要求授权（连着弹窗只会把用户正看着的说明框重置）；" +
                "提醒用户回到灵记点「开始捕获」，稍后带 wait_ms 重试本工具。" +
                "灵记在后台时授权弹窗不可见，需要先回到灵记"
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

    /** 中断原因的可读细节，进工具错误串和现场日志，让「为什么没成」可归因。 */
    private fun captureInterruptDetail(failure: ScreenCaptureConsentPolicy.FailureKind?): String =
        when (failure) {
            ScreenCaptureConsentPolicy.FailureKind.PROJECTION_STOPPED_IMMEDIATELY ->
                "投影建立后不足 ${ScreenCaptureConsentPolicy.IMMEDIATE_STOP_MS / 1000} 秒即被系统停止"
            ScreenCaptureConsentPolicy.FailureKind.PROJECTION_STOPPED -> "投影被系统停止"
            ScreenCaptureConsentPolicy.FailureKind.START_FAILED -> "创建虚拟屏或重建时抛异常"
            ScreenCaptureConsentPolicy.FailureKind.TOKEN_REJECTED -> "系统没有接受这次授权结果（getMediaProjection 返回空）"
            ScreenCaptureConsentPolicy.FailureKind.TOKEN_REUSED -> "同一份授权结果被重复使用，前一个投影随之失效"
            ScreenCaptureConsentPolicy.FailureKind.NO_FRAMES -> "会话挂着但一次帧都没探到"
            ScreenCaptureConsentPolicy.FailureKind.FGS_FAILED -> "前台服务没能以 mediaProjection 类型启动"
            ScreenCaptureConsentPolicy.FailureKind.TIMED_OUT -> "点完同意后采集会话始终没有建立"
            else -> "原因未明"
        }

    /**
     * 手机操作前的授权等待（[ScreenCaptureConsentPolicy] 驱动）。
     *
     * 旧实现只有 `isCapturing` 一个信号：用户点完「开始共享」后若会话没起来，这里会认为
     * 「用户还没点」，**立刻又推一次授权弹窗并空转 60 秒**——正是「卡在等待授权」的成因，
     * 而且把真实失败压成了一句超时。现在按阶段处理：
     *
     * 1) 弹窗在等用户：只等，绝不重复推。
     * 2) 用户已同意、正在结算：**不再推弹窗**，过一会儿主动探一帧（只看标志位会把
     *    「建好却一帧不来的会话」误判成成功，通知栏挂着但读不到屏就是这种）。
     * 3) 确定失败：记因，并推一个写明中断原因的重试弹窗——
     *    恢复路径交回用户手里，而不是让 UI 永久停在「等待授权」。
     *
     * @return true 表示采集会话确认可用；false 表示本轮已明确失败并已向用户说明
     */
    suspend fun awaitConsent(timeoutMs: Long = CONSENT_TIMEOUT_MS): Boolean {
        if (isCapturing) return true
        val deadline = System.currentTimeMillis() + timeoutMs
        var probeDone = false
        var probeFailed = false
        while (System.currentTimeMillis() < deadline) {
            val signal = ScreenCaptureService.stopSignal()
            val attempt = ScreenCaptureConsentPolicy.Attempt(
                nowMs = System.currentTimeMillis(),
                requestedAtMs = requestedAtMs,
                answeredAtMs = answeredAtMs,
                sessionUsable = isCapturing,
                stopKind = signal.stopKind,
                stoppedAtMs = signal.stoppedAtMs,
                projectionAliveMs = signal.projectionAliveMs,
                everProducedFrame = signal.everProducedFrame,
                probeDone = probeDone,
                frameProbeFailed = probeFailed,
                recorderAttached = signal.recorderAttached
            )
            val decision = ScreenCaptureConsentPolicy.decide(attempt)
            when (decision.stage) {
                ScreenCaptureConsentPolicy.AttemptStage.WORKING -> {
                    onAttemptSucceeded()
                    return true
                }
                ScreenCaptureConsentPolicy.AttemptStage.FAILED -> {
                    onAttemptFailed(attempt, decision.failure)
                    return false
                }
                ScreenCaptureConsentPolicy.AttemptStage.SETTLING ->
                    if (decision.shouldProbe) {
                        probeDone = true
                        probeFailed = !probeFrame()
                    }
                // 用户还在系统弹窗前：不打扰，只等
                ScreenCaptureConsentPolicy.AttemptStage.AWAITING_USER ->
                    if (_consentRequest.value == null) requestConsent(lastFailureIfFresh())
                // 从没发起过（或上一轮已收尾）：发起一次，之后只看结果
                ScreenCaptureConsentPolicy.AttemptStage.NOT_REQUESTED ->
                    if (_consentRequest.value == null) requestConsent(lastFailureIfFresh())
            }
            delay(CONSENT_POLL_MS)
        }
        // 用户始终没点：弹窗还挂着，措辞继续是「正在等确认」——
        // 把「没来得及点」报成「授权被中断」会误导用户去点第二次。
        if (answeredAtMs == null) return isCapturing
        // 点了同意但整轮都没等到确定信号：按超时明确失败，给出可点的重试入口，
        // 而不是静默返回 false 让上层以为「用户还没点」。
        if (isCapturing) return true
        val signal = ScreenCaptureService.stopSignal()
        onAttemptFailed(
            ScreenCaptureConsentPolicy.Attempt(
                nowMs = System.currentTimeMillis(),
                requestedAtMs = requestedAtMs,
                answeredAtMs = answeredAtMs,
                sessionUsable = false,
                stopKind = signal.stopKind,
                stoppedAtMs = signal.stoppedAtMs,
                projectionAliveMs = signal.projectionAliveMs,
                everProducedFrame = signal.everProducedFrame,
                recorderAttached = signal.recorderAttached
            ),
            ScreenCaptureConsentPolicy.FailureKind.TIMED_OUT
        )
        return false
    }

    /** 这轮授权真用上了：清掉失败与取消记录，之后的措辞回到常规状态。 */
    private fun onAttemptSucceeded() {
        lastFailure = null
        failureAtMs = null
        declinedAtMs = null
        answeredAtMs = null
        requestedAtMs = null
        if (_consentRequest.value != null) clearRequest()
    }

    /**
     * 本轮授权确定没成：留证、写明原因，然后推一个重新授权弹窗。
     * 这一步是「失败可见 + 可恢复」的落点——UI 不会继续停在等待授权。
     */
    private fun onAttemptFailed(
        attempt: ScreenCaptureConsentPolicy.Attempt,
        failure: ScreenCaptureConsentPolicy.FailureKind
    ) {
        val now = System.currentTimeMillis()
        lastFailure = failure
        failureAtMs = now
        answeredAtMs = null
        requestedAtMs = null
        Log.w(TAG_CONSENT, "authorization failed reason=$failure ${captureInterruptDetail(failure)}")
        PointerTrace.log {
            "consent-failed reason=$failure aliveMs=${attempt.projectionAliveMs} " +
                "stopKind=${attempt.stopKind} recorder=${attempt.recorderAttached}"
        }
        // 统一采集链路之后这里**不再有任何让录制的动作**：录制只是同一条帧源的订阅者，
        // 建不了第二条显示，也就不可能再把这次授权搞失败。attempt.recorderAttached 只留作日志。
        requestConsent(failure)
    }

    fun consentIntent(): Intent {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        return mpm.createScreenCaptureIntent()
    }

    /**
     * 用户从系统授权弹窗回来（点了同意）。
     *
     * 必须在 `dismissRequest()` 之前把「已回答」的时刻记下来：`awaitConsent` 靠它区分
     * 「正在结算」与「用户还没点」，否则就会在用户刚同意完时又弹一次窗。
     */
    fun startCapture(resultCode: Int, data: Intent) {
        val now = System.currentTimeMillis()
        answeredAtMs = now
        if (requestedAtMs == null) requestedAtMs = now
        declinedAtMs = null
        lastFailure = null
        failureAtMs = null
        clearRequest()
        ScreenCaptureService.start(context, resultCode, data)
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
     *
     * 结算期探针（[probeFrame]）落空不算证据：那一刻会话本来就在建，
     * 由 `awaitConsent` 统一归类，这里不抢着弹窗。
     */
    private fun onFrameMiss(): CapturedFrame? {
        if (probing.get()) return null
        if (_consentRequest.value != null) return null
        when (unavailableReason()) {
            CaptureUnavailable.EXPIRED, CaptureUnavailable.NEVER_AUTHORIZED -> requestConsent(lastFailureIfFresh())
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

        /** 用户点了取消后，这段时间内不再重复弹窗催他。 */
        const val DECLINE_COOLDOWN_MS = 15_000L

        const val TAG_CONSENT = "LingjiCaptureConsent"
    }
}
