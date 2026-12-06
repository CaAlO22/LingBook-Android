package com.lingji.app.domain.dream

import com.lingji.app.data.agent.AndroidPhoneProfile
import com.lingji.agent.prompt.SystemPromptBuilder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * dream 组装文本的「时刻隐私」回归。
 *
 * 起因（用户实测）：每日整理固定在凌晨 04:30 触发，旧组装会把「当前时间：yyyy-MM-dd HH:mm」
 * 连同素材一起交给模型，日记于是写成「凌晨 4:30 干了这些事」——应用几点跑整理被当成了用户的生活素材。
 * 现在 dream 只拿得到日期；普通对话链路照旧注入【环境】当前时间，不受本修改影响。
 */
class DreamPromptTimePrivacyTest {

    /** 钟点的两种写法：`04:30` 这类数字冒号，以及「4 点」「16 点半」这类中文说法。 */
    private val clockWithColon = Regex("""\d{1,2}\s*[:：]\s*\d{2}""")
    private val spokenClock = Regex("""\d{1,2}\s*点""")

    /** 2026-12-06 04:30，本地时区——dream 每日整理与每周 deep_sleep 的标准触发时刻。 */
    private val runAt: Long = Calendar.getInstance().apply {
        clear()
        set(2026, Calendar.DECEMBER, 6, 4, 30, 0)
    }.timeInMillis

    private val dayFormatter = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    @Test
    fun runInstantReallyIsFourThirty() {
        // 前置自检：样例时刻确实是 04:30，否则下面「提示词里不许出现 04:30」是空断言。
        assertTrue(SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(runAt)) == "04:30")
    }

    @Test
    fun dailyDreamPromptCarriesDateNeverTheClock() {
        val prompt = DreamPrompt.user(
            input = "- 【碎片】今天跑了 5 公里，晚上看了半本书",
            diaryDate = dayFormatter.format(Date(runAt)),
            quota = 1,
            daily = true
        )
        assertTrue(prompt, prompt.contains("2026-12-06"))
        assertFalse("dream 整理不能再出现「当前时间」抬头", prompt.contains("当前时间"))
        assertTrue("日期行要写明不含时刻，堵住模型自己补钟点的空间", prompt.contains("只到日期，应用不提供具体时刻"))
        assertFalse(prompt, clockWithColon.containsMatchIn(prompt))
        assertFalse(prompt, spokenClock.containsMatchIn(prompt))
        assertFalse(prompt, prompt.contains("04:30"))
    }

    @Test
    fun clockPassedIntoDateParamIsStripped() {
        // 堵住可乘之机：dream 的入参只认日期，调用方即使把带钟点的时间串塞进来，也只能剩下 yyyy-MM-dd。
        val daily = DreamPrompt.user(
            input = "- 【碎片】今天跑了 5 公里",
            diaryDate = "2026-12-06 04:30",
            quota = 0,
            daily = true
        )
        assertTrue(daily, daily.contains("本次日记归属日期：2026-12-06（"))
        assertFalse(daily, clockWithColon.containsMatchIn(daily))

        val weekly = DreamPrompt.deepSleepUser(
            runDate = "2026-12-06T04:30",
            diaries = "（暂无）",
            activeHabits = "（暂无）",
            mergeCandidates = "（暂无）"
        )
        assertTrue(weekly, weekly.contains("本次深读日期：2026-12-06（"))
        assertFalse(weekly, clockWithColon.containsMatchIn(weekly))
    }

    @Test
    fun lightDreamPromptWithMemoryContextStillCarriesNoClock() {
        val context = DreamMemoryContext.render(
            profiles = listOf(DreamMemoryContext.Line("p1", "profile", "2026-11-01", "用户养了一只叫团子的猫")),
            maintainable = listOf(DreamMemoryContext.Line("m1", "preference", "2026-11-02", "用户偏好深色模式"))
        )
        val prompt = DreamPrompt.user(
            input = "- 【碎片】明天下午三点要去取体检报告",
            diaryDate = dayFormatter.format(Date(runAt)),
            quota = 0,
            daily = false,
            context = context
        )
        assertTrue(prompt, prompt.contains("用户养了一只叫团子的猫"))
        assertFalse(prompt, clockWithColon.containsMatchIn(prompt))
        assertFalse(prompt, prompt.contains("当前时间"))
    }

    @Test
    fun deepSleepPromptCarriesDateOnly() {
        val prompt = DreamPrompt.deepSleepUser(
            runDate = dayFormatter.format(Date(runAt)),
            diaries = "- [2026-12-01] 跑了 5 公里",
            activeHabits = "- [run.evening] score=0.81；last_seen=2026-12-01；用户常在傍晚跑步",
            mergeCandidates = "（暂无）"
        )
        assertTrue(prompt, prompt.contains("2026-12-01"))
        assertFalse(prompt, prompt.contains("当前时间"))
        assertFalse(prompt, clockWithColon.containsMatchIn(prompt))
        assertFalse(prompt, spokenClock.containsMatchIn(prompt))
    }

    @Test
    fun dreamSystemPromptTellsModelTheRunClockIsUnavailable() {
        // 结构上不给时刻还不够，模型过去会自行编一个「凌晨整理时」的叙述；这里锁住那句提醒。
        assertTrue(DreamPrompt.system, DreamPrompt.system.contains("应用不会告诉你现在几点"))
        assertTrue(
            "deliver_at 的说明要挡住模型自己造钟点",
            DreamPrompt.system.contains("别自己写 HH:mm")
        )
        assertFalse(
            "输出结构不该再要求 HH:mm 这种带时刻的 deliver_at",
            DreamPrompt.system.contains("yyyy-MM-ddTHH:mm")
        )
        assertFalse(DreamPrompt.system, clockWithColon.containsMatchIn(DreamPrompt.system))
    }

    @Test
    fun ordinaryChatPromptStillGetsTheCurrentTime() {
        // 对照：交互链路（AgentLoop → SystemPromptBuilder）保持现状，时刻照常给出。
        val prompt = SystemPromptBuilder.build(
            scope = SystemPromptBuilder.Scope.GLOBAL,
            memories = listOf("profile" to "用户叫小林"),
            assistantEnabled = false,
            device = AndroidPhoneProfile(),
            now = runAt
        )
        assertTrue(prompt, prompt.contains("【环境】当前时间：2026-12-06 04:30"))
    }
}
