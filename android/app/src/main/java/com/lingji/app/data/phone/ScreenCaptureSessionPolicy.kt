package com.lingji.app.data.phone

/**
 * 屏幕采集的会话归属与帧供给策略。
 *
 * 这一层要同时管两件事，缺一都会让「新开对话读不到屏」：
 *
 * 1) **会话归属**：MediaProjection 的授权 token 是一次性的（`stop()` 之后旧 resultCode +
 *    data 就作废，Android 14 尤其严格），同一应用同一时刻也只能有一个真正可用的投影会话。
 *    旧实现把「前台服务起过」当成「授权还可用」，僵尸会话会让新对话既取不到帧、
 *    又不再弹重新授权。
 * 2) **帧供给**：屏幕没有变化时 SurfaceFlinger 根本不会给镜像虚拟屏排新帧，
 *    `acquireLatestImage()` 就返回 null。这**不是采集坏了**——授权、投影、前台服务、
 *    通知栏全都还在。把它当失败抛给工具层，正是用户看到的「明明授权过，新对话读屏失败」。
 *    所以要：能用上一帧兜底就兜底，同时把重绑当成「镜像还通不通」的探针——
 *    探针连续探不到帧才判会话已死，而不是把同一张旧帧一直当成现状回给模型。
 *
 * 这里只做决策、不碰任何 Android API：服务侧把可观测事实填进 [CaptureSnapshot]，
 * 策略返回 [CaptureAction]，由 ScreenCaptureService / ScreenCaptureManager 落地执行。
 * 于是「连续两个对话获取屏幕」「画面静止时第二次读屏」都能在纯 JVM 单测里覆盖。
 */
object ScreenCaptureSessionPolicy {

    /**
     * 连续取空到这个次数就认定「这一轮没帧」，先兜底、同时开始重绑自愈。
     *
     * 阈值刻意放低：ImageReader 备了两组缓冲，正常会话一次就能取到帧，连着两次空
     * 基本只剩「画面静止」和「Surface 没接上」两种可能，不必多轮空转。
     */
    const val MISSES_BEFORE_SURFACE_HEAL = 2

    /**
     * 重绑 Surface 最多几次；用完仍然一帧都拿不到，才认定送帧通路已坏。
     *
     * 每一次重绑同时也是一次**送帧探针**：挂上全新 Surface 后 SurfaceFlinger 必然重新合成一帧，
     * 画面静止的健康会话会立刻回帧、计数归零；连着几次重绑都探不到帧，才是镜像真断了。
     * 上限配合 [HEAL_COOLDOWN_MS] 节流，不会每轮取帧都下显示事务。
     */
    const val MAX_SURFACE_HEAL_ATTEMPTS = 3

    /**
     * 两次重绑之间的最小间隔，由服务侧把关。
     *
     * 取帧本身可能一秒钟被调好几次（模型连着截图），没有间隔会把重绑当成廉价轮询，
     * 每次都往显示子系统压一次事务。
     */
    const val HEAL_COOLDOWN_MS = 1_000L

    /**
     * 兜底帧老到多久，就该按「画面可能已停更」而不是「画面没变化」对待。
     * 模型措辞与 `stale` 标记都以此为准。
     */
    const val STALE_RETAINED_MS = 10_000L

    /**
     * 重绑也用尽、且手上的画面已经老到这个程度：判定镜像真的断了。
     *
     * 3.3.0 这里是 600 秒——助理拿着一张十分钟前的旧画面继续点击，正是用户看到的
     * 「读屏读出来的一直是刚授权时那个界面」。重绑既然探不到新帧，就说明不是屏幕静止而是断流，
     * 早点报错让用户重新点一次同意，比继续把旧画面当成现状安全得多。
     */
    const val MAX_RETAINED_AGE_MS_BEFORE_DEATH = 20_000L

    /** 没有兜底帧的哨兵值（有帧时这里是它的年龄）。 */
    const val NO_RETAINED_FRAME = -1L

