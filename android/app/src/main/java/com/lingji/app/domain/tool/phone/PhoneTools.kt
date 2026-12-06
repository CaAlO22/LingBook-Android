package com.lingji.app.domain.tool.phone

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.google.gson.JsonObject
import com.lingji.app.data.phone.AgentOverlayController
import com.lingji.app.data.phone.AgentSettingsRequest
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.image.ConversationImageStore
import com.lingji.app.domain.tool.missingParameter
import com.lingji.app.domain.tool.paramString
import com.lingji.app.domain.tool.toolError

/**
 * 手机操控工具族：
 * - Intent 软操控（零权限）：open_app / dial / share_text / open_settings
 * - 无障碍屏幕操控：get_screen / click / pre_click / type_text / swipe / global_action（见 ScreenTools）
 * - 截屏视觉补盲：screenshot（见 ScreenshotTool）
 */
object PhoneTools {

    fun create(
        context: Context,
        imageStore: ConversationImageStore,
        settingsRepository: SettingsRepository,
        captureManager: ScreenCaptureManager,
        overlayController: AgentOverlayController
    ): List<Tool> = listOf(
        // 信息岛：手机操作前先要屏幕共享权限，避免在看不到屏幕时盲操作
        RequireScreenCapture(OpenApp(context), captureManager),
        Dial(context),
        ShareText(context),
        OpenSettings(context)
    ) + ScreenTools.create(captureManager, overlayController, imageStore, settingsRepository) + listOf(
        ScreenshotTool(captureManager, imageStore, settingsRepository)
    )

    private fun launch(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess

    private class OpenApp(private val context: Context) : Tool {
        override val name = "open_app"
        override val description = "按名称或包名启动手机上的应用。app 传应用名（如「微信」「计算器」）或包名；" +
            "名称匹配到多个应用时返回候选列表，需用户确认后再选。找不到时如实告知，不要编造。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "app" to buildJsonObject { "type" to "string"; "description" to "应用名称或包名" }
            }
            "required" to buildJsonArray { +"app" }
        }

