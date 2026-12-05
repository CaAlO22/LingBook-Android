package com.lingji.app.data.agent

/**
 * 通知栏该展示哪种状态。
 *
 * 文案必须与真实情况一致：助理只是在思考/回答时不能说「正在操作手机」，
 * 真的在点屏幕/截屏时也不能只写「正在运行」。
 */
enum class AgentNotificationMode {
    /** 没有任何运行，通知不展示（也允许展示时必须撤掉）。 */
    None,

    /** 助理在生成内容，但没有动到设备界面。 */
    Running,

    /** 助理正在读取或操作手机屏幕。 */
    Operating
}

/**
 * 运行通知的纯决策逻辑（无 Android 依赖，便于单测）。
 *
 * 放这里的原因：通知模式由「agent 是否在跑」+「设备工具是否在跑」两个独立来源合成，
 * 之前只看前者，导致普通问答也被写成「正在操作手机」。
 */
object AgentNotificationPolicy {

    /**
     * 最后一次设备操作结束后，「正在操作手机」再多保持一小段时间。
     *
     * 一次手机任务里工具调用是断断续续的（get_screen → 模型思考数秒 → click），
     * 严格跟着单次调用的起止翻转会让你在模型思考的空档里看到文案反复跳；
     * 留出空档后，只要真的转入长时间纯文字回答就会回落到中性文案——
     * 宁可少说「正在操作」，也不要在没操作时报错误导。
     */
    const val DEFAULT_OPERATING_SETTLE_MS = 15_000L

    /**
     * 会真正读到或改动手机界面的工具名（见 PhoneTools / ScreenTools / ScreenshotTool）。
     *
     * 只有这些工具在跑时才算「操作手机」：笔记、记忆、检索、工作流管理等工具，
     * 以及 mcp__ 前缀的外部工具，都不在此列。wait 是纯延时，也不算。
     */
    val DEVICE_TOOL_NAMES: Set<String> = setOf(
        "get_screen",
        "screenshot",
        "click",
        "pre_click",
        "type_text",
        "swipe",
        "global_action",
        "open_app",
        "open_settings",
        "dial",
        "share_text"
    )

    fun isDeviceTool(name: String): Boolean = name in DEVICE_TOOL_NAMES

    /**
     * 合成通知模式。
     *
     * [agentRunning] 是唯一的「要不要占通知栏」开关：应用内运行岛与工作流各自有停止入口，
     * 通知栏只服务 agent 运行（与改造前一致），避免多出一个无法取消的常驻条目。
     */
    fun decide(agentRunning: Boolean, deviceOperating: Boolean): AgentNotificationMode = when {
        !agentRunning -> AgentNotificationMode.None
        deviceOperating -> AgentNotificationMode.Operating
        else -> AgentNotificationMode.Running
    }
}

/**
 * 设备操作计数的纯状态机。
 *
 * 引用计数而不是布尔标记：一次运行里可能并发发起多个工具调用（子代理、并行节点），
 * 任一在飞就不能说「没在操作」；全部落地后再等 [settleMs] 空档才回落。
 */
class DeviceOperationLedger(
    private val settleMs: Long = AgentNotificationPolicy.DEFAULT_OPERATING_SETTLE_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {

    private var inFlight = 0
    private var lastOperationEndAt = Long.MIN_VALUE

    /** 在飞的操作数，仅用于断言与排查泄漏（begin/end 不成对时不会归零）。 */
    val inFlightCount: Int get() = inFlight

    fun begin(name: String) {
        if (!AgentNotificationPolicy.isDeviceTool(name)) return
        inFlight++
    }

    fun end(name: String) {
        if (!AgentNotificationPolicy.isDeviceTool(name)) return
        // 工具在异常路径上可能重复调用 end；计数兜到 0，不允许变负把后续 begin 吃掉
        inFlight = (inFlight - 1).coerceAtLeast(0)
        lastOperationEndAt = clock()
    }

    fun isOperating(): Boolean {
        if (inFlight > 0) return true
        if (lastOperationEndAt == Long.MIN_VALUE) return false
        return clock() - lastOperationEndAt < settleMs
    }

    /** 距回落还有多久；已经回落返回 0，用于安排一次唤醒重算。 */
    fun msUntilSettled(): Long {
        if (inFlight > 0) return Long.MAX_VALUE
        if (lastOperationEndAt == Long.MIN_VALUE) return 0L
        return (settleMs - (clock() - lastOperationEndAt)).coerceAtLeast(0L)
    }

    /** 运行被用户中止、或服务解绑时清空，避免上一次的尾巴拖进下一次运行。 */
    fun reset() {
        inFlight = 0
        lastOperationEndAt = Long.MIN_VALUE
    }
}
