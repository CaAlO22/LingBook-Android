package com.lingji.agent.computeruse

import com.google.gson.JsonObject
import com.lingji.agent.image.ImageStore
import com.lingji.agent.tool.Tool
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.buildJsonArray
import com.lingji.agent.tool.buildJsonObject
import com.lingji.agent.tool.missingParameter
import com.lingji.agent.tool.paramInt
import com.lingji.agent.tool.toolError
import kotlinx.coroutines.delay

/** 控件树节点在屏幕上的矩形边界。 */
data class PointerBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

/** 坐标命中的控件节点；text 可能为空（纯图形节点）。 */
data class PointerHit(
    val text: String,
    val bounds: PointerBounds,
    val centerX: Int = bounds.centerX,
    val centerY: Int = bounds.centerY
)

/** 点击/预检后读到的页面信息，只陈述事实，不做是否目标页的自动判断。 */
data class PageSummary(
    val title: String,
    val activity: String,
    val texts: List<String>
)

/**
 * 平台无关的一帧压缩截图。
 * [screenWidth]/[screenHeight] 是截图对应的屏幕区域尺寸，[originX]/[originY] 是该区域
 * 在屏幕上的左上角（安卓恒为 0，桌面为前台窗口左上角），用于回放时换算落点。
 */
data class PointerFrame(
    val dataUri: String,
    val width: Int,
    val height: Int,
    val screenWidth: Int = width,
    val screenHeight: Int = height,
    val originX: Int = 0,
    val originY: Int = 0
)

/** 上一次点击之前的画面与实际落点。 */
data class CachedPointerFrame(
    val frame: PointerFrame,
    val landingX: Int,
    val landingY: Int,
    val hit: PointerHit?
)

/** 按编号解析控件树的结果：hit 与 error 二选一。 */
data class IndexResolution(val hit: PointerHit?, val error: String? = null)

/**
 * 点击体系需要平台提供的能力。安卓与桌面共享 [ClickTool]/[PreClickTool] 的
 * 参数、流程与返回结构，只在截图、标记、控件树命中、实际点击和页面信息上分叉。
 */
interface PointerDevice {
    suspend fun supportsVision(): Boolean

    /** 点击前置条件不满足时返回可直接交给模型的错误 JSON。 */
    fun readyError(): String? = null

    /**
     * 坐标换算不可用时返回错误（例如设备旋转后旧截图坐标失效）。
     * 只拦截 x/y 坐标点击；index 点击不依赖截图，不应被它挡住。
     */
    fun coordinateError(): String? = null

    fun toScreenX(imageX: Int): Int

    fun toScreenY(imageY: Int): Int

    fun resolveIndex(index: Int): IndexResolution

    /** 屏幕坐标命中的最具体控件节点；没有控件树或未命中时返回 null。 */
    fun hitTest(screenX: Int, screenY: Int): PointerHit?

    suspend fun captureFrame(): PointerFrame?

    /** 截取当前画面（不裁剪）并在屏幕坐标处画十字/圆环标记。 */
    suspend fun captureMarkedFrame(screenX: Int, screenY: Int): PointerFrame?

    /** 回放上一次点击前的画面，并在实际落点画标记。 */
    suspend fun cachedMarkedFrame(): CachedPointerFrame?

    fun cacheBeforeClick(frame: PointerFrame?, landingX: Int, landingY: Int, hit: PointerHit?)

    suspend fun click(index: Int?, hit: PointerHit?, screenX: Int, screenY: Int): Boolean

    suspend fun pageSummary(): PageSummary
}

private fun PointerHit.toJson(): JsonObject = buildJsonObject {
    "text" to text
    // 注意：JsonArrayBuilder 的 Number.unaryPlus 会被 Int 内建 unaryPlus 遮蔽，这里显式 add
    "bounds" to com.google.gson.JsonArray().apply {
        add(bounds.left); add(bounds.top); add(bounds.right); add(bounds.bottom)
    }
    "center_x" to centerX
    "center_y" to centerY
}

private fun PageSummary.toJson(): JsonObject = buildJsonObject {
    "title" to title
    "activity" to activity
    "texts" to buildJsonArray { texts.forEach { +it } }
}

