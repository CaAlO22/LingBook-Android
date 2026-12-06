package com.lingji.app.data.phone

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 「读屏被关闭之后还能不能再打扰用户、要不要立刻告诉 agent」的判定层（纯 JVM，不碰 Android API）。
 *
 * 它要修的是 3.4.3 那条现场反馈：**读屏关着的时候，灵记不停弹屏幕共享授权窗，用户点了取消还弹**。
 * 代码上这条环是这样的（`git log -S` 可核对，三处都由 b0b30dc 引入）：
 *
 * 1) [ScreenCaptureManager.dismissRequest] 把 `requestedAtMs` 与 `answeredAtMs` 一起清空；
 *    正在等待的 [ScreenCaptureManager.awaitConsent] 每 300ms 轮询一次，下一轮
 *    `ScreenCaptureConsentPolicy.decide` 因为两个时刻都为 null 直接返回 `NOT_REQUESTED`，
 *    而它的分支就是 `if (_consentRequest.value == null) requestConsent(...)` ——
 *    **用户点完取消约 300ms 后弹窗自己又回来了**，而且会把取消时刻 `declinedAtMs` 抹成 null
 *    （`requestConsent` 第 180 行），唯一的冷却记录就此消失。
 * 2) 本轮没等到会话时，[ScreenCaptureManager.onAttemptFailed] 无条件
 *    `requestConsent(failure)`：用户从通知栏停止共享（`CaptureStopKind.SYSTEM_STOP`）也会
 *    被当成「这次授权没成」，立刻再要一次同意。
 * 3) 状态机里**没有「用户主动关掉」这一档**：`ScreenCaptureService.hadPriorAuthorization`
 *    只置真、不复位，于是关闭后永远判成 `EXPIRED`，而 `EXPIRED` 在
 *    [ScreenCaptureManager.captureGateError] / `onFrameMiss` 里都是「发起授权」。
 *    `DECLINE_COOLDOWN_MS` 只有 15 秒，且只在 `captureGateError` 一处生效，
 *    模型每调一次手机工具就重新计时一次弹窗。
 *
 * 这里把「关闭」当成一种**有记忆的意图**而不是瞬时状态：三种来源（总开关关闭 / 弹窗取消 /
 * 用户或系统停止投影）各自可分辨，都压制自动弹窗，直到用户明确再次发起；同时每一处都要求
 * **立刻把「采集已不可用」告诉 agent**，否则模型会拿着上一个画面继续点击，
 * 而用户已经看到屏幕共享停了——这正是本次要一并修的信息不同步。
 */
internal object CaptureAvailabilityPolicy {

    /**
     * 一轮（= 用户一次明确发起）里最多弹几次授权说明。
     *
     * 两次足够覆盖「没看清、点错了」，再多就变成了催命弹窗；而且每一次弹窗都会让
     * `awaitConsent` 白等 60 秒，模型那一侧表现为长时间空转。
     */
    const val MAX_PROMPTS_PER_ROUND = 2

    /** 第 n 次弹窗之后的退避基数（第 2 次等 15s，第 3 次等 30s……封顶 [PROMPT_BACKOFF_MAX_MS]）。 */
    const val PROMPT_BACKOFF_BASE_MS = 15_000L
    const val PROMPT_BACKOFF_MAX_MS = 300_000L

    /**
     * 用户取消 / 主动停止之后，这份「先别问」的意图保持多久。
     *
     * 刻意远大于旧的 15 秒冷却：15 秒根本挡不住一次 agent 连调多个手机工具，等于没挡。
     * 也不做永久静默——用户很可能只是随手点了取消，随后就想让助理帮忙操作，
     * 静默到期后允许再问一次；期间任何时候把读屏开关打开或在弹窗里点「开始捕获」都会立刻解除。
     */
    const val DECLINE_HOLD_MS = 30 * 60_000L

    /** 采集不可用的来源，决定「还能不能问用户」和「怎么跟 agent 说」。 */
    enum class CaptureCloseSource {
        /** 采集可用。 */
        NONE,

        /** 本进程从没开过屏幕共享：这是首次开启，允许正常弹窗。 */
        NEVER_OPENED,

        /** 用户在设置里关掉了读屏总开关——**最硬的一档，绝不自动弹窗**。 */
        SETTINGS_OFF,

        /** 用户在授权弹窗里点了取消或把它关掉。 */
        USER_DECLINED,

        /** 用户从通知栏「停止」／系统侧停止共享：这是明确不想继续共享。 */
        USER_STOPPED,

        /** 投影被系统回收（熄屏、后台管控、别的投屏挤掉）：不是用户的意愿，可以问，但受预算约束。 */
        SYSTEM_REVOKED,

