package com.lingji.app.domain.tool.phone

import com.google.gson.JsonObject
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.phone.ScreenCaptureSessionPolicy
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
            "屏幕没有变化时系统本就不会产生新帧，此时会返回同一帧并在结果里标注 from_cache，这不是失败；" +
            "但标注 stale=true 时说明采集已经很久没送新帧，这张图可能早已不是当前画面，必须用 get_screen 复核。" +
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
        captureManager.captureGateError()?.let { return it }
        // 页面切换/加载需要时间：先等待再取帧，避免截到跳转前的旧画面导致重复点击
        val waitMs = (params.paramInt("wait_ms") ?: 0).coerceIn(0, 5000)
        val startedAt = System.currentTimeMillis()
        if (waitMs > 0) delay(waitMs.toLong())
        val frame = captureManager.capture() ?: return captureManager.captureStatusError()
        // 信息岛：整步延时 = 等待页面加载 + 取帧压缩，AI 岛据此显示「截屏延时」
        val elapsedMs = System.currentTimeMillis() - startedAt
        val number = imageStore.addImages(listOf(frame.dataUri)).first()
        // 屏幕没变化时取不到新帧，服务会把上一帧原样回传。但「没新帧」有两种完全不同的原因，
        // 措辞必须分开：画面确实静止（可以信这张图），还是采集已经不再送帧（这张图不能当现状）。
        val stale = frame.fromCache && ScreenCaptureSessionPolicy.isRetainedFrameStale(frame.frameAgeMs)
        val cacheNote = when {
            !frame.fromCache -> ""
            stale -> "本次没有取到新帧，返回的是 ${frame.frameAgeMs / 1000} 秒前的同一帧，" +
                "且这段时间系统一直没有再送帧——画面可能早就切换了，不能当成当前屏幕。" +
                "别按这张图的坐标点击：先改用 get_screen 读控件树核对现状，" +
                "仍对不上就提醒用户屏幕共享可能已被系统收回、需要在弹窗里重新点「开始捕获」。"
            else -> "画面自上次截图后没有变化，本次返回的是 ${frame.frameAgeMs / 1000} 秒前的同一帧" +
                "（同一显示代次，坐标仍然有效），不必重复截图。"
        }
        return buildJsonObject {
            "success" to true
            "image_number" to number
            "image_width" to frame.imageWidth
            "image_height" to frame.imageHeight
            "elapsed_ms" to elapsedMs
            "capture_ms" to frame.captureMs
            "from_cache" to frame.fromCache
            "frame_age_ms" to frame.frameAgeMs
            // 陈旧兜底帧：模型必须把它当「来历不明的旧画面」，不能当现状
            "stale" to stale
            "note" to "截图已压缩为 ${frame.imageWidth}x${frame.imageHeight} 并作为图片#$number 附在下一条消息中；" +
                "本次截屏耗时 ${elapsedMs}ms（等待 ${waitMs}ms，取帧压缩 ${frame.captureMs}ms）；" +
                cacheNote +
                "click/swipe 的坐标直接用这张图的像素，工具会自动换算成屏幕坐标"
        }.toString()
    }
}