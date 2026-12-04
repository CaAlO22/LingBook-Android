package com.lingji.app.domain.tool.phone

import com.google.gson.JsonObject
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.provider.ProviderRegistry
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.image.ConversationImageStore
import com.lingji.app.domain.tool.paramInt
import com.lingji.app.domain.tool.toolError
import kotlinx.coroutines.delay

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
            "为节省 token，截图会压缩到短边不超过 720px。" +
            "仅在 get_screen 的控件树无法反映界面内容（游戏、画布、复杂 WebView）时使用；普通界面优先 get_screen。" +
            "点击/滑动/返回可能触发界面切换或加载：需要确认跳转结果时，用 wait_ms 延迟 1000~2000ms 再截图；" +
            "若画面仍是旧的，加大 wait_ms 重拍，确认画面确实未变化前不要重复点击。" +
            "需要视觉模型与用户屏幕捕获授权。截图内容会发送给当前 AI 模型，涉及隐私界面先征得用户同意。" +
            "看到截图后，用 click 的 x/y 坐标点击（坐标按这张截图的像素，工具会自动换算成屏幕坐标）。"

    override val parameters: JsonObject = buildJsonObject {
        "type" to "object"
        "properties" to buildJsonObject {
            "wait_ms" to buildJsonObject {
                "type" to "integer"
                "description" to "截图前等待的毫秒数（0~5000），默认 0。页面切换/加载后确认结果时建议 1000~2000；仍看到旧画面可加大后重拍"
            }
        }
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
        // 页面切换/加载需要时间：先等待再取帧，避免截到跳转前的旧画面导致重复点击
        val waitMs = (params.paramInt("wait_ms") ?: 0).coerceIn(0, 5000)
        val startedAt = System.currentTimeMillis()
        if (waitMs > 0) delay(waitMs.toLong())
        val frame = captureManager.capture()
            ?: return toolError(
                ToolErrorCode.EXECUTION_FAILED,
                "未取到屏幕画面",
                "suggestion" to "稍等一秒重试；若持续失败请用户从通知栏停止捕获后重新授权"
            )
        // 信息岛：整步延时 = 等待页面加载 + 取帧压缩，AI 岛据此显示「截屏延时」
        val elapsedMs = System.currentTimeMillis() - startedAt
        val number = imageStore.addImages(listOf(frame.dataUri)).first()
        return buildJsonObject {
            "success" to true
            "image_number" to number
            "image_width" to frame.imageWidth
            "image_height" to frame.imageHeight
            "elapsed_ms" to elapsedMs
            "capture_ms" to frame.captureMs
            "note" to "截图已压缩为 ${frame.imageWidth}x${frame.imageHeight} 并作为图片#$number 附在下一条消息中；" +
                "本次截屏耗时 ${elapsedMs}ms（等待 ${waitMs}ms，取帧压缩 ${frame.captureMs}ms）；" +
                "click/swipe 的坐标直接用这张图的像素，工具会自动换算成屏幕坐标"
        }.toString()
    }
}