package com.lingji.core.agent.windows

import com.lingji.agent.computeruse.CachedPointerFrame
import com.lingji.agent.computeruse.IndexResolution
import com.lingji.agent.computeruse.PageSummary
import com.lingji.agent.computeruse.PointerBounds
import com.lingji.agent.computeruse.PointerDevice
import com.lingji.agent.computeruse.PointerFrame
import com.lingji.agent.computeruse.PointerHit
import com.lingji.agent.tool.ToolErrorCode
import com.lingji.agent.tool.toolError
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO

/**
 * 桌面端点击体系适配：截图/Robot 点击走 [WindowsExecutor]，吸附与页面文本走 UIA 快照。
 * 与安卓共享 [com.lingji.agent.computeruse.ClickTool] / [com.lingji.agent.computeruse.PreClickTool]。
 *
 * 桌面沿用现有「截前台窗口」管线：pre_click 返回的整窗画面不额外裁剪，
 * 落点按窗口左上角换算成图片像素。
 */
class WindowsPointerDevice(
    private val exec: WindowsExecutor,
    private val vision: Boolean
) : PointerDevice {

    @Volatile
    private var cached: CachedPointerFrame? = null

    override suspend fun supportsVision(): Boolean = vision

    override fun toScreenX(imageX: Int): Int = exec.toScreenX(imageX)

    override fun toScreenY(imageY: Int): Int = exec.toScreenY(imageY)

    override fun resolveIndex(index: Int): IndexResolution {
        exec.snapshotValidity()?.let {
            return IndexResolution(
                null,
                toolError(ToolErrorCode.INVALID_PARAMETER, it, "suggestion" to "重新调用 get_screen 获取最新编号")
            )
        }
        val el = exec.snapshotElement(index)
            ?: return IndexResolution(
                null,
                toolError(ToolErrorCode.INVALID_PARAMETER, "编号 $index 超出范围", "suggestion" to "重新 get_screen 获取最新编号")
            )
        return IndexResolution(
            PointerHit(el.name, PointerBounds(el.x, el.y, el.x + el.w, el.y + el.h))
        )
    }

    override fun hitTest(screenX: Int, screenY: Int): PointerHit? {
        if (exec.lastSnapshot() == null) return null
        if (exec.snapshotValidity() != null) return null
        val snap = exec.lastSnapshot() ?: return null
        val el = snap.elements
            .filter {
                screenX >= it.x && screenX < it.x + it.w && screenY >= it.y && screenY < it.y + it.h
            }
            .minByOrNull { it.w.toLong() * it.h }
            ?: return null
        return PointerHit(el.name, PointerBounds(el.x, el.y, el.x + el.w, el.y + el.h))
    }

    override suspend fun captureFrame(): PointerFrame? = exec.captureForegroundWindow()?.toPointerFrame()

    override suspend fun captureMarkedFrame(screenX: Int, screenY: Int): PointerFrame? =
        exec.captureForegroundWindow(screenX, screenY)?.toPointerFrame()

    override suspend fun cachedMarkedFrame(): CachedPointerFrame? {
        val snap = cached ?: return null
        val marked = markDataUri(snap.frame, snap.landingX, snap.landingY) ?: return null
        return CachedPointerFrame(marked, snap.landingX, snap.landingY, snap.hit)
    }

    override fun cacheBeforeClick(frame: PointerFrame?, landingX: Int, landingY: Int, hit: PointerHit?) {
        if (frame != null) cached = CachedPointerFrame(frame, landingX, landingY, hit)
    }

    override suspend fun click(index: Int?, hit: PointerHit?, screenX: Int, screenY: Int): Boolean =
        exec.click(screenX, screenY)

    override suspend fun pageSummary(): PageSummary {
        val window = exec.foregroundWindow() ?: return PageSummary("", "", emptyList())
        val texts = runCatching {
            exec.snapshot()?.texts?.take(TEXT_LIMIT)?.map { it.take(TEXT_CHARS) }
        }.getOrNull().orEmpty()
        return PageSummary(window.title, window.process, texts)
    }

    private companion object {
        const val TEXT_LIMIT = 6
        const val TEXT_CHARS = 40

        /** 在已压缩的画面上补画落点（pre_click 回放）。 */
        fun markDataUri(frame: PointerFrame, screenX: Int, screenY: Int): PointerFrame? = runCatching {
            val bytes = Base64.getDecoder().decode(frame.dataUri.substringAfter(','))
            val decoded = ImageIO.read(ByteArrayInputStream(bytes)) ?: return null
            val image: BufferedImage = BufferedImage(decoded.width, decoded.height, BufferedImage.TYPE_INT_RGB)
            image.createGraphics().apply {
                drawImage(decoded, 0, 0, null)
                drawPointerMarker(
                    this,
                    (screenX - frame.originX).toDouble() * decoded.width / frame.screenWidth,
                    (screenY - frame.originY).toDouble() * decoded.height / frame.screenHeight,
                    decoded.width,
                    decoded.height
                )
                dispose()
            }
            val out = ByteArrayOutputStream()
            ImageIO.write(image, "jpg", out)
            PointerFrame(
                "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(out.toByteArray()),
                image.width,
                image.height,
                frame.screenWidth,
                frame.screenHeight,
                frame.originX,
                frame.originY
            )
        }.getOrNull()
    }
}

private fun ScreenshotFrame.toPointerFrame(): PointerFrame = PointerFrame(
    dataUri = dataUri,
    width = width,
    height = height,
    screenWidth = window.w,
    screenHeight = window.h,
    originX = window.x,
    originY = window.y
)
