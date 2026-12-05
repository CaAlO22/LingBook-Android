package com.lingji.app.data.phone

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 悬浮岛「临时收起」的原因。
 *
 * 悬浮岛现在自己接收点击（岛上有停止按钮），因此它既会挡住落在岛内的目标控件，
 * 也会把 dispatchGesture 注入的触摸抢走；截图时它还会被录进画面。
 * 这两种冲突需要不同的收尾范围，所以按原因区分策略。
 */
enum class SuppressReason {

    /** MediaProjection 取帧：岛与手势标注都不能出现在画面里。 */
    ScreenCapture,

    /** 无障碍 dispatchGesture：整段手势期间岛都必须收起，不能拦截注入的触摸。 */
    Gesture
}

/**
 * 一段笔画在手势时间轴上的位置：相对手势起点的延迟与自身时长。
 * 与 android.graphics.Path 解耦，好让「该隐藏多久」这条策略能在 JVM 单测里直接验证。
 */
data class GestureStroke(val startDelayMs: Long, val durationMs: Long) {

    /** 这一段抬起的时刻。 */
    val endMs: Long get() = startDelayMs + durationMs
}

/** 抑制期间悬浮岛的外观。 */
data class IslandAppearance(
    val islandVisible: Boolean,
    val islandTouchable: Boolean,
    /** 手势标注层（点按圆圈、滑动轨迹）是否保留：手势期间它是用户看懂动作的唯一反馈。 */
    val markersVisible: Boolean
) {
    companion object {
        /** 无抑制时的常态：岛可见、岛自己接收点击、标注层照常显示。 */
        val Shown = IslandAppearance(islandVisible = true, islandTouchable = true, markersVisible = true)
    }
}

/** 单个原因对外观的要求；多个原因并发时取并集（任一要求收起就收起）。 */
data class SuppressRule(
    val hideIsland: Boolean,
    val blockIslandTouch: Boolean,
    val hideMarkers: Boolean
)

/**
 * 收起策略：什么情况收起到什么程度、收多久。
 *
 * 关键点是把「恢复时机」交给调用方的完成回调：[gestureHoldMs] 只是**看门狗预算**，
 * 用于回调丢失时兜底，真正的恢复是手势 block 返回（onCompleted/onCancelled）那一刻，
 * 因此长滑动、分段拖拽都能覆盖到最后一段事件结束，而不是固定短暂隐藏。
 */
object OverlaySuppressPolicy {

    /** 截图前等待岛真正消失的时间：隐藏要刷过一帧才生效。 */
    const val CAPTURE_SETTLE_MS = 150L

    /** 手势前等待窗口失去可交互性的时间：比截图短，避免每次点击都多等一帧以上。 */
    const val GESTURE_SETTLE_MS = 60L

    /** 手势结束后额外预留的收尾时间，只用于看门狗预算（目标应用还在处理抬起事件）。 */
    const val GESTURE_TAIL_MS = 250L

    /** 一次截图取帧的保守预算：等待 + acquireLatestImage + 压缩。 */
    const val CAPTURE_HOLD_MS = 4_000L

    /** 预算用完后再多等这么久才判定「完成回调丢了」，避免正常抖动误恢复。 */
    const val WATCHDOG_GRACE_MS = 500L

    /** 看门狗最短等待，防止调用方传 0 时岛一闪而过。 */
    const val MIN_WATCHDOG_MS = 1_000L

    private val rules: Map<SuppressReason, SuppressRule> = mapOf(
        SuppressReason.ScreenCapture to SuppressRule(
            hideIsland = true,
            blockIslandTouch = true,
            hideMarkers = true
        ),
        // 手势期间岛既不能拦截触摸，也不该继续压在目标控件上（用户会以为点/滑没生效），
        // 但标注层要留着：它自己就是全屏穿透层，不会抢事件。
        SuppressReason.Gesture to SuppressRule(
            hideIsland = true,
            blockIslandTouch = true,
            hideMarkers = false
        )
    )

    fun ruleOf(reason: SuppressReason): SuppressRule =
        rules[reason] ?: SuppressRule(hideIsland = true, blockIslandTouch = true, hideMarkers = true)

