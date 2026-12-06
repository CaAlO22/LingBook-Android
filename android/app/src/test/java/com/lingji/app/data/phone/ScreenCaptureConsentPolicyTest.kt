package com.lingji.app.data.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.lingji.app.data.phone.ScreenCaptureConsentPolicy.Attempt
import com.lingji.app.data.phone.ScreenCaptureConsentPolicy.AttemptStage
import com.lingji.app.data.phone.ScreenCaptureConsentPolicy.FailureKind

/**
 * 「刚点完开始共享，系统投屏通知就消失，灵记卡在等待授权」这条链路的判定回归。
 *
 * 要守住的性质只有两条：
 * 1) **不重复打扰**：用户点完同意之后的结算期，绝不因为「会话还没可用」就再推一次弹窗；
 * 2) **失败可见且可恢复**：能在窗口期内分辨出是谁把投影停了（系统、我们建会话失败、
 *    token 被拒/被复用、前台服务起不来、一帧都没有），并据此给出重新授权的入口。
 */
class ScreenCaptureConsentPolicyTest {

    private val requestedAt = 1_000L
    private val answeredAt = 2_000L

    /** 用户已同意、一切尚未有结论的最初时刻。 */
    private fun settling(now: Long = answeredAt + 300L) = Attempt(
        nowMs = now,
        requestedAtMs = requestedAt,
        answeredAtMs = answeredAt
    )

    /** 还没发起过授权：什么都不做，交给调用方发起。 */
    @Test
    fun notRequested_whenNoAttemptTimestamps() {
        val decision = ScreenCaptureConsentPolicy.decide(Attempt(nowMs = 0L))

        assertEquals(AttemptStage.NOT_REQUESTED, decision.stage)
        assertFalse(decision.keepWaiting)
        assertFalse(decision.shouldReprompt)
    }

    /** 弹窗还挂在用户面前：只等，既不算失败也不重推。 */
    @Test
    fun awaitingUser_doesNotFailNorReprompt() {
        val decision = ScreenCaptureConsentPolicy.decide(
            Attempt(nowMs = requestedAt + 30_000L, requestedAtMs = requestedAt)
        )

        assertEquals(AttemptStage.AWAITING_USER, decision.stage)
        assertTrue(decision.keepWaiting)
        assertFalse(decision.shouldReprompt)
    }

    /**
     * 核心回归：用户刚点完同意、会话还没可用，这段时间必须是 SETTLING，
     * 且 shouldReprompt=false。旧实现把这种状态当成「用户还没点」，于是立刻再弹一次窗
     * 并空转 60 秒——就是「卡在等待授权」。
     */
    @Test
    fun settling_neverRepromptsUser_rightAfterConsent() {
        val decision = ScreenCaptureConsentPolicy.decide(settling())

        assertEquals(AttemptStage.SETTLING, decision.stage)
        assertTrue(decision.keepWaiting)
        assertFalse(decision.shouldReprompt)
        assertFalse("太早取帧只会撞上还没就绪的空档", decision.shouldProbe)
    }

