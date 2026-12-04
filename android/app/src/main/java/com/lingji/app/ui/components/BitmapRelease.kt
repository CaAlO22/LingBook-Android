package com.lingji.app.ui.components

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.WeakHashMap

/**
 * 位图所有权与释放时序 —— 聊天 / 笔记 / 工作流共用的唯一一套策略。
 *
 * 崩溃类：`java.lang.RuntimeException: Canvas: trying to use a recycled bitmap`。
 * Compose 一帧的顺序是 recomposition → applyChanges（旧 effect 在这里 dispose）→ measure → draw，
 * 所以在 `DisposableEffect.onDispose` 里直接 `recycle()` 有两种踩法：
 *
 * 1. 读被委托的 `var bitmap`：dispose 时读到的已经是**重组后的新值**（LaunchedEffect 在同一次
 *    applyChanges 里就把 null→位图 赋好了），于是把本帧正要绘制的那张图回收掉。笔记编辑页
 *    “插入图片即崩、重开再崩”就是这一种。
 * 2. 即使捕获了正确实例，上一帧的显示列表可能还压在 RenderThread 里没画完，同帧回收仍然是
 *    use-after-recycle。平台自 API 26 起像素在 native 内存、由 finalizer 释放，官方明确不建议
 *    业务代码手动 `recycle()`。
 *
 * 于是规则收敛成三条，调用方不再各写各的：
 * - **只回收自己解码的实例**：进入共享缓存（快照 LruCache、coil）的图先 [BitmapRelease.adoptShared]
 *   标记，此后任何释放请求都直接忽略；
 * - **释放目标必须是不变量的旧值**：由 [rememberOwnedBitmapState] 在 effect 建立时捕获，
 *   绝不在 onDispose 里回读当前状态；
 * - **真正 recycle 推迟到 dispose 之后的第 N 帧**，让已经提交的绘制跑完。
 *
 * 数据层（截图、导入、压缩）里“本地创建、本地用完就回收”的 `recycle()` 不在本策略范围内：
 * 它们没有绘制方，保持原样即可。
 */

/** 与 `android.graphics.Bitmap` 解耦的最小契约，让释放时序可以在 JVM 单测里跑。 */
internal interface Releaseable {
    /**
     * 用于判断「这张图是不是已经交给共享持有者」的身份键：位图本体自己，而不是本接口的实现。
     * 共享登记表按弱键存，只有键本身被缓存强引用时条目才留得住，所以必须用调用方也持有着的对象。
     */
    val sharedKey: Any?

    val recycled: Boolean
    fun doRecycle()
}

/**
 * 释放队列：登记待释放的自有位图，按帧计数推迟；对共享位图、已回收位图与重复请求免疫。
 * 只在主线程访问（onDispose 与帧回调都在主线程），因此不加锁。
 */
internal class BitmapReleaseQueue(private val framesBeforeRelease: Int = DEFAULT_FRAMES) {

    companion object {
        /** 至少推迟两帧：第一帧走完 draw，第二帧确保 RenderThread 已消费上一帧的显示列表。 */
        const val DEFAULT_FRAMES = 2

        /** 帧回调异常停摆时的兜底上限，宁可提前释放也不能让待释放列表无界增长。 */
        const val MAX_PENDING = 128
    }

    private val pending = ArrayList<Pair<Releaseable, Int>>()

    /** 已交给共享持有者（快照 LruCache、coil 内存缓存）的位图本体：任何释放请求都跳过它。 */
    private val shared = WeakHashMap<Any, Boolean>()

    fun adoptShared(target: Releaseable?) {
        target?.sharedKey?.let { shared[it] = true }
    }

    fun isShared(key: Any?): Boolean = key != null && shared.containsKey(key)

    fun pendingCount(): Int = pending.size

    /** @return true 表示本次请求被受理（进入延迟队列）；false 表示被规则挡下。 */
    fun release(target: Releaseable?): Boolean {
        if (target == null) return false
        if (isShared(target.sharedKey)) return false
        if (target.recycled) return false
        // 按位图本体去重：生产端每次都会包一个新的句柄，比引用相等比不出来。
        val key = target.sharedKey
        if (key != null && pending.any { it.first.sharedKey == key }) return false
        pending += target to framesBeforeRelease.coerceAtLeast(1)
        while (pending.size > MAX_PENDING) {
            val oldest = pending.removeAt(0)
            recycleNow(oldest.first)
        }
        return true
    }

    /** 主线程每帧推进一次；返回本帧实际回收的张数。 */
    fun advanceFrame(): Int {
        if (pending.isEmpty()) return 0
        var released = 0
        var index = 0
        while (index < pending.size) {
            val (target, framesLeft) = pending[index]
            val remaining = framesLeft - 1
            if (remaining <= 0) {
                pending.removeAt(index)
                if (recycleNow(target)) released++
            } else {
                pending[index] = target to remaining
                index++
            }
        }
        return released
    }

    private fun recycleNow(target: Releaseable): Boolean {
        // 排队之后又被转成共享（例如同一张图解码后既进过缓存又走了一次 dispose）：撤销回收。
        if (isShared(target.sharedKey) || target.recycled) return false
        return runCatching { target.doRecycle() }.isSuccess
    }
}

/** 把 `Bitmap` 包装成 [Releaseable]；同一实例的包装按引用相等，能正确去重。 */
private class BitmapHandle(private val bitmap: Bitmap) : Releaseable {
    override val sharedKey: Any get() = bitmap