/**
 * 点击工具：默认入口。坐标落点在控件树节点内时吸附到节点中心；
 * 点击后返回当前页标题/Activity 与几个关键文本，由模型自行判断是否到达目标页。
 *
 * 不做像素差检测、不自动复拍、不做期望/实际判定，也不自动注入任何提示图片。
 */
class ClickTool(private val device: PointerDevice) : Tool {

    override val name = "click"

    override val description =
        "点击屏幕。默认直接使用本工具。优先用 index（get_screen 返回的元素编号）；" +
            "也可传 x、y 坐标（按最近一次截图的图片像素，工具会换算成屏幕坐标）；" +
            "坐标落在控件树节点内时会吸附到节点中心。点击后返回当前页标题/Activity 和几个关键文本，" +
            "供你自行判断是否到了目标页，工具不会替你做结论。若怀疑坐标没点中，或点击后页面明显不是预期页面，" +
            "先用 pre_click 在目标坐标查看标记图确认或微调，再 click。"

    override val parameters: JsonObject = buildJsonObject {
        "type" to "object"
        "properties" to buildJsonObject {
            "index" to buildJsonObject { "type" to "integer"; "description" to "get_screen 返回的元素编号（与 x/y 二选一）" }
            "x" to buildJsonObject { "type" to "integer"; "description" to "横坐标像素（与 y 一起传）" }
            "y" to buildJsonObject { "type" to "integer"; "description" to "纵坐标像素" }
        }
    }

    override suspend fun execute(params: JsonObject): String {
        device.readyError()?.let { return it }
        val index = params.paramInt("index")
        val x = params.paramInt("x")
        val y = params.paramInt("y")
        val hit: PointerHit?
        val screenX: Int
        val screenY: Int
        when {
            index != null -> {
                val resolved = device.resolveIndex(index)
                resolved.error?.let { return it }
                val target = resolved.hit
                    ?: return toolError(ToolErrorCode.INVALID_PARAMETER, "编号 $index 没有对应元素", "suggestion" to "重新 get_screen")
                hit = target
                screenX = target.centerX
                screenY = target.centerY
            }
            x != null && y != null -> {
                device.coordinateError()?.let { return it }
                val rawX = device.toScreenX(x)
                val rawY = device.toScreenY(y)
                val node = device.hitTest(rawX, rawY)
                hit = node
                screenX = node?.centerX ?: rawX
                screenY = node?.centerY ?: rawY
            }
            else -> return missingParameter("index", "x + y")
        }
        // 只缓存点击前画面，供 pre_click() 回放；失败不影响点击本身
        val before = runCatching { device.captureFrame() }.getOrNull()
        device.cacheBeforeClick(before, screenX, screenY, hit)
        val ok = device.click(index, hit, screenX, screenY)
        if (!ok) {
            return toolError(ToolErrorCode.EXECUTION_FAILED, "点击失败，界面可能已变化", "suggestion" to "重新 get_screen 后再试")
        }
        // 给页面切换留一点时间再读标题/文本；不判断是否到达目标页
        delay(300)
        val page = runCatching { device.pageSummary() }.getOrNull() ?: PageSummary("", "", emptyList())
        return buildJsonObject {
            "success" to true
            "clicked_by" to if (index != null) "index" else "coordinate"
            if (index != null) "index" to index
            if (x != null && index == null) "x" to x
            if (y != null && index == null) "y" to y
            "screen_x" to screenX
            "screen_y" to screenY
            "snapped" to (index == null && hit != null)
            if (hit != null) "hit_node" to hit.toJson()
            "page" to page.toJson()
            "note" to "页面信息为点击后即时读取；是否到达目标页请自行判断，需要时可再用 get_screen、screenshot 或 pre_click 核对"
        }.toString()
    }
}

/**
 * 预检点击位置，不执行点击。
 *
 * - pre_click(x, y)：当前画面截图（不裁剪）+ 目标点十字/圆环标记 + 命中节点文案与边界。
 * - pre_click()：回放上一次 click 之前的画面，并在实际落点画标记。
 */