    /** 合并所有活动原因：只要还有一个原因要求收起，就必须保持收起。 */
    fun appearanceOf(reasons: Set<SuppressReason>): IslandAppearance {
        if (reasons.isEmpty()) return IslandAppearance.Shown
        val active = reasons.map { ruleOf(it) }
        return IslandAppearance(
            islandVisible = active.none { it.hideIsland },
            islandTouchable = active.none { it.blockIslandTouch },
            markersVisible = active.none { it.hideMarkers }
        )
    }

    /**
     * 一次 dispatchGesture 的真实结束时刻。
     *
     * 多段笔画（拖拽、连续滑动）按各自 `startDelay + duration` 排到同一条时间轴上，
     * 必须取最晚结束的那一段，否则前一段抬起就把岛放回来，会挡住后面的移动与抬起事件。
     */
    fun gestureEndMs(strokes: List<GestureStroke>): Long =
        strokes.maxOfOrNull { it.endMs } ?: 0L

    /** 手势需要保持收起的时长（看门狗预算）：最后一段抬起 + 收尾。 */
    fun gestureHoldMs(strokes: List<GestureStroke>): Long =
        gestureEndMs(strokes) + GESTURE_TAIL_MS

    /** 未显式给出时长时的默认预算。 */
    fun defaultHoldMs(reason: SuppressReason): Long = when (reason) {
        SuppressReason.ScreenCapture -> CAPTURE_HOLD_MS
        SuppressReason.Gesture -> gestureHoldMs(listOf(GestureStroke(0L, GESTURE_TAIL_MS)))
    }

    /** 进入抑制后要先等待的时间，让窗口状态真正生效。 */
    fun settleMs(reason: SuppressReason): Long = when (reason) {
        SuppressReason.ScreenCapture -> CAPTURE_SETTLE_MS
        SuppressReason.Gesture -> GESTURE_SETTLE_MS
    }

    /** 预算换算成看门狗等待时长。 */
    fun watchdogDelayMs(holdMs: Long): Long =
        (holdMs + WATCHDOG_GRACE_MS).coerceAtLeast(MIN_WATCHDOG_MS)
}

/**
 * 悬浮岛收起状态的引用计数状态机。
 *
 * 之所以记成「每个原因几层」而不是一个布尔：截图与手势会并发。滑动进行中发起的截图结束时
 * 如果直接把岛恢复，滑动后半程就会被岛挡住；反过来手势先开始、截图插进来时也必须保持隐藏。
 * 计数保证只有最后一个持有者释放才恢复——这就是「恢复过早导致截图里又出现悬浮岛」的防线。
 *
 * 线程安全：登记与释放内部加锁，可在任意线程调用。把窗口真正改起来的动作由调用方的
 * [OverlaySuppressStateMachine.held] 的 `syncAppearance` 负责，它同步的是**当时的最新外观**
 * 而不是变化瞬间的快照，因此并发下多次同步乱序也不会留下过期状态。
 */
