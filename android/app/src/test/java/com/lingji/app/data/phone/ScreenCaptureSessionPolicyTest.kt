package com.lingji.app.data.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.lingji.app.data.phone.ScreenCaptureSessionPolicy.CaptureAction

/**
 * 屏幕采集会话归属回归。
 *
 * 核心场景是「连续两个对话获取屏幕」：第一个对话授权并正常出帧后，第二个对话必须
 * 复用同一个应用级会话；而一旦第一个对话留下的投影已被系统回收，第二个对话不能再被
 * 「服务还活着」骗过去，要么用新授权接管，要么明确提示重新授权。
 */
class ScreenCaptureSessionPolicyTest {

    private val healthy = ScreenCaptureSessionPolicy.CaptureSnapshot(
        serviceRunning = true,
        projectionStopped = false,
        frameSourceReady = true,
        consecutiveMisses = 0,
        lastFrameAtMs = 1_000L
    )

    /** 会话一授权并出过帧：会话二直接复用，不应再向用户要一次授权。 */
    @Test
    fun secondConversation_reusesSession_whenFirstConversationLeftItHealthy() {
        assertTrue(ScreenCaptureSessionPolicy.isSessionUsable(healthy))
        assertEquals(CaptureAction.REUSE_SESSION, ScreenCaptureSessionPolicy.actionFor(healthy))
        assertFalse(ScreenCaptureSessionPolicy.needsReauthorization(healthy))
    }

    /** 同一应用只该有一个可用投影：会话可用时带回来的新授权 token 应当被丢弃而不是叠加。 */
    @Test
    fun freshToken_isDiscarded_whenSessionAlreadyUsable() {
        val snapshot = healthy.copy(freshTokenAvailable = true)

        assertEquals(CaptureAction.REUSE_SESSION, ScreenCaptureSessionPolicy.actionFor(snapshot))
    }

    /**
     * 回归主案：系统回收了投影但前台服务还在跑（旧实现只看服务起没起就宣称「已授权」）。
     * 此时会话二必须被判为不可用，并且要拆掉这个占位的僵尸会话后重新问用户。
     */
    @Test
    fun zombieSession_fromPreviousConversation_isNotTreatedAsAuthorized() {
        val zombie = healthy.copy(projectionStopped = true, lastFrameAtMs = null)

        assertFalse(ScreenCaptureSessionPolicy.isSessionUsable(zombie))
        assertEquals(CaptureAction.RELEASE_STALE_SESSION, ScreenCaptureSessionPolicy.actionFor(zombie))
        assertTrue(ScreenCaptureSessionPolicy.promptsUser(ScreenCaptureSessionPolicy.actionFor(zombie)))
        assertTrue(ScreenCaptureSessionPolicy.needsReauthorization(zombie))
        assertTrue(ScreenCaptureSessionPolicy.hadPriorAuthorization(zombie))
    }

    /** 僵尸会话 + 会话二刚拿回一次新授权：接管旧会话重建，而不是像旧实现那样静默丢弃。 */
    @Test
    fun takeover_rebuildsWithFreshToken_whenPreviousSessionIsZombie() {
        val snapshot = healthy.copy(
            projectionStopped = true,
            frameSourceReady = false,
            lastFrameAtMs = null,
            freshTokenAvailable = true
        )

        assertEquals(CaptureAction.TAKEOVER_WITH_FRESH_TOKEN, ScreenCaptureSessionPolicy.actionFor(snapshot))
        assertFalse(ScreenCaptureSessionPolicy.needsReauthorization(snapshot))
    }

    /** 服务活着但 ImageReader/输入空间没建起来：同样算不可用，不能让工具空转取不到帧。 */
    @Test
    fun sessionWithoutFrameSource_isUnusable() {
        val snapshot = healthy.copy(frameSourceReady = false, lastFrameAtMs = null)

        assertFalse(ScreenCaptureSessionPolicy.isSessionUsable(snapshot))
    }

