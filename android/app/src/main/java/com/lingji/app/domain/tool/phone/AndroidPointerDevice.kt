package com.lingji.app.domain.tool.phone

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.lingji.agent.computeruse.CachedPointerFrame
import com.lingji.agent.computeruse.IndexResolution
import com.lingji.agent.computeruse.PageSummary
import com.lingji.agent.computeruse.PointerBounds
import com.lingji.agent.computeruse.PointerDevice
import com.lingji.agent.computeruse.PointerFrame
import com.lingji.agent.computeruse.PointerHit
import com.lingji.app.data.phone.AccessibilityBridge
import com.lingji.app.data.phone.AgentOverlayController
import com.lingji.app.data.phone.CapturedFrame
import com.lingji.app.data.phone.InputDisplaySpaceReader
import com.lingji.app.data.phone.PointerTrace
import com.lingji.app.data.phone.ScreenCaptureManager
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.domain.provider.ProviderRegistry
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.toolError

/**
 * 安卓端的点击体系适配：截图与标记走 MediaProjection，命中/吸附走无障碍控件树，
 * 实际点击优先 performAction，失败再退化为手势。共享层 [com.lingji.agent.computeruse.ClickTool]
 * 与 [com.lingji.agent.computeruse.PreClickTool] 不感知这些差异。
 */