class OverlaySuppressStateMachine(
    private val now: () -> Long = { System.currentTimeMillis() }
) {

    private val lock = Any()

    /** 原因 -> 重入层数；用 LinkedHashMap 保留进入顺序，方便日志与断言。 */
    private val holds = LinkedHashMap<SuppressReason, Int>()

    /** 所有活动抑制里最晚的预算到期时刻。 */
    private var deadlineAt = 0L

    var appearance: IslandAppearance = IslandAppearance.Shown
        private set

    /** 外观真正变化的次数；用于确认嵌套调用不会反复抖动窗口。 */
    var changeCount: Int = 0
        private set

    val isSuppressing: Boolean get() = synchronized(lock) { holds.isNotEmpty() }

    /** 是否正处于要求隐藏标注层的抑制中（即截图）：新增的标注要直接跳过，别画进画面。 */
    val hidesMarkers: Boolean get() = !appearance.markersVisible

    fun activeReasons(): Set<SuppressReason> = synchronized(lock) { holds.keys.toSet() }

    /**
     * 进入抑制。
     *
     * @param holdMs 本次动作预计占用时长，用于看门狗兜底（真实恢复仍以释放为准）。
     * @return 外观是否因此变化（调用方据此决定要不要真的动窗口）。
     */
    fun acquire(
        reason: SuppressReason,
        holdMs: Long = OverlaySuppressPolicy.defaultHoldMs(reason)
    ): Boolean = synchronized(lock) {
        holds[reason] = (holds[reason] ?: 0) + 1
        deadlineAt = maxOf(deadlineAt, now() + holdMs.coerceAtLeast(0L))
        refresh()
    }

    /**
     * 释放抑制。重复释放或释放未进入的原因都是安全的空操作，
     * 不会因为协程取消与看门狗竞争而把计数打成负数。
     *
     * 返回值与 [acquire] 同义：只表示**外观是否因此变化**。同原因重入时，
     * 减完还剩持有者就不需要动窗口，此时返回 false；「还有没有人持有」请看 [isSuppressing]。
     */
    fun release(reason: SuppressReason): Boolean = synchronized(lock) {
        val count = holds[reason] ?: return false
        if (count <= 1) holds.remove(reason) else holds[reason] = count - 1
        if (holds.isEmpty()) deadlineAt = 0L
        refresh()
    }

    /** 服务解绑等场景：无条件结束所有抑制，绝不让岛停在收起状态。 */
    fun releaseAll(): Boolean = synchronized(lock) {
        if (holds.isEmpty() && appearance == IslandAppearance.Shown) return false
        holds.clear()
        deadlineAt = 0L
        refresh()
    }

    /**
     * 看门狗到期：只有预算真的用完仍未释放（完成回调丢了、执行协程被杀）才强制恢复。
     * 未到期返回 false，长滑动不会被提前放回来。
     */
    fun expireIfOverdue(): Boolean = synchronized(lock) {
        if (holds.isEmpty()) return false
        if (now() < deadlineAt) return false
        val wasHidden = appearance != IslandAppearance.Shown
        holds.clear()
        deadlineAt = 0L
        refresh() && wasHidden
    }

    /** 下一次看门狗该等多久；没有活动抑制时返回 null。 */
    fun watchdogDelayMs(): Long? = synchronized(lock) {
        if (holds.isEmpty()) return null
        OverlaySuppressPolicy.watchdogDelayMs((deadlineAt - now()).coerceAtLeast(0L))
    }

    private fun refresh(): Boolean {
        val next = OverlaySuppressPolicy.appearanceOf(holds.keys)
        if (next == appearance) return false
        appearance = next
        changeCount++
        return true
    }
}

/**
 * 统一的「临时收起 → 执行 → 恢复」生命周期，截图与无障碍手势共用
 * （[AgentOverlayController.withSuppressed] 是它的薄封装）。
 *
 * 时序：登记抑制 → 同步外观 → 等 [OverlaySuppressPolicy.settleMs] 让窗口状态真正刷过一帧 →
 * 执行 [block] → 释放并再同步一次外观。恢复时机完全由 [block] 返回决定，所以
 * 「挂到 dispatchGesture 完成回调」的滑动手势会一路保持收起到最后一段事件抬起，
 * 而不是按固定短延时提前恢复。
 *
 * [block] 抛异常或被取消都会在 NonCancellable 里释放，不会留下永不恢复的岛；
 * [syncAppearance] 每次同步当前最新外观（幂等），并发嵌套时不会因乱序而提前恢复。
 */
suspend fun <T> OverlaySuppressStateMachine.held(
    reason: SuppressReason,
    holdMs: Long = OverlaySuppressPolicy.defaultHoldMs(reason),
    syncAppearance: suspend () -> Unit = {},
    block: suspend () -> T
): T {
    acquire(reason, holdMs)
    syncAppearance()
    return try {
        val settleMs = OverlaySuppressPolicy.settleMs(reason)
        if (settleMs > 0) delay(settleMs)
        block()
    } finally {
        withContext(NonCancellable) {
            release(reason)
            syncAppearance()
        }
    }
}
