package com.lingji.core.agent.windows

import com.google.gson.JsonObject
import com.lingji.agent.image.ImageStore
import com.lingji.agent.tool.Tool
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.buildJsonArray
import com.lingji.agent.tool.buildJsonObject
import com.lingji.agent.tool.missingParameter
import com.lingji.agent.tool.paramInt
import com.lingji.agent.tool.paramString
import com.lingji.agent.tool.toolError
import com.lingji.core.llm.LLMService
import com.lingji.core.model.AISettings
import com.lingji.core.provider.ProviderRegistry
import kotlinx.coroutines.delay

/**
 * 桌面 Windows 工具族：与手机端同名同参同返回，差异只在实现层。
 *
 * 映射（详见 shared/agent/README.md 与 desktop-spike/agent-reuse-audit/01-tool-mapping.md）：
 * - get_screen/tap/type_text/swipe/global_action/screenshot：UIA + Robot + 剪贴板
 * - open_settings：ms-settings: URI
 * - open_app：URL 走 Chrome（强制渲染器无障碍），否则 `cmd /c start`
 * - share_text：Windows 无系统分享面板，不注册
 * - dial：仅当系统存在 tel: 处理器时注册
 */
object WindowsTools {

    fun create(
        exec: WindowsExecutor,
        imageStore: ImageStore,
        settings: AISettings
    ): List<Tool> = buildList {
        add(OpenApp(exec))
        if (exec.hasTelHandler()) add(Dial(exec))
        add(OpenSettings(exec))
        add(GetScreen(exec))
        add(Tap(exec))
        add(TypeText(exec))
        add(Swipe(exec))
        add(GlobalAction(exec))
        add(Screenshot(exec, imageStore, settings))
    }

    private fun windowError(): String = toolError(
        ToolErrorCode.WINDOW_NOT_FOUND,
        "没有可读取的前台窗口",
        "suggestion" to "先打开目标应用，确认窗口在前台后重试"
    )