        /** 用户点了同意而会话没建成（建显示抛异常、token 被拒、前台服务起不来、一帧没有）。 */
        START_FAILED
    }

    /** 这次能不能弹授权说明。 */
    enum class PromptVerdict {
        /** 可以弹。 */
        ALLOW,

        /** 本轮已经问过了：弹窗还挂在用户面前，或刚点完同意正在结算。别再推第二个。 */
        IN_FLIGHT,

        /** 退避期还没到，先别弹。 */
        BACKOFF,

        /** 这一轮已经弹够了，直接失败并把原因交回用户。 */
        EXHAUSTED,

        /** 用户刚取消过或刚自己停止过共享：只能等用户明确再次发起。 */
        BLOCKED_BY_USER,

        /** 读屏总开关是关的：任何自动路径都不许弹。 */
        BLOCKED_BY_SWITCH
    }

    /**
     * @param nowMs 当前时刻
     * @param source 当前不可用的来源（[closeSource] 算出来的）
     * @param settingsOff 读屏总开关是否处于关闭状态
     * @param declinedAtMs 用户在弹窗里点取消的时刻；null 表示没有
     * @param userStoppedAtMs 用户自己停止共享（通知栏 / 系统停止）的时刻；null 表示没有
     * @param promptsInRound 本轮已经弹过几次
     * @param lastPromptAtMs 本轮上一次弹窗的时刻
     * @param roundInFlight 本轮是否已经问过、且还没有结论：弹窗挂着，或用户刚点完同意正在结算
     */
    data class PromptLedger(
        val nowMs: Long = 0L,
        val source: CaptureCloseSource = CaptureCloseSource.NONE,
        val settingsOff: Boolean = false,
        val declinedAtMs: Long? = null,
        val userStoppedAtMs: Long? = null,
        val promptsInRound: Int = 0,
        val lastPromptAtMs: Long? = null,
        val roundInFlight: Boolean = false,
        /** 用户上一次**手动打开**读屏开关的时刻；0 表示从没打开过（一直用默认值）。 */
        val enabledAtMs: Long = 0L
    )

    /**
     * 这条「用户表达过不愿意」的时刻是否还算数。
     *
     * 早于最近一次**重新打开读屏开关**的记录一律作废：用户关一下再开，就是明确说「这次可以」，
     * 若还守着 30 分钟静默期，开关等于没起作用。
     */
    fun intentStillHolds(
        atMs: Long?,
        enabledAtMs: Long,
        nowMs: Long,
        holdMs: Long = DECLINE_HOLD_MS
    ): Boolean {
        val at = atMs ?: return false
        if (enabledAtMs > 0L && at < enabledAtMs) return false
        return nowMs - at < holdMs
    }

    /** 把「总开关 + 弹窗取消 + 服务侧收尾记录」折算成唯一一种来源。 */
    fun closeSource(
        settingsOff: Boolean,
        sessionUsable: Boolean,
        everAuthorized: Boolean,
        stopKind: CaptureStopKind = CaptureStopKind.NONE,
        closeReason: String = "",
        declinedAtMs: Long? = null,
        userStoppedAtMs: Long? = null,
        enabledAtMs: Long = 0L,
        nowMs: Long = 0L
    ): CaptureCloseSource {
        if (settingsOff) return CaptureCloseSource.SETTINGS_OFF
        // 会话真的可用时不再翻旧账：取消/停止记录在重新授权成功那一刻就该被清掉。
        if (sessionUsable) return CaptureCloseSource.NONE
        if (intentStillHolds(declinedAtMs, enabledAtMs, nowMs)) {
            return CaptureCloseSource.USER_DECLINED
        }
        // 用户从通知栏点「停止」（服务侧 reason=user-stop）是明确意愿，排在系统回收之前。
        if (intentStillHolds(userStoppedAtMs, enabledAtMs, nowMs) && closeReason == USER_STOP_REASON) {
            return CaptureCloseSource.USER_STOPPED
        }
        return when (stopKind) {
            CaptureStopKind.SYSTEM_STOP -> CaptureCloseSource.SYSTEM_REVOKED
            CaptureStopKind.START_FAILED, CaptureStopKind.TOKEN_REJECTED,
            CaptureStopKind.TOKEN_REUSED, CaptureStopKind.FOREGROUND_SERVICE_FAILED,
            CaptureStopKind.FRAME_STARVED -> CaptureCloseSource.START_FAILED

            CaptureStopKind.RELEASED_BY_US ->
                if (closeReason == SWITCH_OFF_REASON) CaptureCloseSource.SETTINGS_OFF
                else CaptureCloseSource.USER_STOPPED

            CaptureStopKind.NONE ->
                if (everAuthorized) CaptureCloseSource.SYSTEM_REVOKED
                else CaptureCloseSource.NEVER_OPENED
        }
    }