        override suspend fun execute(params: JsonObject): String {
            val query = params.paramString("app") ?: return missingParameter("app")
            val pm = context.packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = pm.queryIntentActivities(launcherIntent, 0)
            val matches = activities.filter { info ->
                val label = info.loadLabel(pm).toString()
                info.activityInfo.packageName.equals(query, ignoreCase = true) ||
                    label.equals(query, ignoreCase = true) ||
                    label.contains(query, ignoreCase = true)
            }.distinctBy { it.activityInfo.packageName }
            if (matches.isEmpty()) {
                return toolError(
                    ToolErrorCode.APP_NOT_FOUND,
                    "手机上找不到名称或包名匹配「$query」的应用",
                    "suggestion" to "与用户确认应用名称；可能是系统组件或未安装"
                )
            }
            if (matches.size > 1) {
                return toolError(
                    ToolErrorCode.AMBIGUOUS_MATCH,
                    "「$query」匹配到 ${matches.size} 个应用，请用户确认要打开哪一个",
                    "candidates" to buildJsonArray {
                        matches.take(8).forEach { info ->
                            +buildJsonObject {
                                "name" to info.loadLabel(pm).toString()
                                "package" to info.activityInfo.packageName
                            }
                        }
                    },
                    "suggestion" to "用户选定后，用其 package 作为 app 参数重新调用"
                )
            }
            val target = matches.first()
            val intent = pm.getLaunchIntentForPackage(target.activityInfo.packageName)
                ?: return toolError(ToolErrorCode.APP_NOT_FOUND, "该应用没有启动入口", "suggestion" to "改用包名重试")
            return if (launch(context, intent)) {
                buildJsonObject {
                    "success" to true
                    "name" to target.loadLabel(pm).toString()
                    "package" to target.activityInfo.packageName
                }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "启动应用失败", "suggestion" to "稍后重试")
            }
        }
    }

    private class Dial(private val context: Context) : Tool {
        override val name = "dial"
        override val description = "打开系统拨号盘并填入号码（不会自动拨出，由用户按下呼叫键）。" +
            "用户说「给 XX 打电话」时，若不知道号码应先询问或从笔记中查找，不要编造号码。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "number" to buildJsonObject { "type" to "string"; "description" to "电话号码" }
            }
            "required" to buildJsonArray { +"number" }
        }

        override suspend fun execute(params: JsonObject): String {
            val number = params.paramString("number") ?: return missingParameter("number")
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}"))
            return if (launch(context, intent)) {
                buildJsonObject { "success" to true; "number" to number; "note" to "拨号盘已打开，需用户按下呼叫键" }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "无法打开拨号盘", "suggestion" to "确认设备有拨号应用")
            }
        }
    }

    private class ShareText(private val context: Context) : Tool {
        override val name = "share_text"
        override val description = "调起系统分享面板分享一段文本，由用户选择目标应用并确认发送。不会自动发给任何人。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "text" to buildJsonObject { "type" to "string"; "description" to "要分享的文本" }
            }
            "required" to buildJsonArray { +"text" }
        }

        override suspend fun execute(params: JsonObject): String {
            val text = params.paramString("text") ?: return missingParameter("text")
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            return if (launch(context, Intent.createChooser(send, null))) {
                buildJsonObject { "success" to true; "note" to "分享面板已打开，需用户选择目标并确认" }.toString()
            } else {
                toolError(ToolErrorCode.EXECUTION_FAILED, "无法打开分享面板", "suggestion" to "稍后重试")
            }
        }
    }

    private class OpenSettings(private val context: Context) : Tool {
        override val name = "open_settings"
        override val description = "在聊天中为用户准备一个「前往设置」按钮。page 可选：accessibility（无障碍，开启灵记屏幕操控权限）、" +
            "battery（电池优化）、app_details（灵记应用详情，自启动/权限管理）、wifi、bluetooth、display、sound、" +
            "storage、location、date、notification、developer。本工具不会立即跳转：" +
            "调用后按钮会出现在输入框上方，由用户读完你的说明后自己点击前往。" +
            "因此调用后必须先用通俗的话说清「到该页面要找到什么、打开哪个开关」，并提醒用户点按钮前往，" +
            "不要说「我已经跳到设置」或「设置页面已打开」。"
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
            if (AgentSettingsRequest.intent(context, page) == null) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "未知设置页：$page",
                    "suggestion" to "从 description 列出的 page 中选择"
                )
            }
            AgentSettingsRequest.request(page)
            return buildJsonObject {
                "success" to true
                "page" to page
                "requires_user_action" to true
                "note" to "「前往设置」按钮已展示给用户，等用户点击后才会跳转；请先说明到了该页面要做什么，不要声称已打开设置"
            }.toString()
        }
    }
}

/**
 * 信息岛：手机操作的屏幕共享前置校验。
 *
 * 没有屏幕捕获时，agent 只能凭控件树盲点，页面切换后看不到结果，表现为长时间空转。
 * 这里在真正操作前拦住并弹出授权说明，等用户允许后再执行；open_settings 不包裹，
 * 否则连引导用户去开启权限都会失败。
 */
internal class RequireScreenCapture(
    private val delegate: Tool,
    private val captureManager: ScreenCaptureManager
) : Tool {

    override val name: String get() = delegate.name
    override val description: String get() = delegate.description
    override val parameters: JsonObject get() = delegate.parameters

    override suspend fun execute(params: JsonObject): String {
        // 读屏总开关是第一道硬闸：此刻旧会话可能还没来得及拆掉，`isCapturing` 仍为真，
        // 但用户已经说过「不要看我的屏幕」，必须立刻返回不可用，而不是继续按画面操作。
        if (!captureManager.isScreenReadEnabled()) return captureManager.captureStatusError()
        if (!captureManager.isCapturing && !captureManager.awaitConsent()) {
            // 等待结束仍未拿到可用会话：按「从没开过」「授权已失效」「刚授权就被中断」「用户取消」
            // 分别给出可执行提示，否则用户只会看到「未授权」，不明白自己明明同意过。
            // 用不带弹窗的措辞：awaitConsent 里已经请求过一次（失败时推的是写明原因的重试弹窗），
            // 这里再推一次只会把用户正看着的弹窗重置。
            return captureManager.captureStatusError()
        }
        return delegate.execute(params)
    }
}