    /**
     * 采集会话在某一时刻的可观测事实，全部由服务侧填报。
     *
     * @param serviceRunning 前台服务实例还活着（onDestroy 没跑）
     * @param projectionStopped MediaProjection.Callback.onStop 已经回调，或我们主动 stop 过
     * @param frameSourceReady ImageReader 与输入空间都已就绪，理论上能取帧
     * @param consecutiveMisses 本会话连续 acquireLatestImage 拿到空的次数
     * @param lastFrameAtMs 本会话最近一次成功出帧时间；null 表示这个会话从没出过帧
     * @param consentRequested 授权说明已请求、系统授权还没回来
     * @param freshTokenAvailable 刚刚带回了一次新的授权结果（MainActivity 的 ActivityResult）
     * @param everAuthorized 本进程内曾成功建立过投影会话；用来区分「从没开过」和「开过但已失效」
     * @param retainedAgeMs 手上上一帧的年龄；[NO_RETAINED_FRAME] 表示没有可兜底的帧
     * @param surfaceHealAttempts 已经重绑过几次 Surface
     * @param msSinceLastHeal 距上一次重绑过了多久；从没重绑过时给一个大值
     */
    data class CaptureSnapshot(
        val serviceRunning: Boolean = false,
        val projectionStopped: Boolean = false,
        val frameSourceReady: Boolean = false,
        val consecutiveMisses: Int = 0,
        val lastFrameAtMs: Long? = null,
        val consentRequested: Boolean = false,
        val freshTokenAvailable: Boolean = false,
        val everAuthorized: Boolean = false,
        val retainedAgeMs: Long = NO_RETAINED_FRAME,
        val surfaceHealAttempts: Int = 0,
        val msSinceLastHeal: Long = Long.MAX_VALUE
    ) {
        /** 手上是否还留着同一显示代次、可用于兜底的上一帧。 */
        fun hasRetainedFrame(): Boolean = retainedAgeMs >= 0
    }

    /** 策略给出的动作，调用方负责执行副作用。 */
    enum class CaptureAction {
        /** 会话可用：直接复用；此时带来的新 token 应被丢弃（一个应用只保留一个投影）。 */
        REUSE_SESSION,

        /** 会话已不可用，但手上有新授权：先释放旧投影，再用新 token 接管。 */
        TAKEOVER_WITH_FRESH_TOKEN,

        /** 会话不可用且没有可用授权：必须让用户重新走系统授权弹窗。 */
        REAUTHORIZE_REQUIRED,

        /** 会话不可用但授权弹窗已经发起：等结果回来，不要重复打扰用户。 */
        WAIT_FOR_CONSENT,

        /** 服务还在但会话已死且没有新 token：先自愈释放，再由下一次请求走重新授权。 */
        RELEASE_STALE_SESSION
    }

    /** 「服务活着」不等于「投影能用」：资源没接上或没释放干净时一律不算在跑。 */
    private fun isSessionLive(snapshot: CaptureSnapshot): Boolean =
        snapshot.serviceRunning && !snapshot.projectionStopped && snapshot.frameSourceReady

    /**
     * 送帧通路是否已经坏到救不回来：连续取空、重绑探针也用尽，而且手上要么没有兜底帧，
     * 要么兜底帧已经老得不能再当「当前画面」用。
     *
     * 新鲜兜底帧 + 重绑还没用尽时不算死：屏幕静止本就没有新帧，据此判死会把正常会话
     * 变成反复要授权。但**重绑一次都探不到帧**就不是静止能解释的现象了，此时继续回旧帧
     * 只会让助理按一张早已不在屏幕上的画面操作。
     */
    fun isSurfaceDead(snapshot: CaptureSnapshot): Boolean =
        snapshot.consecutiveMisses >= MISSES_BEFORE_SURFACE_HEAL &&
            snapshot.surfaceHealAttempts >= MAX_SURFACE_HEAL_ATTEMPTS &&
            (snapshot.retainedAgeMs < 0 ||
                snapshot.retainedAgeMs >= MAX_RETAINED_AGE_MS_BEFORE_DEATH)

    /**
     * 会话是否真的能对外提供画面。
     *
     * 刻意**不**在「从没出过帧」时直接判死：新绑的 Surface 第一次送帧前本来就可能空几轮，
     * 先给 [shouldHealSurface] 一次自愈机会，救不动才轮到判死。
     */
    fun isSessionUsable(snapshot: CaptureSnapshot): Boolean =
        isSessionLive(snapshot) && !isSurfaceDead(snapshot)