    /** 用户主动停止采集时服务侧用的那笔原因串（与 [ScreenCaptureService] 保持一致）。 */
    const val USER_STOP_REASON = "user-stop"

    /** 关掉读屏总开关时服务侧用的那笔原因串。 */
    const val SWITCH_OFF_REASON = "screen-read-off"

    /** 这次是否该弹授权说明。判定顺序即优先级，任何一条成立就不再往下走。 */
    fun decidePrompt(ledger: PromptLedger): PromptVerdict {
        if (ledger.settingsOff || ledger.source == CaptureCloseSource.SETTINGS_OFF) {
            return PromptVerdict.BLOCKED_BY_SWITCH
        }
        // 本轮已经在路上：先把它当「已经问过了」，绝不能把用户正看着的框换一个新的。
        // 无限弹窗正是这里缺判断——轮询每 300ms 就重推一次。
        if (ledger.roundInFlight) return PromptVerdict.IN_FLIGHT
        if (intentStillHolds(ledger.declinedAtMs, ledger.enabledAtMs, ledger.nowMs)) {
            return PromptVerdict.BLOCKED_BY_USER
        }
        // 用户自己停止共享之后同样不再自动弹：想让助理用屏幕，可以重新打开读屏开关，
        // 或在弹窗里主动点一次「开始捕获」——两条路都会把这笔记录作废。
        if (intentStillHolds(ledger.userStoppedAtMs, ledger.enabledAtMs, ledger.nowMs)) {
            return PromptVerdict.BLOCKED_BY_USER
        }
        if (ledger.promptsInRound >= MAX_PROMPTS_PER_ROUND) return PromptVerdict.EXHAUSTED
        val last = ledger.lastPromptAtMs
        if (last != null && ledger.nowMs - last < backoffMs(ledger.promptsInRound)) {
            return PromptVerdict.BACKOFF
        }
        return PromptVerdict.ALLOW
    }

    /** 已经弹过 n 次之后的退避时长：n=1 → 15s，n=2 → 30s，封顶 5 分钟。 */
    fun backoffMs(promptsAlreadyDone: Int): Long {
        val shift = (promptsAlreadyDone - 1).coerceAtLeast(0).coerceAtMost(16)
        return (PROMPT_BACKOFF_BASE_MS shl shift).coerceAtMost(PROMPT_BACKOFF_MAX_MS)
    }

    /** 允许弹 = 该弹且此刻不在退避/静默期。 */
    fun mayPrompt(verdict: PromptVerdict): Boolean = verdict == PromptVerdict.ALLOW

    /**
     * 工具该不该继续「等用户点同意」。
     *
     * 只有弹窗真的挂在用户面前时才值得等；被压制或弹够次数了就**立刻返回失败**，
     * 否则每个手机工具都要空转 60 秒，助理整场都在干等一个不会再出现的弹窗。
     * BACKOFF 也算「值得等」：弹窗是这一轮里刚撤的，用户很可能正在别处点同意。
     */
    fun shouldWaitForConsent(verdict: PromptVerdict, promptIssued: Boolean = true): Boolean = when (verdict) {
        PromptVerdict.ALLOW -> promptIssued
        PromptVerdict.IN_FLIGHT, PromptVerdict.BACKOFF -> true
        else -> false
    }

    /** 退避剩余毫秒，给 agent 一个「多久之后再试」的可执行数字，而不是含糊的「稍后」。 */
    fun waitHintMs(verdict: PromptVerdict, ledger: PromptLedger): Long = when (verdict) {
        PromptVerdict.BACKOFF -> (ledger.lastPromptAtMs ?: 0L) +
            backoffMs(ledger.promptsInRound) - ledger.nowMs
        PromptVerdict.BLOCKED_BY_USER -> DECLINE_HOLD_MS -
            (ledger.nowMs - (ledger.declinedAtMs ?: ledger.userStoppedAtMs ?: ledger.nowMs))
        else -> 0L
    }.coerceAtLeast(0L)