internal class AndroidPointerDevice(
    private val captureManager: ScreenCaptureManager,
    private val overlayController: AgentOverlayController,
    private val settingsRepository: SettingsRepository
) : PointerDevice {

    /** 最近一次点击前的画面与实际落点，供 pre_click() 回放。 */
    @Volatile
    private var cached: CachedPointerFrame? = null

    override suspend fun supportsVision(): Boolean {
        val settings = settingsRepository.getSettingsOnce()
        return ProviderRegistry.supportsVision(settings.provider, settings.modelName)
    }

    override fun readyError(): String? =
        if (ScreenTools.service() == null) ScreenTools.disabledError() else null

    override fun coordinateError(): String? = captureManager.coordinateError()

    override fun toScreenX(imageX: Int): Int = captureManager.toScreenX(imageX)

    override fun toScreenY(imageY: Int): Int = captureManager.toScreenY(imageY)

    override fun resolveIndex(index: Int): IndexResolution {
        val service = ScreenTools.service()
            ?: return IndexResolution(null, ScreenTools.disabledError())
        val snapshot = AccessibilityBridge.snapshot()
            ?: return IndexResolution(
                null,
                toolError(ToolErrorCode.INVALID_PARAMETER, "还没有屏幕快照", "suggestion" to "先调用 get_screen")
            )
        ScreenTools.snapshotInvalidReason(snapshot, service)?.let { return IndexResolution(null, it) }
        if (index < 1 || index > snapshot.nodes.size) {
            return IndexResolution(
                null,
                toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "编号 $index 超出范围（当前 1..${snapshot.nodes.size}）",
                    "suggestion" to "重新 get_screen 获取最新编号"
                )
            )
        }
        val node = snapshot.nodes[index - 1]
        val rect = Rect().also { node.getBoundsInScreen(it) }
        return IndexResolution(
            PointerHit(
                text = ScreenTools.nodeLabel(node),
                bounds = PointerBounds(rect.left, rect.top, rect.right, rect.bottom)
            )
        )
    }

    /**
     * 找包含该点的最具体节点：优先可点击/可输入/有文案的节点，取面积最小者；
     * 全屏根容器不参与吸附，避免点空白处被拉到屏幕中心。
     */
    override fun hitTest(screenX: Int, screenY: Int): PointerHit? {
        val service = ScreenTools.service() ?: return null
        val root = service.rootInActiveWindow ?: return null
        // 输入空间以真实显示为准，避免 displayMetrics 扣掉系统栏后面积阈值失真。
        val space = InputDisplaySpaceReader.read(service)
        val screenArea = space.width.toLong() * space.height
        val rect = Rect()
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE

        fun walk(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser) {
                node.getBoundsInScreen(rect)
                if (rect.contains(screenX, screenY)) {
                    val area = rect.width().toLong() * rect.height()
                    val label = ScreenTools.nodeLabel(node)
                    val candidate = node.isClickable || ScreenTools.isEditable(node) ||
                        node.isCheckable || label.isNotEmpty()
                    if (candidate && area < bestArea && area < screenArea * 9 / 10) {
                        best = node
                        bestArea = area
                    }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { walk(it) }
            }
        }
        walk(root)

        val node = best ?: return null
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        return PointerHit(
            text = ScreenTools.nodeLabel(node),
            bounds = PointerBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)
        )
    }

    override suspend fun captureFrame(): PointerFrame? = captureManager.capture()?.toPointerFrame()

    override suspend fun captureMarkedFrame(screenX: Int, screenY: Int): PointerFrame? =
        captureManager.captureMarked(screenX, screenY)?.toPointerFrame()

    override suspend fun cachedMarkedFrame(): CachedPointerFrame? {
        val snap = cached ?: return null
        val source = CapturedFrame(
            dataUri = snap.frame.dataUri,
            imageWidth = snap.frame.width,
            imageHeight = snap.frame.height,
            screenWidth = snap.frame.screenWidth,
            screenHeight = snap.frame.screenHeight
        )
        val marked = captureManager.markCached(source, snap.landingX, snap.landingY) ?: return null
        return CachedPointerFrame(marked.toPointerFrame(), snap.landingX, snap.landingY, snap.hit)
    }

    override fun cacheBeforeClick(frame: PointerFrame?, landingX: Int, landingY: Int, hit: PointerHit?) {
        if (frame != null) cached = CachedPointerFrame(frame, landingX, landingY, hit)
    }

    override suspend fun click(index: Int?, hit: PointerHit?, screenX: Int, screenY: Int): Boolean {
        val service = ScreenTools.service() ?: return false
        PointerTrace.log {
            "tap screen=($screenX,$screenY) via=${if (index != null) "index#$index" else "coordinate"} " +
                "hit=${hit?.let { "${it.text}@${it.bounds.left},${it.bounds.top},${it.bounds.right},${it.bounds.bottom}" } ?: "-"} " +
                captureManager.debugFrameText()
        }
        overlayController.markTap(screenX.toFloat(), screenY.toFloat())
        if (index != null) {
            val node = AccessibilityBridge.snapshot()?.nodes?.getOrNull(index - 1)
            if (node != null) {
                // 节点本身不可点击时向上找可点击祖先
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        }
        return ScreenTools.performGesture(
            service,
            overlayController,
            ScreenTools.tapPath(screenX.toFloat(), screenY.toFloat()),
            TAP_GESTURE_MS
        )
    }

    override suspend fun pageSummary(): PageSummary {
        val service = ScreenTools.service() ?: return PageSummary("", "", emptyList())
        val root = service.rootInActiveWindow ?: return PageSummary("", "", emptyList())
        val pkg = root.packageName?.toString().orEmpty()
        // 窗口信息按包名匹配：输入法、系统弹窗与灵记悬浮窗的事件不会覆盖目标应用。
        val info = AccessibilityBridge.windowInfo(pkg.ifEmpty { null })
        val activity = info?.activity.orEmpty()
        // 标题优先用当前窗口标题（实时），其次事件标题与活动窗口标题。
        val title = runCatching { root.window?.title?.toString().orEmpty() }.getOrDefault("")
            .ifBlank { info?.title.orEmpty() }
            .ifBlank {
                runCatching {
                    service.windows.firstOrNull {
                        val wp = it.root?.packageName?.toString().orEmpty()
                        it.isActive && (wp.isEmpty() || wp == pkg) && !it.title.isNullOrBlank()
                    }?.title?.toString().orEmpty()
                }.getOrDefault("")
            }

        val texts = mutableListOf<String>()
        fun collect(node: AccessibilityNodeInfo) {
            if (texts.size >= PAGE_TEXT_LIMIT || !node.isVisibleToUser) return
            val label = ScreenTools.nodeLabel(node)
            if (label.isNotEmpty() && texts.none { it == label }) {
                texts.add(label.take(PAGE_TEXT_CHARS))
            }
            for (i in 0 until node.childCount) {
                if (texts.size >= PAGE_TEXT_LIMIT) return
                node.getChild(i)?.let { collect(it) }
            }
        }
        collect(root)
        return PageSummary(title, activity, texts)
    }

    private companion object {
        const val PAGE_TEXT_LIMIT = 6
        const val PAGE_TEXT_CHARS = 40

        /** 手势兜底的点按时长：足够被识别为 tap，又不至于拖慢一轮操作。 */
        const val TAP_GESTURE_MS = 50L
    }
}

private fun CapturedFrame.toPointerFrame(): PointerFrame = PointerFrame(
    dataUri = dataUri,
    width = imageWidth,
    height = imageHeight,
    screenWidth = screenWidth,
    screenHeight = screenHeight
)
