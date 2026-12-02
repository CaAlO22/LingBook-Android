package com.lingji.app.domain.tool.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.google.gson.JsonObject
import com.lingji.app.data.phone.AccessibilityBridge
import com.lingji.app.data.phone.AgentOverlayController
import com.lingji.app.data.phone.LingjiAccessibilityService
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.missingParameter
import com.lingji.app.domain.tool.paramInt
import com.lingji.app.domain.tool.paramString
import com.lingji.app.domain.tool.toolError
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 无障碍屏幕操控工具。所有工具先检查服务连接，未开启时返回
 * ACCESSIBILITY_DISABLED 并引导 open_settings(accessibility)。
 *
 * 操作模式：get_screen 生成带编号的元素快照 → tap/type_text 按编号操作。
 * 界面变化后旧编号失效，需重新 get_screen。
 */
object ScreenTools {

    private const val MAX_ELEMENTS = 80
    private const val MAX_TEXT_LINES = 60
    private const val MAX_SUMMARY_CHARS = 6000
    // 快照超过该时长视为失效，避免用户已切换界面后仍按旧编号点击
    private const val SNAPSHOT_MAX_AGE_MS = 120_000L

    private fun snapshotInvalidReason(
        snapshot: AccessibilityBridge.Snapshot,
        service: LingjiAccessibilityService
    ): String? {
        val currentPkg = service.rootInActiveWindow?.packageName?.toString()
        if (!currentPkg.isNullOrEmpty() && snapshot.packageName.isNotEmpty() && currentPkg != snapshot.packageName) {
            return toolError(
                ToolErrorCode.INVALID_PARAMETER,
                "屏幕已切换到「$currentPkg」，旧编号已失效",
                "suggestion" to "重新调用 get_screen 获取最新编号"
            )
        }
        if (System.currentTimeMillis() - snapshot.takenAt > SNAPSHOT_MAX_AGE_MS) {
            return toolError(
                ToolErrorCode.INVALID_PARAMETER,
                "屏幕快照已过期（超过 ${SNAPSHOT_MAX_AGE_MS / 1000} 秒）",
                "suggestion" to "重新调用 get_screen 获取最新界面"
            )
        }
        return null
    }

    // 信息岛：屏幕操控前先要屏幕共享权限，未授权时统一由 RequireScreenCapture 弹窗并阻止操作
    fun create(
        captureManager: ScreenCaptureManager,
        overlayController: AgentOverlayController
    ): List<Tool> = listOf(
        GetScreen(),
        Tap(captureManager, overlayController),
        TypeText(),
        Swipe(captureManager, overlayController),
        GlobalAction()
    ).map { RequireScreenCapture(it, captureManager) }

    private fun disabledError(): String = toolError(
        ToolErrorCode.ACCESSIBILITY_DISABLED,
        "灵记无障碍服务未开启，无法读取或操控屏幕",
        "suggestion" to "调用 open_settings(page=\"accessibility\") 为用户准备「前往设置」按钮，并说明要在「已下载的服务/应用」中开启「灵记」；按钮需用户自己点击，开启后重试"
    )

    private fun service(): LingjiAccessibilityService? = AccessibilityBridge.service()