    /**
     * 关闭事实要转达给 agent 的那句话。`null` 表示这次变化不需要通知
     * （可用状态之间来回、以及「从没开过」的正常首次弹窗）。
     *
     * 三条要求都写死在这里，因为它是 agent 唯一的依据：
     * **别再声称看到了屏幕**、**别指望应用会自动再弹**、**要用户明确重新开启**。
     */
    fun noticeFor(source: CaptureCloseSource, detail: String = ""): String? {
        val tail = if (detail.isBlank()) "" else "（$detail）"
        return when (source) {
            CaptureCloseSource.SETTINGS_OFF ->
                "屏幕采集已被用户在设置里关闭$tail。现在看不到屏幕，也不能凭记忆点击或滑动：" +
                    "请停下需要画面的手机操作，向用户说明读屏已关闭，并告诉他可以在「设置 → 助理能力 → 读屏」" +
                    "重新打开后再继续。应用不会、也不应该自动再弹授权窗。"

            CaptureCloseSource.USER_DECLINED ->
                "用户在屏幕共享授权弹窗里点了取消$tail。现在没有画面，不要声称看到了屏幕，" +
                    "也不要再次调用截图/点击类工具等弹窗重开——需要先由用户自己明确同意开启。" +
                    "请先问用户是否愿意共享屏幕，愿意的话让他从「设置 → 助理能力 → 读屏」打开，" +
                    "或改走不需要画面的方式（get_screen 读控件树、直接把文字发给用户）。"

            CaptureCloseSource.USER_STOPPED ->
                "用户已经主动停止了屏幕共享$tail。画面能力到此结束：不要再描述当前屏幕内容，" +
                    "也不要等待或触发新的授权弹窗。请确认后续步骤是否还要继续，需要画面时请用户重新开启读屏。"

            CaptureCloseSource.SYSTEM_REVOKED ->
                "系统收回了屏幕共享授权$tail，灵记现在取不到画面。不要把上一个画面当成现状继续操作；" +
                    "已停止截图/点击类操作。应用只会在预算内再请求一次授权，" +
                    "请明确告诉用户需要在弹窗里重新点「开始捕获」（或先在系统设置里允许灵记后台运行）。"

            CaptureCloseSource.START_FAILED ->
                "用户已点「开始捕获」，但这次采集会话没能建立$tail，画面仍然不可用。" +
                    "不要声称看到了屏幕；应用会在重试预算内再请求一次授权，请等用户确认后重试，" +
                    "连续失败时提示用户允许灵记后台运行。"

            CaptureCloseSource.NONE, CaptureCloseSource.NEVER_OPENED -> null
        }
    }

    /**
     * 这条关闭事实是否值得再通知一次。
     *
     * 用「来源 + 会话代次」当去重键：同一次关闭里模型连着调十个工具，只会在第一次结果里
     * 看到这段话；而重新授权后又断一次（代次变了）必须重新说一遍，否则 agent 还以为画面在。
     */
    fun shouldNotify(lastKey: String?, nextKey: String?): Boolean {
        if (nextKey == null) return false
        return lastKey != nextKey
    }

    /** 去重键：来源 + 显示代次。 */
    fun noticeKey(source: CaptureCloseSource, displayGeneration: Long): String? =
        if (source == CaptureCloseSource.NONE || source == CaptureCloseSource.NEVER_OPENED) {
            null
        } else {
            "${source.name}#$displayGeneration"
        }

    /**
     * 把待转达的话挂到工具返回上，让它在对话里被模型读到。
     *
     * 必须**保持返回体形状不变**：`ToolImageInjection` 会把工具结果按 JSON 解析取图，
     * 直接往前面拼文字会让截图附图静默失效。所以 JSON 对象走「加字段」，
     * 带 `Error: ` 前缀的错误串保持前缀再改对象，实在不是 JSON 的结果才前置一行说明。
     */
    fun decorateToolResult(result: String, notice: String?): String {
        if (notice.isNullOrBlank()) return result
        val errorPrefix = "Error: "
        val body = if (result.startsWith(errorPrefix)) result.substring(errorPrefix.length) else result
        val element = runCatching { JsonParser.parseString(body) }.getOrNull()
        if (element == null || !element.isJsonObject) {
            return "$CAPTURE_NOTICE_MARK $notice\n\n$result"
        }
        val obj = reparseObject(body)
        obj.addProperty(CAPTURE_NOTICE_FIELD, notice)
        return if (result.startsWith(errorPrefix)) "$errorPrefix$obj" else obj.toString()
    }

    /** 注入字段名与标记，工具层与单测都靠它定位。 */
    const val CAPTURE_NOTICE_FIELD = "screen_capture_notice"
    const val CAPTURE_NOTICE_MARK = "[系统提示]"

    /** 重新解析一份对象再改，避免动到调用方可能还在用的解析结果。 */
    private fun reparseObject(body: String): JsonObject =
        JsonParser.parseString(body).asJsonObject
}