class PreClickTool(
    private val device: PointerDevice,
    private val imageStore: ImageStore
) : Tool {

    override val name = "pre_click"

    override val description =
        "预检点击位置，不执行点击。传 x、y 时截取当前画面（不裁剪），在目标点画十字/圆环标记，" +
            "并返回该点命中的控件文案与边界（有控件树时）；截图作为图片附在下一条消息，供你确认坐标是否准确，需要微调就改坐标再看。" +
            "不传坐标时回放上一次 click 之前的画面并在实际落点画标记，用于检查刚才是否点偏。" +
            "需要视觉模型与屏幕捕获授权。默认直接 click；怀疑坐标没点中，或点击后页面明显不是预期页面时，再用本工具确认或微调。"

    override val parameters: JsonObject = buildJsonObject {
        "type" to "object"
        "properties" to buildJsonObject {
            "x" to buildJsonObject { "type" to "integer"; "description" to "横坐标像素（与 y 一起传；都省略则回放上次点击前画面）" }
            "y" to buildJsonObject { "type" to "integer"; "description" to "纵坐标像素" }
        }
    }

    override suspend fun execute(params: JsonObject): String {
        if (!device.supportsVision()) {
            return toolError(
                ToolErrorCode.INVALID_PARAMETER,
                "当前模型不支持视觉，无法查看预检截图",
                "suggestion" to "改用 get_screen 读取控件树，或请用户在设置中切换到支持视觉的模型"
            )
        }
        val x = params.paramInt("x")
        val y = params.paramInt("y")
        if (x != null && y != null) {
            device.coordinateError()?.let { return it }
            val screenX = device.toScreenX(x)
            val screenY = device.toScreenY(y)
            val hit = device.hitTest(screenX, screenY)
            val frame = device.captureMarkedFrame(screenX, screenY)
                ?: return toolError(
                    ToolErrorCode.EXECUTION_FAILED,
                    "未取到屏幕画面",
                    "suggestion" to "稍等一秒重试；若持续失败请用户从通知栏停止捕获后重新授权"
                )
            val number = imageStore.addImages(listOf(frame.dataUri)).firstOrNull()
                ?: return toolError(ToolErrorCode.EXECUTION_FAILED, "截图保存失败", "suggestion" to "稍后重试")
            val page = runCatching { device.pageSummary() }.getOrNull() ?: PageSummary("", "", emptyList())
            return buildJsonObject {
                "success" to true
                "mode" to "locate"
                "image_number" to number
                "image_width" to frame.width
                "image_height" to frame.height
                "x" to x
                "y" to y
                "screen_x" to screenX
                "screen_y" to screenY
                "would_snap" to (hit != null)
                if (hit != null) "hit_node" to hit.toJson()
                "page" to page.toJson()
                "note" to "标记图已作为图片#$number 附在下一条消息；标记点是传入坐标，hit_node 是点击时会吸附到的节点；确认后直接 click"
            }.toString()
        }
        if (x != null || y != null) return missingParameter("x + y")

        val cached = device.cachedMarkedFrame()
            ?: return toolError(
                ToolErrorCode.INVALID_PARAMETER,
                "还没有上一次点击的画面可回放",
                "suggestion" to "先用 click 点击，或传入 x、y 做即时预检"
            )
        val number = imageStore.addImages(listOf(cached.frame.dataUri)).firstOrNull()
            ?: return toolError(ToolErrorCode.EXECUTION_FAILED, "截图保存失败", "suggestion" to "稍后重试")
        val page = runCatching { device.pageSummary() }.getOrNull() ?: PageSummary("", "", emptyList())
        return buildJsonObject {
            "success" to true
            "mode" to "replay"
            "image_number" to number
            "image_width" to cached.frame.width
            "image_height" to cached.frame.height
            "landing_x" to cached.landingX
            "landing_y" to cached.landingY
            if (cached.hit != null) "hit_node" to cached.hit.toJson()
            "page" to page.toJson()
            "note" to "这是上一次 click 之前的画面，标记点是当时的实际落点；可据此判断是否点偏"
        }.toString()
    }
}