    /**
     * 是否该给 VirtualDisplay 换一个新的帧来源。
     *
     * `VirtualDisplay.setSurface()` 到 SurfaceFlinger 是异步事务：换绑失败、或旧 ImageReader
     * 被当场 close 掉时，投影与前台服务都还活着（通知栏照旧，用户认为「权限还在」），
     * 镜像却再也不往我们的 Surface 送帧。重绑只换帧来源，不改尺寸也不涨显示代次，
     * 所以兜底帧继续有效、用户完全无感，是比直接要授权便宜得多的救法。
     *
     * **不看兜底帧新不新鲜**：3.3.0 原先要求旧帧至少老了 30 秒才重绑，于是「刚授权完就断流」
     * 这段时间里每次取帧都只会把同一张授权界面回给模型——既不报错也不探针，正好是用户报的现象。
     * 重绑本身开销只有一次 binder 调用，频率由 [msSinceLastHeal] 与 [HEAL_COOLDOWN_MS] 把关。
     */
    fun shouldHealSurface(snapshot: CaptureSnapshot): Boolean {
        if (!isSessionLive(snapshot)) return false
        if (snapshot.surfaceHealAttempts >= MAX_SURFACE_HEAL_ATTEMPTS) return false
        if (snapshot.msSinceLastHeal < HEAL_COOLDOWN_MS) return false
        return snapshot.consecutiveMisses >= MISSES_BEFORE_SURFACE_HEAL
    }

    /**
     * 取不到新帧时能否用上一帧兜底。只有会话本身仍然健康才兜：会话已死时必须报错，
     * 否则模型会拿一张来历不明的旧画面继续点击，比直接失败更危险。
     */
    fun shouldRetainFrame(snapshot: CaptureSnapshot): Boolean =
        snapshot.hasRetainedFrame() && isSessionUsable(snapshot)

    /**
     * 兜底帧是否已经老到不能当成「当前画面」。
     *
     * 工具层据此改口：不能对模型说「画面确实没变化」，只能说「采集这一阵没送新帧，
     * 画面可能已经不在那儿了」，并带上 `stale` 让模型改用控件树复核。
     */
    fun isRetainedFrameStale(snapshot: CaptureSnapshot): Boolean =
        snapshot.retainedAgeMs >= STALE_RETAINED_MS

    /** 同一判断的裸值形式，供只有帧龄、没有快照的调用方（截图工具）使用。 */
    fun isRetainedFrameStale(retainedAgeMs: Long): Boolean = retainedAgeMs >= STALE_RETAINED_MS

    /** 核心决策：拿到一份事实，返回该做什么。 */
    fun actionFor(snapshot: CaptureSnapshot): CaptureAction = when {
        isSessionUsable(snapshot) -> CaptureAction.REUSE_SESSION
        snapshot.freshTokenAvailable -> CaptureAction.TAKEOVER_WITH_FRESH_TOKEN
        snapshot.consentRequested -> CaptureAction.WAIT_FOR_CONSENT
        snapshot.serviceRunning -> CaptureAction.RELEASE_STALE_SESSION
        else -> CaptureAction.REAUTHORIZE_REQUIRED
    }

    /**
     * 是否需要用户重新授权。用于把「从没开过」和「开过但已失效」分开提示：
     * 后者用户很困惑（「我明明授权过了」），必须说清楚要重新点一次同意。
     */
    fun needsReauthorization(snapshot: CaptureSnapshot): Boolean =
        !isSessionUsable(snapshot) && !snapshot.freshTokenAvailable

    /**
     * 这个动作最终是否要落到「问用户」。[CaptureAction.RELEASE_STALE_SESSION] 也算：
     * 它表示先拆掉占位的僵尸会话再走重新授权，而不是就地复用。
     */
    fun promptsUser(action: CaptureAction): Boolean =
        action == CaptureAction.REAUTHORIZE_REQUIRED || action == CaptureAction.RELEASE_STALE_SESSION

    /** 是否曾经授权过（服务起来过、出过帧、或明确记录过建立成功），决定提示文案用「未开启」还是「已失效」。 */
    fun hadPriorAuthorization(snapshot: CaptureSnapshot): Boolean =
        snapshot.everAuthorized || snapshot.serviceRunning || snapshot.lastFrameAtMs != null
}