    private class OpenApp(private val exec: WindowsExecutor) : Tool {
        override val name = "open_app"
        override val description = "按名称或 URL 启动电脑上的应用/网页。app 传应用名（如「记事本」「chrome」）或完整 URL（http/file，会交给 Chrome 打开）；" +
            "找不到时如实告知，不要编造。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "app" to buildJsonObject { "type" to "string"; "description" to "应用名称、可执行文件名或 URL" }
            }
            "required" to buildJsonArray { +"app" }
        }

        override suspend fun execute(params: JsonObject): String {
            val app = params.paramString("app") ?: return missingParameter("app")
            val isUrl = Regex("^(https?|file)://", RegexOption.IGNORE_CASE).containsMatchIn(app)
            if (isUrl) {
                val window = exec.openUrl(app)
                    ?: return toolError(ToolErrorCode.APP_NOT_FOUND, "找不到 Chrome，无法打开网页", "suggestion" to "先安装 Chrome，或用应用名打开浏览器")
                return buildJsonObject {
                    "success" to true
                    "name" to "Google Chrome"
                    "package" to app
                    "window" to window.title
                }.toString()
            }
            return if (exec.openApp(app)) {
                buildJsonObject { "success" to true; "name" to app; "package" to app }.toString()
            } else {
                toolError(ToolErrorCode.APP_NOT_FOUND, "无法启动「$app」", "suggestion" to "确认应用已安装，或改用可执行文件名")
            }
        }
    }

    private class Dial(private val exec: WindowsExecutor) : Tool {
        override val name = "dial"
        override val description = "打开系统电话应用并填入号码（不会自动拨出，由用户按下呼叫键）。仅在系统存在 tel: 处理器时可用。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "number" to buildJsonObject { "type" to "string"; "description" to "电话号码" }
            }
            "required" to buildJsonArray { +"number" }
        }

        override suspend fun execute(params: JsonObject): String {
            val number = params.paramString("number") ?: return missingParameter("number")
            val ok = runCatching {
                ProcessBuilder("cmd", "/c", "start", "", "tel:$number").start()
                Thread.sleep(700)
                true
            }.getOrDefault(false)
            return if (ok) {
                buildJsonObject { "success" to true; "number" to number; "note" to "电话应用已打开，需用户按下呼叫键" }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "无法打开电话应用", "suggestion" to "确认系统存在 tel: 处理器")
            }
        }
    }

    private object SettingsPages {
        val map = mapOf(
            "accessibility" to "ms-settings:easeofaccess",
            "battery" to "ms-settings:batterysaver",
            "app_details" to "ms-settings:appsfeatures",
            "wifi" to "ms-settings:network-wifi",
            "bluetooth" to "ms-settings:bluetooth",
            "display" to "ms-settings:display",
            "sound" to "ms-settings:sound",
            "storage" to "ms-settings:storagesense",
            "location" to "ms-settings:privacy-location",
            "date" to "ms-settings:dateandtime",
            "notification" to "ms-settings:notifications",
            "developer" to "ms-settings:developers"
        )
    }

    private class OpenSettings(private val exec: WindowsExecutor) : Tool {
        override val name = "open_settings"
        override val description = "打开电脑的系统设置页。page 可选：accessibility（辅助功能）、battery（电池）、app_details（应用和功能）、wifi、bluetooth、display、sound、" +
            "storage、location、date、notification、developer。桌面端会直接打开对应设置页；打开后请用通俗的话说明用户要找到什么、打开哪个开关。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "page" to buildJsonObject {
                    "type" to "string"
                    "enum" to buildJsonArray {
                        +"accessibility"; +"battery"; +"app_details"; +"wifi"; +"bluetooth"
                        +"display"; +"sound"; +"storage"; +"location"; +"date"; +"notification"; +"developer"
                    }
                    "description" to "设置页名称"
                }
            }
            "required" to buildJsonArray { +"page" }
        }

        override suspend fun execute(params: JsonObject): String {
            val page = params.paramString("page") ?: return missingParameter("page")
            val uri = SettingsPages.map[page]
                ?: return toolError(ToolErrorCode.INVALID_PARAMETER, "未知设置页：$page", "suggestion" to "从 description 列出的 page 中选择")
            return if (exec.openSettings(uri)) {
                buildJsonObject {
                    "success" to true
                    "page" to page
                    "requires_user_action" to false
                    "note" to "已在电脑上打开设置页（$uri），请说明用户要找到什么并自行调整"
                }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "打开设置页失败", "suggestion" to "稍后重试")
            }
        }
    }

    private class GetScreen(private val exec: WindowsExecutor) : Tool {
        override val name = "get_screen"
        override val description = "读取当前前台窗口：返回带编号的可操作元素列表（按钮/输入框/可点击项）和窗口文本。" +
            "操控电脑前先调用本工具了解界面，再用 tap(编号) / type_text 操作；界面变化后需重新调用。" +
            "UIA 读不到的界面（Compose 画布、游戏、部分自绘界面）改用 screenshot。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject { }
        }

        override suspend fun execute(params: JsonObject): String {
            val snap = exec.snapshot() ?: return windowError().let {
                toolError(
                    ToolErrorCode.UIA_UNAVAILABLE,
                    "UIA 读不到当前前台窗口",
                    "suggestion" to "改用 screenshot 截图定位；或先打开目标应用窗口"
                )
            }
            val summary = buildString {
                append("当前应用：").append(snap.window.process.ifEmpty { "未知" }).append("（").append(snap.window.title).append("）\n")
                append("【可操作元素】\n")
                if (snap.elements.isEmpty()) append("（无）\n")
                snap.elements.forEach { el ->
                    append('[').append(el.index).append("] ").append(el.type)
                    if (el.name.isNotEmpty()) append(" \"").append(el.name).append('"')
                    if (el.editable) append(" (输入框)")
                    if (el.checkable) append(if (el.checked) " (已选中)" else " (未选中)")
                    append('\n')
                }
                append("【屏幕文本】\n")
                append(snap.texts.joinToString("\n").ifEmpty { "（无）" })
            }.take(6000)
            return buildJsonObject {
                "element_count" to snap.elements.size
                "screen" to summary
            }.toString()
        }
    }

    private class Tap(private val exec: WindowsExecutor) : Tool {
        override val name = "tap"
        override val description = "点击屏幕。优先用 index（get_screen 返回的元素编号，从 1 开始）；" +
            "也可传 x、y 坐标（默认按最近一次 screenshot 的图片像素，工具会换算成屏幕坐标）。点击后界面可能变化，需要时重新 get_screen。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "index" to buildJsonObject { "type" to "integer"; "description" to "get_screen 返回的元素编号（与 x/y 二选一）" }
                "x" to buildJsonObject { "type" to "integer"; "description" to "横坐标像素（与 y 一起传）" }
                "y" to buildJsonObject { "type" to "integer"; "description" to "纵坐标像素" }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            val index = params.paramInt("index")
            val x = params.paramInt("x")
            val y = params.paramInt("y")
            if (index != null) {
                exec.snapshotValidity()?.let {
                    return toolError(ToolErrorCode.INVALID_PARAMETER, it, "suggestion" to "重新调用 get_screen 获取最新编号")
                }
                val el = exec.snapshotElement(index)
                    ?: return toolError(
                        ToolErrorCode.INVALID_PARAMETER,
                        "编号 $index 超出范围",
                        "suggestion" to "重新 get_screen 获取最新编号"
                    )
                return if (exec.click(el.centerX, el.centerY)) {
                    buildJsonObject { "success" to true; "index" to index; "via" to "sendinput" }.toString()
                } else {
                    toolError(ToolErrorCode.EXECUTION_FAILED, "点击失败，界面可能已变化", "suggestion" to "重新 get_screen 后再试")
                }
            }
            if (x != null && y != null) {
                val sx = exec.toScreenX(x)
                val sy = exec.toScreenY(y)
                return if (exec.click(sx, sy)) {
                    buildJsonObject {
                        "success" to true
                        "x" to x
                        "y" to y
                        "screen_x" to sx
                        "screen_y" to sy
                    }.toString()
                } else {
                    toolError(ToolErrorCode.EXECUTION_FAILED, "坐标点击失败", "suggestion" to "确认坐标在窗口范围内")
                }
            }
            return missingParameter("index", "x + y")
        }
    }

    private class TypeText(private val exec: WindowsExecutor) : Tool {
        override val name = "type_text"
        override val description = "向当前聚焦的输入框输入文本（替换原有内容）。没有聚焦输入框时，" +
            "先 tap 点击目标输入框再调用本工具。中文通过剪贴板粘贴完成。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "text" to buildJsonObject { "type" to "string"; "description" to "要输入的文本" }
            }
            "required" to buildJsonArray { +"text" }
        }

        override suspend fun execute(params: JsonObject): String {
            val text = params.paramString("text") ?: return missingParameter("text")
            return if (exec.pasteText(text)) {
                buildJsonObject { "success" to true; "text" to text }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "输入失败，输入框可能已失焦", "suggestion" to "先 tap 输入框后再试")
            }
        }
    }

    private class Swipe(private val exec: WindowsExecutor) : Tool {
        override val name = "swipe"
        override val description = "在窗口内滑动或滚动。direction 可选 up / down（鼠标滚轮滚动页面）、left / right（窗口中部横向拖动）；" +
            "也可传 x1、y1、x2、y2 自定义起止坐标（默认按最近一次 screenshot 的图片像素，自动换算）。" +
            "duration_ms 控制手势时长（默认 300，越大越慢）。"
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
            val durationMs = (params.paramInt("duration_ms") ?: 300).coerceIn(50, 3000).toLong()
            val direction = params.paramString("direction")
            if (direction != null) {
                if (direction !in listOf("up", "down", "left", "right")) {
                    return toolError(ToolErrorCode.INVALID_PARAMETER, "direction 只能是 up/down/left/right", "suggestion" to "改用合法方向或坐标")
                }
                if (direction == "up" || direction == "down") {
                    return if (exec.scroll(direction)) {
                        buildJsonObject { "success" to true }.toString()
                    } else {
                        toolError(ToolErrorCode.EXECUTION_FAILED, "滚动失败", "suggestion" to "稍后重试")
                    }
                }
                val window = exec.foregroundWindow()
                    ?: return toolError(ToolErrorCode.WINDOW_NOT_FOUND, "没有前台窗口", "suggestion" to "先打开目标窗口")
                val cy = window.y + window.h / 2
                val (fromX, toX) = if (direction == "left") {
                    (window.x + window.w * 3 / 4) to (window.x + window.w / 4)
                } else {
                    (window.x + window.w / 4) to (window.x + window.w * 3 / 4)
                }
                return if (exec.drag(fromX, cy, toX, cy, durationMs)) {
                    buildJsonObject { "success" to true }.toString()
                } else {
                    toolError(ToolErrorCode.EXECUTION_FAILED, "滑动失败", "suggestion" to "稍后重试")
                }
            }
            val x1 = params.paramInt("x1")
            val y1 = params.paramInt("y1")
            val x2 = params.paramInt("x2")
            val y2 = params.paramInt("y2")
            if (x1 == null || y1 == null || x2 == null || y2 == null) {
                return missingParameter("direction", "x1 + y1 + x2 + y2")
            }
            val ok = exec.drag(exec.toScreenX(x1), exec.toScreenY(y1), exec.toScreenX(x2), exec.toScreenY(y2), durationMs)
            return if (ok) {
                buildJsonObject { "success" to true }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "滑动失败", "suggestion" to "稍后重试")
            }
        }
    }

    private class GlobalAction(private val exec: WindowsExecutor) : Tool {
        override val name = "global_action"
        override val description = "执行系统级动作：back（浏览器后退）、home（显示桌面）、recents（切换窗口）、notifications（通知中心）。"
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
            val action = params.paramString("action") ?: return missingParameter("action")
            if (action !in listOf("back", "home", "recents", "notifications")) {
                return toolError(ToolErrorCode.INVALID_PARAMETER, "未知动作：$action", "suggestion" to "back / home / recents / notifications 四选一")
            }
            return if (exec.globalAction(action)) {
                buildJsonObject { "success" to true; "action" to action }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "动作执行失败", "suggestion" to "稍后重试")
            }
        }
    }

    private class Screenshot(
        private val exec: WindowsExecutor,
        private val imageStore: ImageStore,
        private val settings: AISettings
    ) : Tool {
        override val name = "screenshot"
        override val description =
            "截取当前前台窗口，截图会作为图片附在下一条消息中供你查看。" +
                "为节省 token，截图会压缩到短边不超过 720px，且只截目标窗口，不截整个桌面。" +
                "仅在 get_screen 的控件树无法反映界面内容（Compose 画布、游戏、复杂自绘界面）时使用；普通界面优先 get_screen。" +
                "需要确认跳转结果时，用 wait_ms 延迟 1000~2000ms 再截图；看到截图后可用 tap 的 x/y 坐标点击（坐标按这张截图的像素，工具会自动换算）。"

        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "wait_ms" to buildJsonObject {
                    "type" to "integer"
                    "description" to "截图前等待的毫秒数（0~5000），默认 0"
                }
            }
        }

        override suspend fun execute(params: JsonObject): String {
            if (!ProviderRegistry.supportsVision(settings.provider, settings.modelName)) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "当前模型不支持视觉，无法查看截图",
                    "suggestion" to "改用 get_screen 读取控件树，或切换到支持视觉的模型"
                )
            }
            val waitMs = (params.paramInt("wait_ms") ?: 0).coerceIn(0, 5000)
            val startedAt = System.currentTimeMillis()
            if (waitMs > 0) delay(waitMs.toLong())
            val frame = exec.captureForegroundWindow()
                ?: return toolError(ToolErrorCode.WINDOW_NOT_FOUND, "未取到窗口画面", "suggestion" to "确认目标窗口在前台后重试")
            val elapsedMs = System.currentTimeMillis() - startedAt
            val number = imageStore.addImages(listOf(frame.dataUri)).first()
            return buildJsonObject {
                "success" to true
                "image_number" to number
                "image_width" to frame.width
                "image_height" to frame.height
                "elapsed_ms" to elapsedMs
                "capture_ms" to frame.captureMs
                "note" to "截图已压缩为 ${frame.width}x${frame.height} 并作为图片#$number 附在下一条消息中；" +
                    "本次截屏耗时 ${elapsedMs}ms（等待 ${waitMs}ms，取帧压缩 ${frame.captureMs}ms）；" +
                    "tap/swipe 的坐标直接用这张图的像素，工具会自动换算成屏幕坐标"
            }.toString()
        }
    }
}
