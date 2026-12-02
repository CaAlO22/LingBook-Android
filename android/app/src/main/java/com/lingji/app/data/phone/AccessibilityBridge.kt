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

    @Volatile
    private var service: LingjiAccessibilityService? = null
    private val snapshot = AtomicReference<Snapshot?>(null)

    fun attach(s: LingjiAccessibilityService) {
        service = s
    }

    fun detach(s: LingjiAccessibilityService) {
        if (service === s) {
            service = null
            snapshot.set(null)
        }
    }

    val isConnected: Boolean get() = service != null

    fun service(): LingjiAccessibilityService? = service

    fun setSnapshot(s: Snapshot) = snapshot.set(s)

    fun snapshot(): Snapshot? = snapshot.get()
}