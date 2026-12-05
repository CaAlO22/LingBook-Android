package com.lingji.app.data.phone

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import com.lingji.app.data.agent.AgentRunNotifier
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 灵记无障碍服务：读屏（控件树）与代为点击/输入/手势。
 * 采用拉模式——不监听事件流，工具调用时主动取 rootInActiveWindow，
 * 避免后台持续回调的电量与隐私开销。
 * 同时承载全局 AI 运行悬浮岛（TYPE_ACCESSIBILITY_OVERLAY）与运行状态通知。
 */
@AndroidEntryPoint
class LingjiAccessibilityService : AccessibilityService() {

    @Inject lateinit var overlayController: AgentOverlayController
    @Inject lateinit var runNotifier: AgentRunNotifier

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBridge.attach(this)
        overlayController.attach(this)
        runNotifier.start()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 拉模式：控件树仍在工具调用时主动读取；
        // 只记录窗口切换，用于 click/pre_click 返回当前页标题与 Activity。
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString().orEmpty()
            // 忽略灵记自己的窗口（悬浮岛/弹窗），否则会把当前页信息覆盖成灵记。
            if (pkg.isEmpty() || pkg == packageName) return
            val activity = event.className?.toString().orEmpty()
            val title = event.text?.firstOrNull { it.isNotBlank() }?.toString().orEmpty()
            AccessibilityBridge.setWindowInfo(pkg, activity, title)
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        runNotifier.stop()
        overlayController.detach()
        AccessibilityBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        runNotifier.stop()
        overlayController.detach()
        AccessibilityBridge.detach(this)
        super.onDestroy()
    }
}
