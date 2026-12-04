package com.lingji.app.data.phone

import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicReference

/**
 * 无障碍服务与工具层之间的桥。服务由系统绑定/解绑，工具层通过这里拿当前实例；
 * 未连接时所有屏幕工具返回 ACCESSIBILITY_DISABLED 引导开启。
 *
 * get_screen 生成的元素快照也存在这里：tap 按编号点击时复用同一批节点引用，
 * 界面变化后节点可能失效，performAction 失败即提示重新 get_screen。
 */
object AccessibilityBridge {

    data class Snapshot(
        val packageName: String,
        val takenAt: Long,
        val nodes: List<AccessibilityNodeInfo>,
        val summary: String
    )

    /** 最近一次窗口切换事件，用于 click/pre_click 返回当前页标题与 Activity。 */
    data class WindowInfo(
        val packageName: String,
        val activity: String,
        val title: String
    )

    @Volatile
    private var service: LingjiAccessibilityService? = null
    /** 各应用最近一次窗口切换事件；按包名保存，避免输入法/悬浮窗事件覆盖目标应用。 */
    private val windowInfos = object : LinkedHashMap<String, WindowInfo>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WindowInfo>?): Boolean =
            size > 8
    }
    private val snapshot = AtomicReference<Snapshot?>(null)

    fun attach(s: LingjiAccessibilityService) {
        service = s
    }

    fun detach(s: LingjiAccessibilityService) {
        if (service === s) {
            service = null
            snapshot.set(null)
            windowInfos.clear()
        }
    }

    val isConnected: Boolean get() = service != null

    fun service(): LingjiAccessibilityService? = service

    fun setSnapshot(s: Snapshot) = snapshot.set(s)

    fun snapshot(): Snapshot? = snapshot.get()

    /** 无障碍服务在窗口切换事件里更新，供 click/pre_click 返回当前页标题与 Activity。 */
    @Synchronized
    fun setWindowInfo(packageName: String, activity: String, title: String) {
        windowInfos[packageName] = WindowInfo(packageName, activity, title)
    }

    /** 取指定应用的最近一次窗口信息；传 null 时返回最后更新的那条。 */
    @Synchronized
    fun windowInfo(packageName: String? = null): WindowInfo? =
        if (packageName == null) windowInfos.values.lastOrNull() else windowInfos[packageName]
}