    /** 服务根本没起来：首次申请授权，措辞是「未开启」而不是「已失效」。 */
    @Test
    fun noServiceRequestedAuthorizationAsFirstTime() {
        val snapshot = ScreenCaptureSessionPolicy.CaptureSnapshot()

        assertEquals(CaptureAction.REAUTHORIZE_REQUIRED, ScreenCaptureSessionPolicy.actionFor(snapshot))
        assertFalse(ScreenCaptureSessionPolicy.hadPriorAuthorization(snapshot))
    }

    /**
     * 会话彻底拆掉了（服务也销毁，只剩「曾经授权过」这条记录）：措辞必须是「已失效」，
     * 否则用户看到「未开启」会以为自己漏开了开关，不明白只需重新点一次同意。
     */
    @Test
    fun tornDownSession_isReportedAsExpired_notNeverAuthorized() {
        val snapshot = ScreenCaptureSessionPolicy.CaptureSnapshot(everAuthorized = true)

        assertFalse(ScreenCaptureSessionPolicy.isSessionUsable(snapshot))
        assertEquals(CaptureAction.REAUTHORIZE_REQUIRED, ScreenCaptureSessionPolicy.actionFor(snapshot))
        assertTrue(ScreenCaptureSessionPolicy.hadPriorAuthorization(snapshot))
    }

    /**
     * 静止界面不能误杀：MediaProjection 只在画面变化时推帧，出过帧且留有兜底帧的会话
     * 连续取空属于正常，若据此判死会把可用会话变成「反复要求重新授权」。
     *
     * 重绑现在会照常发起（它是「镜像还通不通」的探针，画面静止时重绑必然带回一帧），
     * 但会话依旧可用、旧帧依旧能兜底——探针不等于判死。
     */
    @Test
    fun staticScreen_doesNotKillSession_thatAlreadyProducedFrames() {
        val staticScreen = healthy.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL + 5,
            retainedAgeMs = 4_000L
        )

