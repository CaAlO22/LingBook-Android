package com.lingji.app.data.phone

/**
 * 一次采集会话收尾的原因。由 [ScreenCaptureService] 记录，纯数据以便策略层归类。
 *
 * 之所以要区分这些：用户在系统弹窗里点了「开始共享」之后通知立刻消失，可能是系统停的投影，
 * 也可能是我们自己哪条失败路径把它拆了（建 VirtualDisplay 抛异常、前台服务起不来、
 * 同一个 token 被二次使用顶掉前一个投影）。以前这些全都被对外报成同一句
 * 「屏幕共享授权已失效」，于是谁也不知道该修哪一条，UI 只能一直停在「等待授权」。
 */
enum class CaptureStopKind {
    /** 还没有过收尾记录 */
    NONE,

    /** MediaProjection.Callback.onStop 回来了：系统侧把这个投影停了 */
    SYSTEM_STOP,

    /** 我们主动释放（服务销毁 / 用户点「停止」 / 接管前拆旧会话）——不是故障 */
    RELEASED_BY_US,

    /** 建会话过程中抛异常（createVirtualDisplay / resize / setSurface 等） */
    START_FAILED,

    /** MediaProjectionManager.getMediaProjection 返回 null：这次授权结果没被系统接受 */
    TOKEN_REJECTED,

    /** 同一份授权结果被重复投递：token 只能用一次，第二次会让前一个投影立刻失效 */
    TOKEN_REUSED,

    /** 前台服务起不来（Android 14+ 的 mediaProjection 类型约束、通知渠道被拒等） */
    FOREGROUND_SERVICE_FAILED,

    /** 投影没被系统停，但重绑探针一次帧都没探到：送帧通路已死 */
    FRAME_STARVED
}

/**
 * 「授权 → 会话真的可用」这段路的判定。
 *
 * 要解决的是这条现场反馈：**刚点完「开始共享」，系统的屏幕共享通知就消失了，灵记卡在等待授权**。
 * 旧逻辑只有两个状态——`isCapturing` 真/假，于是用户点完同意之后：
 * 1) 会话没起来 → `awaitConsent` 认为「用户还没点」，**立刻又推一次授权弹窗并空转 60 秒**，
 *    这就是「卡在等待授权」；
 * 2) 到底是谁把投影拆了的、什么时候拆的，全被压成一句「授权已失效」，无从修起。
 *
 * 这里把这段路显式建模成 `AWAITING_USER → SETTLING → WORKING | FAILED(kind)`，
 * 并规定「结算窗口内绝不重复打扰用户」「只有确定失败才重新发起授权」。
 * 纯 JVM、不碰 Android API，失败归类与是否重推弹窗都能单测覆盖。
 */
object ScreenCaptureConsentPolicy {

    /**
     * 用户点完同意后，留给系统把会话建好、第一帧送来的时间。
     * 超过它还没有任何确定信号，就按「这次授权没成」处理，不再无限等。
     */
    const val SETTLE_WINDOW_MS = 6_000L

    /**
     * 投影从建立到被停活不到这么久，就算「授权刚到手就被中断」。
     * 这类失败和用户中途关掉共享、或系统几十分钟后回收是两回事，措辞与处置都不同。
     */
    const val IMMEDIATE_STOP_MS = 5_000L

    /** 结算窗口里先等这么久再主动取帧探针：太早取只会撞上一切都还没就绪的空档。 */
    const val PROBE_AFTER_MS = 1_200L

    /** 一次确定的授权失败在多长时间内仍然解释对外状态（超过后回到常规「已失效」口径）。 */
    const val FAILURE_FRESH_MS = 90_000L

    /** 授权请求所处阶段。 */
    enum class AttemptStage {
        /** 还没发起过授权 */
        NOT_REQUESTED,

        /** 弹窗挂着，用户还没回来 */
        AWAITING_USER,

        /** 用户已同意，正在等系统把会话建起来 / 第一帧送来 */
        SETTLING,

        /** 会话可用 */
        WORKING,

        /** 这次授权确定没成 */
        FAILED
    }

    /** 失败归类，决定给模型和用户的措辞。 */
    enum class FailureKind {
        NONE,

