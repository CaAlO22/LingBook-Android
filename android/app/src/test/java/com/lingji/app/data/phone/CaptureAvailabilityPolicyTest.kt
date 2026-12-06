package com.lingji.app.data.phone

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「读屏关闭时还无限弹授权窗」的判定回归（含「关闭要立刻让 agent 知道」那一半）。
 *
 * 守住四条性质：
 * 1) **关着就不问**：读屏总开关关闭、或用户刚取消/刚自己停止共享时，任何自动路径都拿不到
 *    「可以弹窗」的裁定；
 * 2) **问得到上限**：一轮最多 [CaptureAvailabilityPolicy.MAX_PROMPTS_PER_ROUND] 次，
 *    之间有指数退避，超预算直接失败；
 * 3) **不空等**：被压制时工具应当立刻失败，而不是对着不会出现的弹窗等满 60 秒；
 * 4) **关闭即刻可知**：三种来源（设置关闭 / 取消授权 / 系统收回）都能生成转达给 agent 的话，
 *    且挂到工具返回上不会破坏 `ToolImageInjection` 依赖的 JSON 形状。
 */
/** 短名：关闭来源是策略里的嵌套枚举，本文件要反复引用。 */
private typealias Src = CaptureAvailabilityPolicy.CaptureCloseSource

class CaptureAvailabilityPolicyTest {

    private val now = 10_000_000L

    // ─────────────────── 归因 ───────────────────

    /** 总开关关着：无论服务侧记录是什么，都归到 SETTINGS_OFF——它是唯一优先级最高的事实。 */
    @Test
    fun closeSource_settingsOffWinsOverEverything() {
        assertEquals(
            Src.SETTINGS_OFF,
            CaptureAvailabilityPolicy.closeSource(
                settingsOff = true,
                sessionUsable = true,
                everAuthorized = true,
                stopKind = CaptureStopKind.NONE,
                nowMs = now
            )
        )
    }

    /** 服务侧 reason=screen-read-off 的收尾（我们替用户拆会话）也必须算「设置里关的」。 */
    @Test
    fun closeSource_switchOffReasonMapsToSettingsOff() {
        assertEquals(
            Src.SETTINGS_OFF,
            CaptureAvailabilityPolicy.closeSource(
                settingsOff = false,
                sessionUsable = false,
                everAuthorized = true,
                stopKind = CaptureStopKind.RELEASED_BY_US,
                closeReason = CaptureAvailabilityPolicy.SWITCH_OFF_REASON,
                nowMs = now
            )
        )
    }

    /** 通知栏「停止共享」是用户意愿，与系统收回要分开：前者不再自动弹窗。 */
    @Test
    fun closeSource_userStopReasonMapsToUserStopped() {
        assertEquals(
            Src.USER_STOPPED,
            CaptureAvailabilityPolicy.closeSource(
                settingsOff = false,
                sessionUsable = false,
                everAuthorized = true,
                stopKind = CaptureStopKind.RELEASED_BY_US,
                closeReason = CaptureAvailabilityPolicy.USER_STOP_REASON,
                userStoppedAtMs = now - 1_000L,
                nowMs = now
            )
        )
    }

    /** 没有收尾动因、但曾授权过：这是系统悄悄收回，允许在预算内再问一次。 */
    @Test
    fun closeSource_noSignalAfterPriorAuthIsSystemRevoked() {
        assertEquals(
            Src.SYSTEM_REVOKED,
            CaptureAvailabilityPolicy.closeSource(
                settingsOff = false,
                sessionUsable = false,
                everAuthorized = true,
                nowMs = now
            )
        )
    }

    /** 本进程从没开过：属于首次开启，不是「被关闭」。 */
    @Test
    fun closeSource_neverAuthorizedIsNeverOpened() {
        assertEquals(
            Src.NEVER_OPENED,
            CaptureAvailabilityPolicy.closeSource(
                settingsOff = false,
                sessionUsable = false,
                everAuthorized = false,
                nowMs = now
            )
        )
    }

    // ─────────────────── 该不该弹 ───────────────────

    /** 读屏开关关着：绝不允许发起授权。 */
    @Test
    fun decidePrompt_blockedWhenSwitchOff() {
        val ledger = CaptureAvailabilityPolicy.PromptLedger(
            nowMs = now,
            source = Src.SETTINGS_OFF,
            settingsOff = true
        )

        assertEquals(
            CaptureAvailabilityPolicy.PromptVerdict.BLOCKED_BY_SWITCH,
            CaptureAvailabilityPolicy.decidePrompt(ledger)
        )
        assertFalse(CaptureAvailabilityPolicy.mayPrompt(CaptureAvailabilityPolicy.decidePrompt(ledger)))
    }

    /** 用户刚点过取消：取消记录不因「又发起了一轮」而失效，30 分钟内不再自动弹。 */
    @Test
    fun decidePrompt_noRepromptAfterUserDeclined() {
        val ledger = CaptureAvailabilityPolicy.PromptLedger(
            nowMs = now,
            source = Src.USER_DECLINED,
            declinedAtMs = now - 30_000L,
            // 旧实现把弹窗记成「没请求过」，promptsInRound=0 时就会再弹；现在看取消记录。
            promptsInRound = 0
        )

        assertEquals(
            CaptureAvailabilityPolicy.PromptVerdict.BLOCKED_BY_USER,
            CaptureAvailabilityPolicy.decidePrompt(ledger)
        )
    }