        assertTrue(ScreenCaptureSessionPolicy.isSessionUsable(staticScreen))
        assertTrue(ScreenCaptureSessionPolicy.shouldHealSurface(staticScreen))
        assertEquals(CaptureAction.REUSE_SESSION, ScreenCaptureSessionPolicy.actionFor(staticScreen))
    }

    /**
     * 从没出过一帧且连续取空：先重绑 Surface 自愈，不当场判死。
     * 新绑的 Surface 第一次送帧前本来就可能空几轮，直接要授权会把一次正常的等待变成打扰。
     */
    @Test
    fun sessionThatNeverProducedFrame_healsBeforeDying() {
        val starving = healthy.copy(lastFrameAtMs = null, consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL)

        assertTrue(ScreenCaptureSessionPolicy.shouldHealSurface(starving))
        assertTrue(ScreenCaptureSessionPolicy.isSessionUsable(starving))

        val exhausted = starving.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL * 2,
            surfaceHealAttempts = ScreenCaptureSessionPolicy.MAX_SURFACE_HEAL_ATTEMPTS
        )
        assertFalse(ScreenCaptureSessionPolicy.isSessionUsable(exhausted))
        assertEquals(CaptureAction.RELEASE_STALE_SESSION, ScreenCaptureSessionPolicy.actionFor(exhausted))
    }

    /** 首次授权弹窗还挂着时不要重复打扰用户，等结果回来即可。 */
    @Test
    fun pendingConsentDialog_waitsInsteadOfPromptingAgain() {
        val pending = ScreenCaptureSessionPolicy.CaptureSnapshot(consentRequested = true)

        assertEquals(CaptureAction.WAIT_FOR_CONSENT, ScreenCaptureSessionPolicy.actionFor(pending))
    }

    /** 僵尸服务挡住了新授权之外的所有路：先释放旧会话，避免它继续占着「已授权」的名额。 */
    @Test
    fun runningButDeadService_isReleasedRatherThanReused() {
        val snapshot = healthy.copy(
            projectionStopped = true,
            frameSourceReady = false,
            lastFrameAtMs = null,
            consentRequested = false,
            freshTokenAvailable = false
        )

        assertEquals(CaptureAction.RELEASE_STALE_SESSION, ScreenCaptureSessionPolicy.actionFor(snapshot))
    }

    /**
     * 连续两个对话的完整流转：会话一建立并出帧 → 系统回收投影 → 会话二先被判为需重新授权，
     * 用户同意后带回来新 token → 会话二接管成功。旧实现在第二步就会一直卡在「已授权但取不到帧」。
     */
    @Test
    fun twoConversationsInSequence_takeOverAfterAuthorizationIsRevoked() {
        // 对话一：授权建立，正常出帧
        val conversationOne = ScreenCaptureSessionPolicy.CaptureSnapshot(
            serviceRunning = true,
            projectionStopped = false,
            frameSourceReady = true,
            lastFrameAtMs = 1_000L
        )
        assertEquals(CaptureAction.REUSE_SESSION, ScreenCaptureSessionPolicy.actionFor(conversationOne))

        // 对话一之后系统回收了投影（熄屏/切后台/ROM 清理），服务没走 onDestroy
        val revoked = conversationOne.copy(projectionStopped = true, frameSourceReady = false, lastFrameAtMs = null)
        assertEquals(CaptureAction.RELEASE_STALE_SESSION, ScreenCaptureSessionPolicy.actionFor(revoked))
        assertTrue(ScreenCaptureSessionPolicy.needsReauthorization(revoked))

        // 对话二：用户重新同意，新 token 回来 —— 接管并重建
        val conversationTwo = revoked.copy(freshTokenAvailable = true)
        assertEquals(CaptureAction.TAKEOVER_WITH_FRESH_TOKEN, ScreenCaptureSessionPolicy.actionFor(conversationTwo))
    }

    /**
     * 用户实际遇到的形态：**授权没有被回收，投影、服务、通知栏全都还在**，但屏幕是静止的，
     * SurfaceFlinger 不会给镜像虚拟屏排新帧，`acquireLatestImage()` 返回 null。
     * 这不能算失败——必须用上一帧兜底，否则新对话永远「读不到屏」。
     */
    @Test
    fun twoConversations_staticScreen_secondConversation_stillReadsScreen() {
        // 对话一：正常出帧，最后一帧已被取走（服务留着这一帧）
        val afterConversationOne = healthy.copy(retainedAgeMs = 4_000L)
        // 对话二：画面没有任何变化，连续取空
        val conversationTwo = afterConversationOne.copy(consecutiveMisses = 4)

        assertFalse(ScreenCaptureSessionPolicy.isSurfaceDead(conversationTwo))
        assertTrue(ScreenCaptureSessionPolicy.isSessionUsable(conversationTwo))
        assertEquals(CaptureAction.REUSE_SESSION, ScreenCaptureSessionPolicy.actionFor(conversationTwo))
        assertFalse(ScreenCaptureSessionPolicy.needsReauthorization(conversationTwo))
        assertTrue(ScreenCaptureSessionPolicy.shouldRetainFrame(conversationTwo))
    }

    /** 有兜底帧时，就算重绑次数用尽也不判死：屏幕静止不是采集坏了。 */
    @Test
    fun retainedFrame_keepsSessionAlive_evenAfterHealsExhausted() {
        val snapshot = healthy.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL + 4,
            retainedAgeMs = 5_000L,
            surfaceHealAttempts = ScreenCaptureSessionPolicy.MAX_SURFACE_HEAL_ATTEMPTS
        )

        assertTrue(ScreenCaptureSessionPolicy.isSessionUsable(snapshot))
        assertTrue(ScreenCaptureSessionPolicy.shouldRetainFrame(snapshot))
        assertFalse(ScreenCaptureSessionPolicy.needsReauthorization(snapshot))
    }

    /** 取空到一定程度要先重绑 Surface，而不是直接放弃或反复要授权。 */
    @Test
    fun starvingSurface_isReboundBeforeBeingDeclaredDead() {
        val starving = healthy.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL,
            surfaceHealAttempts = 0
        )

        assertTrue(ScreenCaptureSessionPolicy.shouldHealSurface(starving))
        assertTrue(ScreenCaptureSessionPolicy.isSessionUsable(starving))
    }

    /** 重绑次数是有上限的，不能每轮取帧都下一次显示事务。 */
    @Test
    fun surfaceHeal_isCapped() {
        val exhausted = healthy.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL,
            surfaceHealAttempts = ScreenCaptureSessionPolicy.MAX_SURFACE_HEAL_ATTEMPTS
        )

        assertFalse(ScreenCaptureSessionPolicy.shouldHealSurface(exhausted))
    }

    /**
     * 换绑后 Surface 真的接不上（出过帧但兜底帧也没了）、重绑也救不回来：
     * 这才是「投影活着却不送帧」的死会话，必须判死走重新授权，
     * 否则用户会一直看到「已开启屏幕共享却读不到画面」。
     */
    @Test
    fun poisonedSurface_afterHealsExhausted_declaresSessionDead() {
        val poisoned = healthy.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL,
            // 兜底帧也没有了（换绑后代次变了 / 从没出过帧）
            surfaceHealAttempts = ScreenCaptureSessionPolicy.MAX_SURFACE_HEAL_ATTEMPTS
        )

        assertTrue(ScreenCaptureSessionPolicy.isSurfaceDead(poisoned))
        assertFalse(ScreenCaptureSessionPolicy.isSessionUsable(poisoned))
        assertEquals(CaptureAction.RELEASE_STALE_SESSION, ScreenCaptureSessionPolicy.actionFor(poisoned))
        assertTrue(ScreenCaptureSessionPolicy.promptsUser(ScreenCaptureSessionPolicy.actionFor(poisoned)))
    }

    /** 没帧也没兜底、但重绑还没试过：先给自愈机会，不立刻打扰用户。 */
    @Test
    fun noFrameYet_healsFirstBeforeGivingUp() {
        val snapshot = healthy.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL,
            surfaceHealAttempts = 0
        )

        assertTrue(ScreenCaptureSessionPolicy.isSessionUsable(snapshot))
        assertTrue(ScreenCaptureSessionPolicy.shouldHealSurface(snapshot))
    }

    /** 会话还没建立（服务没跑）时不做任何重绑，避免对空显示事务下手。 */
    @Test
    fun healSurface_requiresLiveSession() {
        val snapshot = ScreenCaptureSessionPolicy.CaptureSnapshot(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL + 5
        )

        assertFalse(ScreenCaptureSessionPolicy.shouldHealSurface(snapshot))
    }

    /**
     * Bug 1 回归主案：**刚授权完就断流**。授权界面那张帧还很新鲜（1 秒前），3.3.0 因为
     * 「旧帧不够老就不重绑」直接把同一张授权界面一直回给模型，既不报错也不探针，
     * 用户看到的就是「读屏读出来的一直是刚要到权限后的那个界面」。
     * 现在新鲜兜底帧也照样下探针。
     */
    @Test
    fun stalledMirrorRightAfterConsent_stillProbesWithSurfaceHeal() {
        val justAfterConsent = healthy.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL,
            retainedAgeMs = 1_000L,
            surfaceHealAttempts = 0
        )

        assertTrue(ScreenCaptureSessionPolicy.shouldHealSurface(justAfterConsent))
        // 探针本身不打扰用户：会话仍然可用，这张帧仍然能兜底
        assertTrue(ScreenCaptureSessionPolicy.isSessionUsable(justAfterConsent))
        assertTrue(ScreenCaptureSessionPolicy.shouldRetainFrame(justAfterConsent))
    }

    /** 重绑节流：模型连着截图时不能每轮取帧都往显示子系统下一次事务。 */
    @Test
    fun surfaceHeal_isThrottledByCooldown() {
        val hot = healthy.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL,
            retainedAgeMs = 3_000L,
            surfaceHealAttempts = 1,
            msSinceLastHeal = ScreenCaptureSessionPolicy.HEAL_COOLDOWN_MS - 1
        )
        val cooled = hot.copy(msSinceLastHeal = ScreenCaptureSessionPolicy.HEAL_COOLDOWN_MS)

        assertFalse(ScreenCaptureSessionPolicy.shouldHealSurface(hot))
        assertTrue(ScreenCaptureSessionPolicy.shouldHealSurface(cooled))
    }

    /**
     * 兜底帧超过 [ScreenCaptureSessionPolicy.STALE_RETAINED_MS] 后不能再对模型说
     * 「画面没变化」；此时会话还没判死（探针还有余额），但必须标注 stale。
     */
    @Test
    fun agingRetainedFrame_isFlaggedStale_whileSessionIsStillSalvageable() {
        val aging = healthy.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL + 3,
            retainedAgeMs = ScreenCaptureSessionPolicy.STALE_RETAINED_MS,
            surfaceHealAttempts = 1,
            msSinceLastHeal = ScreenCaptureSessionPolicy.HEAL_COOLDOWN_MS
        )

        assertTrue(ScreenCaptureSessionPolicy.isRetainedFrameStale(aging.retainedAgeMs))
        assertFalse(ScreenCaptureSessionPolicy.isRetainedFrameStale(aging.retainedAgeMs - 1))
        assertTrue(ScreenCaptureSessionPolicy.isSessionUsable(aging))
        assertTrue(ScreenCaptureSessionPolicy.shouldRetainFrame(aging))
    }

    /**
     * Bug 1 的收口：探针用尽且这张画面已经老到不能当现状，就**不再回旧帧**，
     * 而是让会话不可用、走重新授权。3.3.0 的判死线是 600 秒，于是助理能拿着
     * 十分钟前的屏幕连续点击。
     */
    @Test
    fun frameStarvedSession_stopsServingOldFrame_andAsksForConsent() {
        val starved = healthy.copy(
            consecutiveMisses = ScreenCaptureSessionPolicy.MISSES_BEFORE_SURFACE_HEAL + 4,
            retainedAgeMs = ScreenCaptureSessionPolicy.MAX_RETAINED_AGE_MS_BEFORE_DEATH,
            surfaceHealAttempts = ScreenCaptureSessionPolicy.MAX_SURFACE_HEAL_ATTEMPTS,
            msSinceLastHeal = ScreenCaptureSessionPolicy.HEAL_COOLDOWN_MS
        )

        assertTrue(ScreenCaptureSessionPolicy.isSurfaceDead(starved))
        assertFalse(ScreenCaptureSessionPolicy.shouldRetainFrame(starved))
        assertFalse(ScreenCaptureSessionPolicy.isSessionUsable(starved))
        assertEquals(CaptureAction.RELEASE_STALE_SESSION, ScreenCaptureSessionPolicy.actionFor(starved))
        assertTrue(ScreenCaptureSessionPolicy.promptsUser(ScreenCaptureSessionPolicy.actionFor(starved)))
        // 探针余额还在时不判死，继续探
        val stillProbing = starved.copy(
            surfaceHealAttempts = ScreenCaptureSessionPolicy.MAX_SURFACE_HEAL_ATTEMPTS - 1
        )
        assertFalse(ScreenCaptureSessionPolicy.isSurfaceDead(stillProbing))
        assertTrue(ScreenCaptureSessionPolicy.shouldRetainFrame(stillProbing))
        assertTrue(ScreenCaptureSessionPolicy.shouldHealSurface(stillProbing))
    }

    /**
     * 助理一直在要画面、兜底帧却老到二十秒以上、重绑探针也救不回来：
     * 说明送帧通路真坏了，宁可让用户重新点一次同意，也不能拿旧画面继续点。
     */
    @Test
    fun ancientRetainedFrame_afterHealsExhausted_isDeclaredDead() {
        val snapshot = healthy.copy(
            consecutiveMisses = 9,
            retainedAgeMs = ScreenCaptureSessionPolicy.MAX_RETAINED_AGE_MS_BEFORE_DEATH + 60_000L,
            surfaceHealAttempts = ScreenCaptureSessionPolicy.MAX_SURFACE_HEAL_ATTEMPTS
        )

        assertTrue(ScreenCaptureSessionPolicy.isSurfaceDead(snapshot))
        assertFalse(ScreenCaptureSessionPolicy.isSessionUsable(snapshot))
        assertTrue(ScreenCaptureSessionPolicy.needsReauthorization(snapshot))
    }
}