    /** 结算窗口里过了探针时机就该主动取一帧验证镜像，而不是干等标志位。 */
    @Test
    fun settling_probesFrame_afterProbeDelay() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling(now = answeredAt + ScreenCaptureConsentPolicy.PROBE_AFTER_MS)
        )

        assertEquals(AttemptStage.SETTLING, decision.stage)
        assertTrue(decision.shouldProbe)
    }

    /** 探过一次就不反复探：反复取帧会把截图链路当成廉价轮询。 */
    @Test
    fun settling_probesOnlyOnce() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling(now = answeredAt + ScreenCaptureConsentPolicy.PROBE_AFTER_MS)
                .copy(probeDone = true)
        )

        assertFalse(decision.shouldProbe)
    }

    /** 会话可用且出过帧：这才是真正的 WORKING。 */
    @Test
    fun working_requiresSessionUsable() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling().copy(sessionUsable = true, everProducedFrame = true)
        )

        assertEquals(AttemptStage.WORKING, decision.stage)
        assertFalse(decision.shouldReprompt)
    }

    /**
     * 标志位全绿但一帧没来过、且离同意才几秒：仍算结算中。
     * 直接报成功会把「通知栏挂着但读不到屏」当成授权完成，下一句工具调用就是取不到画面。
     */
    @Test
    fun usableWithoutAnyFrame_stillSettling_withinWindow() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling(now = answeredAt + 1_500L).copy(sessionUsable = true)
        )

        assertEquals(AttemptStage.SETTLING, decision.stage)
        assertTrue(decision.shouldProbe)
        assertFalse(decision.shouldReprompt)
    }

    /** 屏幕静止的健康会话过了结算窗口仍按可用处理：不能因为画面没变化就反复要授权。 */
    @Test
    fun usableWithoutFrame_becomesWorking_afterSettleWindow() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling(now = answeredAt + ScreenCaptureConsentPolicy.SETTLE_WINDOW_MS + 1L)
                .copy(sessionUsable = true)
        )

        assertEquals(AttemptStage.WORKING, decision.stage)
    }

    /** 现场主症状：授权刚到手、投影活不到几秒就被停，判成「立刻被中断」并要求重新授权。 */
    @Test
    fun failed_immediateSystemStop_afterConsent() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling(now = answeredAt + 1_500L).copy(
                stopKind = CaptureStopKind.SYSTEM_STOP,
                stoppedAtMs = answeredAt + 900L,
                projectionAliveMs = 700L
            )
        )

        assertEquals(AttemptStage.FAILED, decision.stage)
        assertEquals(FailureKind.PROJECTION_STOPPED_IMMEDIATELY, decision.failure)
        assertTrue("必须给出重新授权的入口，不能停在等待授权", decision.shouldReprompt)
        assertFalse(decision.keepWaiting)
    }

    /** 投影曾正常跑了很久才被回收：是「已失效」，不是「这次授权没落地」。 */
    @Test
    fun failed_lateSystemStop_isPlainExpiry() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling(now = answeredAt + 2_000L).copy(
                stopKind = CaptureStopKind.SYSTEM_STOP,
                stoppedAtMs = answeredAt + 1_500L,
                projectionAliveMs = 600_000L
            )
        )

        assertEquals(FailureKind.PROJECTION_STOPPED, decision.failure)
    }

    /** 上一个会话遗留的停止记录不能污染这一次等待，否则正常授权会被秒判失败。 */
    @Test
    fun staleStopSignal_beforeThisAnswer_isIgnored() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling().copy(
                stopKind = CaptureStopKind.SYSTEM_STOP,
                stoppedAtMs = answeredAt - 10_000L,
                projectionAliveMs = 300L
            )
        )

        assertEquals(AttemptStage.SETTLING, decision.stage)
        assertEquals(FailureKind.NONE, decision.failure)
    }

    /** 其余几种自伤/系统拒绝的原因各自可分辨，不再压成同一句「授权已失效」。 */
    @Test
    fun failed_mapsEachStopKindToItsOwnReason() {
        val cases = listOf(
            CaptureStopKind.TOKEN_REJECTED to FailureKind.TOKEN_REJECTED,
            CaptureStopKind.TOKEN_REUSED to FailureKind.TOKEN_REUSED,
            CaptureStopKind.FOREGROUND_SERVICE_FAILED to FailureKind.FGS_FAILED,
            CaptureStopKind.START_FAILED to FailureKind.START_FAILED,
            CaptureStopKind.FRAME_STARVED to FailureKind.NO_FRAMES
        )

        for ((kind, expected) in cases) {
            val decision = ScreenCaptureConsentPolicy.decide(
                settling(now = answeredAt + 1_500L).copy(
                    stopKind = kind,
                    stoppedAtMs = answeredAt + 1_000L
                )
            )

            assertEquals("stopKind=$kind", AttemptStage.FAILED, decision.stage)
            assertEquals("stopKind=$kind", expected, decision.failure)
            assertTrue("stopKind=$kind", decision.shouldReprompt)
        }
    }

    /** 我们主动释放（接管/停止）不是故障：结算窗口内继续等新建的会话。 */
    @Test
    fun releasedByUs_withinWindow_keepsWaiting() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling().copy(
                stopKind = CaptureStopKind.RELEASED_BY_US,
                stoppedAtMs = answeredAt + 200L
            )
        )

        assertEquals(AttemptStage.SETTLING, decision.stage)
        assertFalse(decision.shouldReprompt)
    }

    /** 什么信号都没有、结算窗口也用尽：按超时失败，给用户明确提示而不是静空转。 */
    @Test
    fun timedOut_whenNoSignalWithinSettleWindow() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling(now = answeredAt + ScreenCaptureConsentPolicy.SETTLE_WINDOW_MS + 1L)
                .copy(probeDone = true)
        )

        assertEquals(AttemptStage.FAILED, decision.stage)
        assertEquals(FailureKind.TIMED_OUT, decision.failure)
        assertTrue(decision.shouldReprompt)
    }

    /** 探针落空且从没出过帧：说「一帧都没探到」比说「超时」更贴近事实。 */
    @Test
    fun noFrames_whenProbeFailedAndSessionNeverProducedOne() {
        val decision = ScreenCaptureConsentPolicy.decide(
            settling(now = answeredAt + ScreenCaptureConsentPolicy.SETTLE_WINDOW_MS + 1L)
                .copy(probeDone = true, frameProbeFailed = true)
        )

        assertEquals(FailureKind.NO_FRAMES, decision.failure)
    }

    /** 探到过帧（即便现在不可用）就不算「一帧没有」，措辞要区分。 */
    @Test
    fun noFrames_requiresNeverProducingAnyFrame() {
        val failure = ScreenCaptureConsentPolicy.classifyFailure(
            settling(now = answeredAt + ScreenCaptureConsentPolicy.SETTLE_WINDOW_MS + 1L)
                .copy(probeDone = true, frameProbeFailed = true, everProducedFrame = true)
        )

        assertEquals(FailureKind.TIMED_OUT, failure)
    }

    /** 会话可用时永远不该给出失败归类，免得把正常画面判死。 */
    @Test
    fun usableSession_neverClassifiedAsFailure() {
        val failure = ScreenCaptureConsentPolicy.classifyFailure(
            settling().copy(
                sessionUsable = true,
                stopKind = CaptureStopKind.SYSTEM_STOP,
                stoppedAtMs = answeredAt + 100L,
                projectionAliveMs = 100L
            )
        )

        assertEquals(FailureKind.NONE, failure)
    }

    /** 中断只在一个时间窗内继续解释对外状态，过期后回到常规「已失效」口径。 */
    @Test
    fun failureFreshness_windowIsBounded() {
        val at = 10_000L

        assertTrue(ScreenCaptureConsentPolicy.isFailureFresh(at, at + 1_000L))
        assertTrue(
            ScreenCaptureConsentPolicy.isFailureFresh(
                at,
                at + ScreenCaptureConsentPolicy.FAILURE_FRESH_MS - 1L
            )
        )
        assertFalse(
            ScreenCaptureConsentPolicy.isFailureFresh(
                at,
                at + ScreenCaptureConsentPolicy.FAILURE_FRESH_MS
            )
        )
        assertFalse("没有失败记录时不能声称失败", ScreenCaptureConsentPolicy.isFailureFresh(0L, 999_999L))
    }

    /**
     * 统一采集链路之后「让录制靠边」这个概念已经不存在了，这里钉住的是**它不能再回来**：
     * 挂没挂录制都不改变一次授权的结论——录制只是同一条帧源上的第二个消费者，
     * 建不了第二条显示，也就不可能再把这次授权搞失败。
     */
    @Test
    fun recorderAttachmentNeverChangesTheVerdict() {
        val immediateStop = settling(now = answeredAt + 1_500L).copy(
            stopKind = CaptureStopKind.SYSTEM_STOP,
            stoppedAtMs = answeredAt + 900L,
            projectionAliveMs = 700L
        )
        assertEquals(
            ScreenCaptureConsentPolicy.classifyFailure(immediateStop),
            ScreenCaptureConsentPolicy.classifyFailure(immediateStop.copy(recorderAttached = true))
        )
        assertEquals(
            ScreenCaptureConsentPolicy.decide(immediateStop),
            ScreenCaptureConsentPolicy.decide(immediateStop.copy(recorderAttached = true))
        )

        val starved = settling(now = answeredAt + 7_000L).copy(
            stopKind = CaptureStopKind.FRAME_STARVED,
            stoppedAtMs = answeredAt + 6_500L,
            probeDone = true,
            frameProbeFailed = true
        )
        assertEquals(
            ScreenCaptureConsentPolicy.decide(starved),
            ScreenCaptureConsentPolicy.decide(starved.copy(recorderAttached = true))
        )
    }
}