    /** 弹窗还挂在用户面前 / 刚点完同意正在结算：不能再推一个新的。 */
    @Test
    fun decidePrompt_noSecondPromptWhileRoundIsInFlight() {
        val ledger = CaptureAvailabilityPolicy.PromptLedger(
            nowMs = now,
            source = Src.SYSTEM_REVOKED,
            roundInFlight = true
        )

        assertEquals(
            CaptureAvailabilityPolicy.PromptVerdict.IN_FLIGHT,
            CaptureAvailabilityPolicy.decidePrompt(ledger)
        )
    }

    /** 有限重试：第 1 次允许，第 2 次要等退避，第 3 次直接判「弹够了」。 */
    @Test
    fun decidePrompt_capsPromptsPerRoundWithBackoff() {
        val first = CaptureAvailabilityPolicy.PromptLedger(nowMs = now, promptsInRound = 0)
        assertEquals(CaptureAvailabilityPolicy.PromptVerdict.ALLOW, CaptureAvailabilityPolicy.decidePrompt(first))

        val secondTooSoon = CaptureAvailabilityPolicy.PromptLedger(
            nowMs = now + 1_000L,
            promptsInRound = 1,
            lastPromptAtMs = now
        )
        assertEquals(
            CaptureAvailabilityPolicy.PromptVerdict.BACKOFF,
            CaptureAvailabilityPolicy.decidePrompt(secondTooSoon)
        )

        val secondAfterBackoff = CaptureAvailabilityPolicy.PromptLedger(
            nowMs = now + CaptureAvailabilityPolicy.PROMPT_BACKOFF_BASE_MS,
            promptsInRound = 1,
            lastPromptAtMs = now
        )
        assertEquals(CaptureAvailabilityPolicy.PromptVerdict.ALLOW, CaptureAvailabilityPolicy.decidePrompt(secondAfterBackoff))

        val third = CaptureAvailabilityPolicy.PromptLedger(
            nowMs = now + 10 * CaptureAvailabilityPolicy.PROMPT_BACKOFF_BASE_MS,
            promptsInRound = CaptureAvailabilityPolicy.MAX_PROMPTS_PER_ROUND,
            lastPromptAtMs = now
        )
        assertEquals(CaptureAvailabilityPolicy.PromptVerdict.EXHAUSTED, CaptureAvailabilityPolicy.decidePrompt(third))
    }

    /** 退避是指数增长并封顶，不会变成「每 15 秒催一次」。 */
    @Test
    fun backoffGrowsExponentiallyAndIsCapped() {
        assertEquals(
            15_000L,
            CaptureAvailabilityPolicy.backoffMs(1)
        )
        assertEquals(30_000L, CaptureAvailabilityPolicy.backoffMs(2))
        assertEquals(60_000L, CaptureAvailabilityPolicy.backoffMs(3))
        assertEquals(
            CaptureAvailabilityPolicy.PROMPT_BACKOFF_MAX_MS,
            CaptureAvailabilityPolicy.backoffMs(30)
        )
    }

    /** 被压制的裁定都必须「立即失败」，否则每个手机工具都要空等 60 秒。 */
    @Test
    fun suppressedVerdictsMustNotWaitForConsent() {
        listOf(
            CaptureAvailabilityPolicy.PromptVerdict.EXHAUSTED,
            CaptureAvailabilityPolicy.PromptVerdict.BLOCKED_BY_USER,
            CaptureAvailabilityPolicy.PromptVerdict.BLOCKED_BY_SWITCH
        ).forEach { verdict ->
            assertFalse(
                "$verdict 不该继续等弹窗",
                CaptureAvailabilityPolicy.shouldWaitForConsent(verdict)
            )
        }
        assertTrue(CaptureAvailabilityPolicy.shouldWaitForConsent(CaptureAvailabilityPolicy.PromptVerdict.ALLOW))
        assertTrue(CaptureAvailabilityPolicy.shouldWaitForConsent(CaptureAvailabilityPolicy.PromptVerdict.IN_FLIGHT))
    }

    /** 用户重新打开开关，比这更早的取消记录就此作废。 */
    @Test
    fun reEnablingSwitchClearsOlderDeclineRecord() {
        assertTrue(
            CaptureAvailabilityPolicy.intentStillHolds(atMs = now - 60_000L, enabledAtMs = 0L, nowMs = now)
        )
        assertFalse(
            CaptureAvailabilityPolicy.intentStillHolds(
                atMs = now - 60_000L,
                enabledAtMs = now - 1_000L,
                nowMs = now
            )
        )
    }

    // ─────────────────── 关闭即刻可知 ───────────────────