    private fun nodeLabel(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) return text
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotEmpty()) return desc
        return node.viewIdResourceName?.substringAfterLast('/') ?: ""
    }

    private fun isEditable(node: AccessibilityNodeInfo): Boolean =
        node.isEditable || node.className?.toString()?.contains("EditText") == true

    private suspend fun performGesture(service: LingjiAccessibilityService, path: Path, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                .build()
            val dispatched = service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) cont.resume(false)
        }

    private fun tapPath(x: Float, y: Float): Path = Path().apply { moveTo(x, y) }

    private class GetScreen : Tool {
        override val name = "get_screen"
        override val description = "读取当前手机屏幕：返回带编号的可操作元素列表（按钮/输入框/可点击项）和屏幕文本。" +
            "操控手机前先调用本工具了解界面，再用 tap(编号) / type_text 操作；界面变化后需重新调用。" +
            "需要灵记无障碍服务已开启。控件树无法描述的界面（游戏/画布）改用 screenshot。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject { }
        }

        override suspend fun execute(params: JsonObject): String {
            val service = service() ?: return disabledError()
            val root = service.rootInActiveWindow
                ?: return toolError(
                    ToolErrorCode.EXECUTION_FAILED,
                    "当前没有可读取的窗口（可能锁屏或处于安全界面）",
                    "suggestion" to "确认屏幕亮起且不在银行类安全界面；必要时改用 screenshot"
                )
            val elements = mutableListOf<AccessibilityNodeInfo>()
            val texts = mutableListOf<String>()
            fun walk(node: AccessibilityNodeInfo) {
                if (!node.isVisibleToUser) return
                val label = nodeLabel(node)
                val interactive = node.isClickable || isEditable(node) || node.isCheckable || node.isScrollable
                if (interactive && elements.size < MAX_ELEMENTS) {
                    elements.add(node)
                } else if (!interactive && label.isNotEmpty() && texts.size < MAX_TEXT_LINES) {
                    texts.add(label)
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { walk(it) }
                }
            }
            walk(root)
            val summary = buildString {
                append("当前应用：").append(root.packageName ?: "未知").append('\n')
                append("【可操作元素】\n")
                if (elements.isEmpty()) append("（无）\n")
                elements.forEachIndexed { i, node ->
                    append('[').append(i + 1).append("] ")
                    append(node.className?.toString()?.substringAfterLast('.') ?: "View")
                    val label = nodeLabel(node)
                    if (label.isNotEmpty()) append(" \"").append(label).append('"')
                    if (isEditable(node)) append(" (输入框)")
                    if (node.isCheckable) append(if (node.isChecked) " (已选中)" else " (未选中)")
                    append('\n')
                }
                append("【屏幕文本】\n")
                append(texts.distinct().joinToString("\n").ifEmpty { "（无）" })
            }.take(MAX_SUMMARY_CHARS)
            AccessibilityBridge.setSnapshot(
                AccessibilityBridge.Snapshot(
                    packageName = root.packageName?.toString() ?: "",
                    takenAt = System.currentTimeMillis(),
                    nodes = elements.toList(),
                    summary = summary
                )
            )
            return buildJsonObject {
                "element_count" to elements.size
                "screen" to summary
            }.toString()
        }
    }

    private class Tap(
        private val captureManager: ScreenCaptureManager,
        private val overlayController: AgentOverlayController
    ) : Tool {
        override val name = "tap"
        override val description = "点击屏幕。优先用 index（get_screen 返回的元素编号，从 1 开始）；" +
            "也可传 x、y 坐标（默认按最近一次 screenshot 的图片像素；从未截图时按屏幕像素），" +
            "工具会自动换算成屏幕坐标。点击后界面可能变化，需要时重新 get_screen。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "index" to buildJsonObject { "type" to "integer"; "description" to "get_screen 返回的元素编号（与 x/y 二选一）" }
                "x" to buildJsonObject { "type" to "integer"; "description" to "横坐标像素（与 y 一起传）" }
                "y" to buildJsonObject { "type" to "integer"; "description" to "纵坐标像素" }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val service = service() ?: return disabledError()
            val index = params.paramInt("index")
            val x = params.paramInt("x")
            val y = params.paramInt("y")
            if (index != null) {
                val snapshot = AccessibilityBridge.snapshot()
                    ?: return toolError(ToolErrorCode.INVALID_PARAMETER, "还没有屏幕快照", "suggestion" to "先调用 get_screen")
                snapshotInvalidReason(snapshot, service)?.let { return it }
                if (index < 1 || index > snapshot.nodes.size) {
                    return toolError(
                        ToolErrorCode.INVALID_PARAMETER,
                        "编号 $index 超出范围（当前 1..${snapshot.nodes.size}）",
                        "suggestion" to "重新 get_screen 获取最新编号"
                    )
                }
                val node = snapshot.nodes[index - 1]
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                // 信息岛：悬浮窗标注实际点击位置，用户能看到 agent 点在了哪里
                overlayController.markTap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                // 节点本身不可点击时向上找可点击祖先
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return buildJsonObject { "success" to true; "index" to index }.toString()
                }
                return if (performGesture(service, tapPath(bounds.centerX().toFloat(), bounds.centerY().toFloat()), 50)) {
                    buildJsonObject { "success" to true; "index" to index; "via" to "gesture" }.toString()
                } else {
                    toolError(ToolErrorCode.EXECUTION_FAILED, "点击失败，界面可能已变化", "suggestion" to "重新 get_screen 后再试")
                }
            }
            if (x != null && y != null) {
                val sx = captureManager.toScreenX(x)
                val sy = captureManager.toScreenY(y)
                overlayController.markTap(sx.toFloat(), sy.toFloat())
                return if (performGesture(service, tapPath(sx.toFloat(), sy.toFloat()), 50)) {
                    buildJsonObject {
                        "success" to true
                        "x" to x
                        "y" to y
                        "screen_x" to sx
                        "screen_y" to sy
                    }.toString()
                } else {
                    toolError(ToolErrorCode.EXECUTION_FAILED, "坐标点击失败", "suggestion" to "确认坐标在屏幕范围内")
                }
            }
            return missingParameter("index", "x + y")
        }
    }

    private class TypeText : Tool {
        override val name = "type_text"
        override val description = "向当前聚焦的输入框输入文本（替换原有内容）。没有聚焦输入框时，" +
            "先 tap 点击目标输入框再调用本工具。需要灵记无障碍服务已开启。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "text" to buildJsonObject { "type" to "string"; "description" to "要输入的文本" }
            }
            "required" to buildJsonArray { +"text" }
        }

        override suspend fun execute(params: JsonObject): String {
            val service = service() ?: return disabledError()
            val text = params.paramString("text") ?: return missingParameter("text")
            val root = service.rootInActiveWindow
                ?: return toolError(ToolErrorCode.EXECUTION_FAILED, "当前没有可操作的窗口", "suggestion" to "重新 get_screen")
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: AccessibilityBridge.snapshot()
                    ?.takeIf { snapshotInvalidReason(it, service) == null }
                    ?.nodes?.firstOrNull { isEditable(it) }
                ?: return toolError(
                    ToolErrorCode.OBJECT_NOT_FOUND,
                    "屏幕上没有聚焦的输入框",
                    "suggestion" to "先 get_screen 找到输入框编号，tap 点击聚焦后再输入"
                )
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            return if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                buildJsonObject { "success" to true; "text" to text }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "输入失败，输入框可能已失焦", "suggestion" to "重新 tap 输入框后再试")
            }
        }
    }

    private class Swipe(
        private val captureManager: ScreenCaptureManager,
        private val overlayController: AgentOverlayController
    ) : Tool {
        override val name = "swipe"
        override val description = "在屏幕上执行滑动手势，适用于列表翻页、轮播，以及游戏/画布等没有控件树界面的拖动、拉杆、划屏操作。" +
            "direction 可选 up / down / left / right（按屏幕中部半屏距离滑动），" +
            "也可传 x1、y1、x2、y2 自定义起止坐标（默认按最近一次 screenshot 的图片像素，自动换算）。" +
            "duration_ms 控制手势时长（默认 300，越大越慢），慢速拖动或需要长按拖拽时加大。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "direction" to buildJsonObject {
                    "type" to "string"
                    "enum" to buildJsonArray { +"up"; +"down"; +"left"; +"right" }
                    "description" to "滑动方向（与坐标二选一）"
                }
                "x1" to buildJsonObject { "type" to "integer"; "description" to "起点横坐标" }
                "y1" to buildJsonObject { "type" to "integer"; "description" to "起点纵坐标" }
                "x2" to buildJsonObject { "type" to "integer"; "description" to "终点横坐标" }
                "y2" to buildJsonObject { "type" to "integer"; "description" to "终点纵坐标" }
                "duration_ms" to buildJsonObject {
                    "type" to "integer"
                    "description" to "手势时长（毫秒），默认 300，范围 50~3000；越大滑动越慢"
                }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val service = service() ?: return disabledError()
            val metrics = service.resources.displayMetrics
            val w = metrics.widthPixels.toFloat()
            val h = metrics.heightPixels.toFloat()
            val durationMs = (params.paramInt("duration_ms") ?: 300).coerceIn(50, 3000).toLong()
            val direction = params.paramString("direction")
            val path = Path()
            val startX: Float
            val startY: Float
            val endX: Float
            val endY: Float
            if (direction != null) {
                val cx = w / 2
                val cy = h / 2
                when (direction) {
                    "up" -> { startX = cx; startY = cy + h / 4; endX = cx; endY = cy - h / 4 }
                    "down" -> { startX = cx; startY = cy - h / 4; endX = cx; endY = cy + h / 4 }
                    "left" -> { startX = cx + w / 4; startY = cy; endX = cx - w / 4; endY = cy }
                    "right" -> { startX = cx - w / 4; startY = cy; endX = cx + w / 4; endY = cy }
                    else -> return toolError(ToolErrorCode.INVALID_PARAMETER, "direction 只能是 up/down/left/right", "suggestion" to "改用合法方向或坐标")
                }
            } else {
                val x1 = params.paramInt("x1")
                val y1 = params.paramInt("y1")
                val x2 = params.paramInt("x2")
                val y2 = params.paramInt("y2")
                if (x1 == null || y1 == null || x2 == null || y2 == null) {
                    return missingParameter("direction", "x1 + y1 + x2 + y2")
                }
                startX = captureManager.toScreenX(x1).toFloat()
                startY = captureManager.toScreenY(y1).toFloat()
                endX = captureManager.toScreenX(x2).toFloat()
                endY = captureManager.toScreenY(y2).toFloat()
            }
            path.moveTo(startX, startY)
            path.lineTo(endX, endY)
            // 信息岛：悬浮窗按手势时长同步画出滑动路径，用户能看到滑向哪里
            overlayController.markSwipe(startX, startY, endX, endY, durationMs)
            return if (performGesture(service, path, durationMs)) {
                buildJsonObject { "success" to true }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "滑动失败", "suggestion" to "稍后重试")
            }
        }
    }

    private class GlobalAction : Tool {
        override val name = "global_action"
        override val description = "执行系统级动作：back（返回）、home（回桌面）、recents（最近任务）、notifications（展开通知栏）。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "action" to buildJsonObject {
                    "type" to "string"
                    "enum" to buildJsonArray { +"back"; +"home"; +"recents"; +"notifications" }
                    "description" to "动作名称"
                }
            }
            "required" to buildJsonArray { +"action" }
        }

        override suspend fun execute(params: JsonObject): String {
            val service = service() ?: return disabledError()
            val action = params.paramString("action") ?: return missingParameter("action")
            val globalAction = when (action) {
                "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                else -> return toolError(ToolErrorCode.INVALID_PARAMETER, "未知动作：$action", "suggestion" to "back / home / recents / notifications 四选一")
            }
            return if (service.performGlobalAction(globalAction)) {
                buildJsonObject { "success" to true; "action" to action }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "动作执行失败", "suggestion" to "稍后重试")
            }
        }
    }
}