        /** 授权成功后几秒内投影就被停：典型是 ROM 后台管控、被别的投屏挤掉、或同 token 二次使用 */
        PROJECTION_STOPPED_IMMEDIATELY,

        /** 投影曾正常活着，之后被系统回收 */
        PROJECTION_STOPPED,

        /** 建会话时抛异常 */
        START_FAILED,

        /** 授权结果不被接受（getMediaProjection 返回 null） */
        TOKEN_REJECTED,

        /** 同一份授权结果重复投递 */
        TOKEN_REUSED,

        /** 会话没有报错，但一帧都没探到 */
        NO_FRAMES,

        /** 前台服务没能起来 */
        FGS_FAILED,

        /** 用户在窗口内没点，或点了却始终没建起会话 */
        TIMED_OUT
    }

    /**
     * @param nowMs 当前时刻
     * @param requestedAtMs 授权弹窗发起时刻；null 表示没发起过
     * @param answeredAtMs 用户从系统授权弹窗回来的时刻（成功带回结果才算）；null 表示还在等用户
     * @param sessionUsable 会话此刻是否真的可用（[ScreenCaptureSessionPolicy.isSessionUsable]）
     * @param stopKind 最近一次会话收尾原因
     * @param stoppedAtMs 最近一次会话收尾时刻
     * @param projectionAliveMs 最近那个投影从建立到停止活了多久；-1 表示无记录
     * @param everProducedFrame 本次授权之后是否真出过帧
     * @param probeDone 结算窗口内是否已经主动取过一次帧
     * @param frameProbeFailed 那次主动取帧是否落空
     * @param recorderAttached 收尾那一刻帧源上有没有同时挂着「设备操作录制」。**只用于日志留证**：
     *   统一采集链路之后录制只是同一条帧源的订阅者、建不了第二条显示，因此它不再参与任何判定
     */
    data class Attempt(
        val nowMs: Long = 0L,
        val requestedAtMs: Long? = null,
        val answeredAtMs: Long? = null,
        val sessionUsable: Boolean = false,
        val stopKind: CaptureStopKind = CaptureStopKind.NONE,
        val stoppedAtMs: Long? = null,
        val projectionAliveMs: Long = -1L,
        val everProducedFrame: Boolean = false,
        val probeDone: Boolean = false,
        val frameProbeFailed: Boolean = false,
        val recorderAttached: Boolean = false
    )

    /**
     * @param stage 当前阶段
     * @param failure 失败归类（仅 [AttemptStage.FAILED] 有意义）
     * @param keepWaiting 是否继续等（**期间不得再推弹窗**，否则就是「卡在等待授权」）
     * @param shouldReprompt 是否该重新发起授权（只有确定失败才重推，给用户可恢复路径）
     * @param shouldProbe 是否该主动取一帧——只看标志位会把「建好但一帧不来的会话」判成成功
     */
    data class Decision(
        val stage: AttemptStage,
        val failure: FailureKind = FailureKind.NONE,
        val keepWaiting: Boolean = false,
        val shouldReprompt: Boolean = false,
        val shouldProbe: Boolean = false
    )

    /**
     * 收尾原因只有发生在「用户这次同意之后」才算本次授权的失败依据：
     * 上一个会话遗留的停止记录会把新一次正常等待误判成失败。
     */
    private fun freshStopKind(attempt: Attempt): CaptureStopKind {
        val answered = attempt.answeredAtMs ?: return CaptureStopKind.NONE
        val stopped = attempt.stoppedAtMs ?: return CaptureStopKind.NONE
        return if (stopped >= answered) attempt.stopKind else CaptureStopKind.NONE
    }

