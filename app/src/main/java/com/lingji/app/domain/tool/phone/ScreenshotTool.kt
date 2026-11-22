package com.lingji.app.domain.tool.phone

import com.google.gson.JsonObject
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.provider.ProviderRegistry
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.image.ConversationImageStore
import com.lingji.app.domain.tool.toolError

/**
 * 截屏视觉补盲轨：控件树（get_screen）描述不了的界面交给视觉模型看截图。
 * 截图存入对话图片存储并编号，agent loop 随后把它作为多模态消息注入，
 * 模型在下一轮即可「看到」屏幕。
 */
class ScreenshotTool(
    private val captureManager: ScreenCaptureManager,
    private val imageStore: ConversationImageStore,
    private val settingsRepository: SettingsRepository
) : Tool {

    override val name = "screenshot"
    override val description =
        "截取当前手机屏幕，截图会作为图片附在下一条消息中供你查看。" +
            "仅在 get_screen 的控件树无法反映界面内容（游戏、画布、复杂 WebView）时使用；普通界面优先 get_screen。" +
            "需要视觉模型与用户屏幕捕获授权。截图内容会发送给当前 AI 模型，涉及隐私界面先征得用户同意。" +
            "看到截图后，用 tap 的 x/y 坐标点击（坐标按截图像素）。"

    override val parameters: JsonObject = buildJsonObject {
        "type" to "object"
        "properties" to buildJsonObject { }
    }

    override suspend fun execute(params: JsonObject): String {
        val settings = settingsRepository.getSettingsOnce()
        if (!ProviderRegistry.supportsVision(settings.provider, settings.modelName)) {
            return toolError(
                ToolErrorCode.INVALID_PARAMETER,
                "当前模型不支持视觉，无法查看截图",
                "suggestion" to "改用 get_screen 读取控件树，或请用户在设置中切换到支持视觉的模型"
            )
        }
        if (!captureManager.isCapturing) {
            captureManager.requestConsent()
            return toolError(
                ToolErrorCode.SCREEN_CAPTURE_DISABLED,
                "屏幕捕获未开启，已向用户弹出授权请求",
                "suggestion" to "请用户在弹窗中允许屏幕捕获，授权完成后重试本工具"
            )
        }
        val dataUri = captureManager.capture()
            ?: return toolError(
                ToolErrorCode.EXECUTION_FAILED,
                "未取到屏幕画面",
                "suggestion" to "稍等一秒重试；若持续失败请用户从通知栏停止捕获后重新授权"
            )
        val number = imageStore.addImages(listOf(dataUri)).first()
        return buildJsonObject {
            "success" to true
            "image_number" to number
            "note" to "截图已作为图片#$number 附在下一条消息中，请查看后决定下一步操作"
        }.toString()
    }
}