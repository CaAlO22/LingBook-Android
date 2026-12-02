package com.lingji.app.data.phone

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 灵记无障碍服务：读屏（控件树）与代为点击/输入/手势。
 * 采用拉模式——不监听事件流，工具调用时主动取 rootInActiveWindow，
 * 避免后台持续回调的电量与隐私开销。
 * 同时承载全局 AI 运行悬浮岛（TYPE_ACCESSIBILITY_OVERLAY）。
 */
@AndroidEntryPoint
class LingjiAccessibilityService : AccessibilityService() {

    @Inject lateinit var overlayController: AgentOverlayController

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBridge.attach(this)
        overlayController.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 拉模式：不处理事件流
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        overlayController.detach()
        AccessibilityBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        overlayController.detach()
        AccessibilityBridge.detach(this)
        super.onDestroy()
    }
}