    /** 把「会话不可用 + 服务侧记录」归成一种可说明的失败。 */
    fun classifyFailure(attempt: Attempt): FailureKind {
        if (attempt.sessionUsable) return FailureKind.NONE
        val answered = attempt.answeredAtMs ?: return FailureKind.NONE
        val age = attempt.nowMs - answered
        return when (val kind = freshStopKind(attempt)) {
            CaptureStopKind.TOKEN_REUSED -> FailureKind.TOKEN_REUSED
            CaptureStopKind.TOKEN_REJECTED -> FailureKind.TOKEN_REJECTED
            CaptureStopKind.FOREGROUND_SERVICE_FAILED -> FailureKind.FGS_FAILED
            CaptureStopKind.START_FAILED -> FailureKind.START_FAILED
            CaptureStopKind.FRAME_STARVED -> FailureKind.NO_FRAMES
            CaptureStopKind.SYSTEM_STOP ->
                // 活不过一个结算窗口就被停：授权刚到手就被中断，不是「用久了被回收」
                if (attempt.projectionAliveMs in 0 until IMMEDIATE_STOP_MS) {
                    FailureKind.PROJECTION_STOPPED_IMMEDIATELY
                } else {
                    FailureKind.PROJECTION_STOPPED
                }

            CaptureStopKind.RELEASED_BY_US, CaptureStopKind.NONE ->
                // 没有明确失败信号：等到结算窗口用尽才算超时/无帧，期间保持「正在建立」，
                // 免得把系统正常的建会话延时当成失败去反复弹窗。
                if (age < SETTLE_WINDOW_MS) {
                    FailureKind.NONE
                } else if (attempt.probeDone && attempt.frameProbeFailed && !attempt.everProducedFrame) {
                    FailureKind.NO_FRAMES
                } else {
                    FailureKind.TIMED_OUT
                }
        }
    }

    /** 这次授权现在该等什么、该不该再打扰用户。 */
    fun decide(attempt: Attempt): Decision {
        if (attempt.requestedAtMs == null && attempt.answeredAtMs == null) {
            return Decision(AttemptStage.NOT_REQUESTED, keepWaiting = false)
        }
        if (attempt.sessionUsable) {
            val answered = attempt.answeredAtMs
            val age = answered?.let { attempt.nowMs - it } ?: Long.MAX_VALUE
            // 会话标志位都对了、但一帧都还没来过，而且离用户点同意才几秒：先探一帧再报成功。
            // 少了这一步，「通知栏挂着但读不到屏」会被当成授权完成，下一句工具调用就是取不到画面。
            val settlingWithoutProof = answered != null && !attempt.everProducedFrame &&
                age < SETTLE_WINDOW_MS
            if (!settlingWithoutProof) return Decision(AttemptStage.WORKING)
            return Decision(
                stage = AttemptStage.SETTLING,
                keepWaiting = true,
                shouldProbe = !attempt.probeDone && age >= PROBE_AFTER_MS
            )
        }
        val answered = attempt.answeredAtMs
            ?: return Decision(AttemptStage.AWAITING_USER, keepWaiting = true)
        val failure = classifyFailure(attempt)
        if (failure != FailureKind.NONE) {
            return Decision(AttemptStage.FAILED, failure, shouldReprompt = true)
        }
        val age = attempt.nowMs - answered
        return Decision(
            stage = AttemptStage.SETTLING,
            keepWaiting = true,
            shouldProbe = !attempt.probeDone && age >= PROBE_AFTER_MS
        )
    }

    /** 一次确定的失败在多长时间内仍然作为对外措辞的依据。 */
    fun isFailureFresh(failedAtMs: Long, nowMs: Long): Boolean =
        failedAtMs > 0L && nowMs - failedAtMs < FAILURE_FRESH_MS
}

/**
 * [ScreenCaptureService.stopSignal] 的载体：服务侧关于「上一次会话是怎么收尾的」的事实，
 * 由 [ScreenCaptureManager] 填进 [ScreenCaptureConsentPolicy.Attempt] 参与判定。
 */
data class CaptureStopSignal(
    val stopKind: CaptureStopKind = CaptureStopKind.NONE,
    val stoppedAtMs: Long? = null,
    val projectionAliveMs: Long = -1L,
    /** 收尾那一刻帧源上挂没挂录制；只进日志，不影响判定（见 [Attempt.recorderAttached]）。 */
    val recorderAttached: Boolean = false,
    val everProducedFrame: Boolean = false,
    /**
     * 会话收尾的**动因**（`user-stop` / `screen-read-off` / `takeover` / …）。
     * [CaptureAvailabilityPolicy.closeSource] 用它区分「用户自己关的」与「系统收回去的」：
     * 前者不再自动弹授权窗，后者才允许在预算内再问一次。
     */
    val closeReason: String = ""
)