    /** 三种来源都要有一句能转达给 agent 的话，且都必须禁止「声称看到屏幕」与「等着自动再弹」。 */
    @Test
    fun closeNoticeCoversAllThreeSources() {
        listOf(Src.SETTINGS_OFF, Src.USER_DECLINED, Src.SYSTEM_REVOKED).forEach { source ->
            val notice = CaptureAvailabilityPolicy.noticeFor(source, "测试细节")
            assertNotNull("$source 必须有转达给 agent 的话", notice)
            assertTrue(notice!!.contains("测试细节"))
            assertTrue("$source 要说明不能再当作看到屏幕", notice.contains("屏幕"))
            assertTrue("$source 要堵住「自动再弹授权」的预期", notice.contains("授权"))
        }
    }

    /** 「从没开过」的正常首次弹窗不是「被关闭」，不该产生通知。 */
    @Test
    fun normalFirstPromptProducesNoNotice() {
        assertNull(CaptureAvailabilityPolicy.noticeFor(Src.NEVER_OPENED))
        assertNull(CaptureAvailabilityPolicy.noticeFor(Src.NONE))
        assertNull(CaptureAvailabilityPolicy.noticeKey(Src.NEVER_OPENED, 3L))
    }

    /** 去重按「来源 + 代次」：同一次关闭只说一遍，重新授权后又断要再说一遍。 */
    @Test
    fun noticeKeyDedupesWithinOneSessionOnly() {
        val first = CaptureAvailabilityPolicy.noticeKey(Src.SYSTEM_REVOKED, 7L)
        assertEquals("SYSTEM_REVOKED#7", first)
        assertFalse(CaptureAvailabilityPolicy.shouldNotify(first, first))
        assertTrue(CaptureAvailabilityPolicy.shouldNotify(first, CaptureAvailabilityPolicy.noticeKey(Src.SYSTEM_REVOKED, 8L)))
    }

    /** 单测意义上的 relay 行为：同键第二次入队被去重，drain 取一次即清。 */
    @Test
    fun noticeRelayKeepsLatestOneShotNotice() {
        CaptureNoticeRelay.clearForSession()
        assertTrue(CaptureNoticeRelay.offer("USER_DECLINED#1", "第一次取消"))
        assertFalse("同一次关闭不重复入队", CaptureNoticeRelay.offer("USER_DECLINED#1", "重复"))
        assertEquals("第一次取消", CaptureNoticeRelay.drain())
        assertNull("取一次即清", CaptureNoticeRelay.drain())
        assertTrue(CaptureNoticeRelay.offer("SETTINGS_OFF#2", "关掉了"))
        CaptureNoticeRelay.clearForSession()
        assertNull(CaptureNoticeRelay.peek())
    }

    // ─────────────────── 挂到工具返回上 ───────────────────

    /** 采集类工具返回的 JSON 必须仍是合法 JSON：截图附图靠解析取图，前缀拼文字会让它静默失效。 */
    @Test
    fun decorateKeepsJsonObjectValidAndAddsNoticeField() {
        val decorated = CaptureAvailabilityPolicy.decorateToolResult(
            """{"images":[3],"width":1080}""",
            "屏幕采集已关闭"
        )

        val obj = JsonParser.parseString(decorated).asJsonObject
        assertEquals(3, obj.get("images").asJsonArray.get(0).asInt)
        assertEquals("屏幕采集已关闭", obj.get(CaptureAvailabilityPolicy.CAPTURE_NOTICE_FIELD).asString)
    }

    /** `Error: ` 前缀是 AgentService 判定失败的依据，必须原地保留。 */
    @Test
    fun decorateKeepsErrorPrefixAndStaysParseable() {
        val decorated = CaptureAvailabilityPolicy.decorateToolResult(
            """Error: {"code":"SCREEN_CAPTURE_CLOSED","message":"读屏已关闭"}""",
            "不要再声称看到屏幕"
        )

        assertTrue(decorated.startsWith("Error: "))
        val body = JsonParser.parseString(decorated.removePrefix("Error: ")).asJsonObject
        assertEquals("SCREEN_CAPTURE_CLOSED", body.get("code").asString)
        assertEquals("不要再声称看到屏幕", body.get(CaptureAvailabilityPolicy.CAPTURE_NOTICE_FIELD).asString)
    }

    /** 不是 JSON 的结果（纯文本工具）退化为前置一行说明，内容本身不许丢。 */
    @Test
    fun decorateFallsBackToPrefixedLineForPlainText() {
        val decorated = CaptureAvailabilityPolicy.decorateToolResult("已点击 (540, 1200)", "屏幕采集已关闭")

        assertTrue(decorated.startsWith(CaptureAvailabilityPolicy.CAPTURE_NOTICE_MARK))
        assertTrue(decorated.endsWith("已点击 (540, 1200)"))
    }

    /** 没有待转达的话时，返回体一字不改。 */
    @Test
    fun decorateIsNoOpWithoutNotice() {
        assertEquals("""{"a":1}""", CaptureAvailabilityPolicy.decorateToolResult("""{"a":1}""", null))
        assertEquals("""{"a":1}""", CaptureAvailabilityPolicy.decorateToolResult("""{"a":1}""", "  "))
    }
}