    override val recycled: Boolean
        get() = runCatching { bitmap.isRecycled }.getOrDefault(true)

    override fun doRecycle() {
        bitmap.recycle()
    }

    override fun equals(other: Any?): Boolean = other is BitmapHandle && other.bitmap === bitmap

    override fun hashCode(): Int = System.identityHashCode(bitmap)
}

/** 面向 Android 的门面：登记共享位图、延迟释放自有位图。 */
object BitmapRelease {

    /** 装了本策略的包里能 grep 到这个 tag，用于确认设备上跑的不是旧包。 */
    const val TAG = "LingjiBitmapRelease"

    private val queue = BitmapReleaseQueue()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pumping = false

    /** 位图被共享缓存接管（快照 LruCache、coil memory cache 等）时调用：此后永不手动回收。 */
    fun adoptShared(bitmap: Bitmap?) {
        if (bitmap == null) return
        runCatching { queue.adoptShared(BitmapHandle(bitmap)) }
    }

    /**
     * 释放一张**自己解码出来**的位图。调用方离开组合、或解码结果无人接盘时走这里。
     * 真正的 `recycle()` 推迟到 [BitmapReleaseQueue.DEFAULT_FRAMES] 帧之后。
     */
    fun releaseOwned(bitmap: Bitmap?) {
        if (bitmap == null) return
        if (!runCatching { queue.release(BitmapHandle(bitmap)) }.getOrDefault(false)) return
        onUi { startPump() }
    }

    /** 只供单测观察队列状态。 */
    internal fun pendingCountForTest(): Int = queue.pendingCount()

    /** 只供单测：手动推进一帧。 */
    internal fun advanceFrameForTest(): Int = queue.advanceFrame()

    /** 已在主线程就直接跑，否则切回主线程；帧回调只能在带 Looper 的线程上取。 */
    private fun onUi(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    /** 只起一条帧回调链，队列清空后自动停下，避免常驻回调。 */
    private fun startPump() {
        if (pumping || queue.pendingCount() == 0) return
        pumping = true
        val step = {
            val released = runCatching { queue.advanceFrame() }.getOrDefault(0)
            if (released > 0) Log.d(TAG, "recycled=$released pending=${queue.pendingCount()}")
            if (queue.pendingCount() > 0) scheduleNext() else pumping = false
        }
        scheduleNext(step)
    }

    private fun scheduleNext(action: (() -> Unit)? = null) {
        val step = action ?: {
            val released = runCatching { queue.advanceFrame() }.getOrDefault(0)
            if (released > 0) Log.d(TAG, "recycled=$released pending=${queue.pendingCount()}")
            if (queue.pendingCount() > 0) scheduleNext() else pumping = false
        }
        val posted = runCatching {
            Choreographer.getInstance().postFrameCallback { step() }
            true
        }.getOrDefault(false)
        if (!posted) {
            // 拿不到 Choreographer 的异常环境：退化为下一轮消息循环，仍然不在本帧回收。
            mainHandler.post(step)
        }
    }
}

/** 自有位图的加载状态：把“还在解码”和“解码失败”分开，调用方不必再自己存一个标志位。 */
sealed interface OwnedBitmapState {
    data object Loading : OwnedBitmapState
    data class Ready(val bitmap: Bitmap) : OwnedBitmapState
    data object Failed : OwnedBitmapState
}

/**
 * 解码并持有一张自有位图，由本策略负责它的生死。
 *
 * [key] 变化或本 composable 离开组合时，effect 释放的是**建立时捕获**的那张位图；
 * 解码协程被取消而结果无人接盘时，由生产端自己登记释放，不留孤儿位图。
 *
 * 注意：来自共享缓存（[com.lingji.app.ui.chat.html.HtmlSnapshotRenderer]、coil）的位图不要走这里
 * ——它们的生死归缓存管；本策略只认自己解码出来的那张。
 */
@Composable
fun rememberOwnedBitmapState(key: Any?, decode: () -> Bitmap?): OwnedBitmapState {
    val state = produceState<OwnedBitmapState>(OwnedBitmapState.Loading, key) {
        value = OwnedBitmapState.Loading
        val decoded = withContext(Dispatchers.IO) { runCatching { decode() }.getOrNull() }
        if (isActive) {
            value = decoded?.let { OwnedBitmapState.Ready(it) } ?: OwnedBitmapState.Failed
        } else {
            BitmapRelease.releaseOwned(decoded)
        }
    }
    val current = state.value
    DisposableEffect(current) {
        // 关键：捕获本键值那张，而不是在 onDispose 里回读 state（那时已经是重组后的新值）。
        val owned = (current as? OwnedBitmapState.Ready)?.bitmap
        onDispose { BitmapRelease.releaseOwned(owned) }
    }
    return current
}

/** [rememberOwnedBitmapState] 的简写：只关心“有图就画”的场景。 */
@Composable
fun rememberDecodedBitmap(source: String?, maxDimension: Int = 720): Bitmap? {
    val state = rememberOwnedBitmapState(source) {
        if (source == null) null else decodeBase64Image(source, maxDimension)
    }
    return (state as? OwnedBitmapState.Ready)?.bitmap
}

/** 绘制前的统一守卫：null 与已回收都不画，宁可少画一帧也不要崩。 */
internal fun Bitmap?.takeIfUsable(): Bitmap? = this?.takeIf { !it.isRecycled }
