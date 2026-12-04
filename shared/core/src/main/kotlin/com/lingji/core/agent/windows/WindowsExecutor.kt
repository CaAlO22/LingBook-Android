package com.lingji.core.agent.windows

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Robot
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.min

/** 前台窗口信息；桌面端以进程名 + 标题代替 Android 的 packageName 判断界面切换。 */
data class ForegroundWindow(
    val hwnd: Long,
    val pid: Long,
    val process: String,
    val title: String,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int
) {
    val identity: String get() = "$process|$title"
}

/** UIA 快照元素（编号从 1 开始，顺序与 get_screen 输出一致）。 */
data class UiElement(
    val index: Int,
    val type: String,
    val name: String,
    val editable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int
) {
    val centerX: Int get() = x + w / 2
    val centerY: Int get() = y + h / 2
}

data class UiSnapshot(
    val window: ForegroundWindow,
    val elements: List<UiElement>,
    val texts: List<String>,
    val takenAt: Long
)

data class ScreenshotFrame(
    val dataUri: String,
    val width: Int,
    val height: Int,
    val captureMs: Long,
    val window: ForegroundWindow
)

/**
 * Windows 执行层（JNA-free）：窗口/控件树/截屏走 PowerShell 与 UIA，
 * 鼠标键盘走 java.awt.Robot，中文输入走剪贴板粘贴。
 *
 * 与 Android 的差异只在实现层：工具名、参数 schema、返回 JSON 由 WindowsTools 保持一致。
 */
class WindowsExecutor {

    private val gson = Gson()
    private val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("windows")

    private var lastSnapshot: UiSnapshot? = null
    private var lastFrame: ScreenshotFrame? = null

    // ───────────────────────── 窗口与控件树 ─────────────────────────

    fun foregroundWindow(): ForegroundWindow? {
        if (!isWindows) return null
        val json = runPowerShellResource("window.ps1") ?: return null
        val obj = runCatching { gson.fromJson(json, JsonObject::class.java) }.getOrNull() ?: return null
        if (obj.get("ok")?.asBoolean != true) return null
        return obj.toForegroundWindow()
    }

    fun snapshot(): UiSnapshot? {
        if (!isWindows) return null
        val json = runPowerShellResource("uia.ps1") ?: return null
        val obj = runCatching { gson.fromJson(json, JsonObject::class.java) }.getOrNull() ?: return null
        if (obj.get("ok")?.asBoolean != true) return null
        val window = obj.toForegroundWindow()
        val elements = mutableListOf<UiElement>()
        obj.getAsJsonArray("elements")?.forEachIndexed { i, e ->
            val el = e.asJsonObject
            elements.add(
                UiElement(
                    index = i + 1,
                    type = el.string("type"),
                    name = el.string("name"),
                    editable = el.boolean("editable"),
                    checkable = el.boolean("checkable"),
                    checked = el.boolean("checked"),
                    x = el.int("x"),
                    y = el.int("y"),
                    w = el.int("w"),
                    h = el.int("h")
                )
            )
        }
        val texts = obj.getAsJsonArray("texts")?.map { it.asString } ?: emptyList()
        val snap = UiSnapshot(window, elements, texts, System.currentTimeMillis())
        lastSnapshot = snap
        return snap
    }

    fun snapshotElement(index: Int): UiElement? = lastSnapshot?.elements?.firstOrNull { it.index == index }

    fun lastSnapshot(): UiSnapshot? = lastSnapshot

    fun snapshotValidity(): String? {
        val snap = lastSnapshot ?: return "还没有屏幕快照"
        val current = foregroundWindow()
        if (current == null || current.identity != snap.window.identity) {
            return "屏幕已切换到「${current?.title ?: "未知窗口"}」，旧编号已失效"
        }
        if (System.currentTimeMillis() - snap.takenAt > 120_000L) return "屏幕快照已过期（超过 120 秒）"
        return null
    }

    // ───────────────────────── 截屏与坐标 ─────────────────────────

    fun captureForegroundWindow(markScreenX: Int? = null, markScreenY: Int? = null): ScreenshotFrame? {
        val window = foregroundWindow() ?: return null
        if (window.w <= 0 || window.h <= 0) return null
        val started = System.currentTimeMillis()
        val robot = Robot()
        val full = robot.createScreenCapture(Rectangle(window.x, window.y, window.w, window.h))
        val captureMs = System.currentTimeMillis() - started
        val scale = minOf(1.0, 720.0 / minOf(full.width, full.height))
        val targetW = (full.width * scale).toInt().coerceAtLeast(1)
        val targetH = (full.height * scale).toInt().coerceAtLeast(1)
        val scaled = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB)
        scaled.createGraphics().apply {
            drawImage(full.getScaledInstance(targetW, targetH, java.awt.Image.SCALE_SMOOTH), 0, 0, null)
            dispose()
        }
        if (markScreenX != null && markScreenY != null) {
            val graphics = scaled.createGraphics()
            drawPointerMarker(
                graphics,
                (markScreenX - window.x).toDouble() * targetW / window.w,
                (markScreenY - window.y).toDouble() * targetH / window.h,
                targetW,
                targetH
            )
            graphics.dispose()
        }
        val bytes = ByteArrayOutputStream().use { out ->
            val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
            ImageIO.createImageOutputStream(out).use { ios ->
                writer.output = ios
                val param = writer.defaultWriteParam.apply {
                    compressionMode = ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = 0.85f
                }
                writer.write(null, IIOImage(scaled, null, null), param)
            }
            writer.dispose()
            out.toByteArray()
        }
        val uri = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes)
        val frame = ScreenshotFrame(uri, targetW, targetH, captureMs, window)
        lastFrame = frame
        return frame
    }

    /** 截图像素 → 屏幕绝对坐标；没有截图时按窗口左上角相对坐标处理。 */
    fun toScreenX(x: Int): Int {
        val frame = lastFrame ?: return x
        return frame.window.x + (x.toDouble() * frame.window.w / frame.width).toInt()
    }

    fun toScreenY(y: Int): Int {
        val frame = lastFrame ?: return y
        return frame.window.y + (y.toDouble() * frame.window.h / frame.height).toInt()
    }

    // ───────────────────────── 鼠标 / 键盘 ─────────────────────────

    fun click(x: Int, y: Int): Boolean = runCatching {
        val robot = Robot()
        robot.mouseMove(x, y)
        robot.delay(60)
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK)
        robot.delay(40)
        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
        true
    }.getOrDefault(false)

    fun drag(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = runCatching {
        val robot = Robot()
        robot.mouseMove(x1, y1)
        robot.delay(60)
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK)
        val steps = (durationMs / 20).toInt().coerceIn(5, 150)
        for (i in 1..steps) {
            val t = i.toDouble() / steps
            robot.mouseMove((x1 + (x2 - x1) * t).toInt(), (y1 + (y2 - y1) * t).toInt())
            robot.delay((durationMs / steps).toInt().coerceAtLeast(1))
        }
        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
        true
    }.getOrDefault(false)

    fun scroll(direction: String): Boolean = runCatching {
        val robot = Robot()
        val window = foregroundWindow()
        if (window != null) robot.mouseMove(window.x + window.w / 2, window.y + window.h / 2)
        val notches = if (direction == "up") 4 else -4
        robot.mouseWheel(notches)
        true
    }.getOrDefault(false)

    fun pasteText(text: String): Boolean = runCatching {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        clipboard.setContents(StringSelection(text), null)
        val robot = Robot()
        // 覆盖原内容，与 Android ACTION_SET_TEXT 的替换语义一致
        robot.keyPress(KeyEvent.VK_CONTROL)
        robot.keyPress(KeyEvent.VK_A)
        robot.keyRelease(KeyEvent.VK_A)
        robot.keyRelease(KeyEvent.VK_CONTROL)
        robot.delay(60)
        robot.keyPress(KeyEvent.VK_CONTROL)
        robot.keyPress(KeyEvent.VK_V)
        robot.keyRelease(KeyEvent.VK_V)
        robot.keyRelease(KeyEvent.VK_CONTROL)
        true
    }.getOrDefault(false)

    fun globalAction(action: String): Boolean = runCatching {
        val robot = Robot()
        when (action) {
            "back" -> combo(robot, KeyEvent.VK_ALT, KeyEvent.VK_LEFT)
            "home" -> combo(robot, KeyEvent.VK_WINDOWS, KeyEvent.VK_D)
            "recents" -> combo(robot, KeyEvent.VK_ALT, KeyEvent.VK_TAB)
            "notifications" -> combo(robot, KeyEvent.VK_WINDOWS, KeyEvent.VK_N)
            else -> return false
        }
        true
    }.getOrDefault(false)

    private fun combo(robot: Robot, modifier: Int, key: Int) {
        robot.keyPress(modifier)
        robot.delay(40)
        robot.keyPress(key)
        robot.delay(40)
        robot.keyRelease(key)
        robot.keyRelease(modifier)
        robot.delay(150)
    }

    // ───────────────────────── 启动应用 / 设置 ─────────────────────────

    /** URL 交给 Chrome（强制开启渲染器无障碍，页面文本才能进入 UIA 树）。 */
    fun openUrl(url: String): ForegroundWindow? {
        val chrome = chromePath() ?: return null
        val profile = File(System.getProperty("java.io.tmpdir"), "lingji-agent-chrome")
        ProcessBuilder(
            chrome.absolutePath,
            "--force-renderer-accessibility",
            "--new-window",
            "--no-first-run",
            "--no-default-browser-check",
            "--user-data-dir=${profile.absolutePath}",
            url
        ).start()
        repeat(12) {
            Thread.sleep(500)
            val window = focusChrome()
            if (window != null) return window
        }
        return null
    }

    /** 把刚启动的 Chrome 窗口切到前台（后台进程直接 SetForegroundWindow 常被系统拦截，改用 AppActivate）。 */
    fun focusChrome(): ForegroundWindow? {
        val json = runPowerShellResource("focus-chrome.ps1") ?: return null
        val obj = runCatching { gson.fromJson(json, JsonObject::class.java) }.getOrNull() ?: return null
        if (obj.get("ok")?.asBoolean != true) return null
        return obj.toForegroundWindow()
    }

    fun openApp(app: String): Boolean = runCatching {
        ProcessBuilder("cmd", "/c", "start", "", app).start()
        Thread.sleep(1200)
        true
    }.getOrDefault(false)

    fun openSettings(uri: String): Boolean = runCatching {
        ProcessBuilder("cmd", "/c", "start", "", uri).start()
        Thread.sleep(700)
        true
    }.getOrDefault(false)

    fun hasTelHandler(): Boolean = runCatching {
        val process = ProcessBuilder("reg", "query", "HKEY_CLASSES_ROOT\\tel\\shell\\open\\command")
            .redirectErrorStream(true)
            .start()
        process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0
    }.getOrDefault(false)

    private fun chromePath(): File? {
        val candidates = listOf(
            "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
            "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
            System.getenv("LOCALAPPDATA")?.let { "$it\\Google\\Chrome\\Application\\chrome.exe" }
        )
        return candidates.filterNotNull().map(::File).firstOrNull { it.isFile }
    }

    // ───────────────────────── PowerShell ─────────────────────────

    private fun runPowerShellResource(name: String): String? = runCatching {
        val script = javaClass.getResourceAsStream("/com/lingji/core/agent/windows/$name")
            ?.bufferedReader(Charsets.UTF_8)?.readText()
            ?: return null
        val file = File.createTempFile("lingji-$name-", ".ps1")
        try {
            // PowerShell 5.1 默认按 ANSI 读脚本；写 BOM 保证脚本内容不被误解
            file.writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + script.toByteArray(Charsets.UTF_8))
            val process = ProcessBuilder(
                "powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", file.absolutePath
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
            process.waitFor(20, TimeUnit.SECONDS)
            output.trim()
        } finally {
            file.delete()
        }
    }.getOrNull()

    private fun JsonObject.string(key: String): String =
        get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()

    private fun JsonObject.int(key: String): Int =
        runCatching { get(key)?.asInt ?: 0 }.getOrDefault(0)

    private fun JsonObject.boolean(key: String): Boolean =
        runCatching { get(key)?.asBoolean ?: false }.getOrDefault(false)

    private fun JsonObject.toForegroundWindow(): ForegroundWindow = ForegroundWindow(
        hwnd = runCatching { get("hwnd").asLong }.getOrDefault(0L),
        pid = runCatching { get("pid").asLong }.getOrDefault(0L),
        process = string("process"),
        title = string("title"),
        x = int("x"),
        y = int("y"),
        w = int("w"),
        h = int("h")
    )
}


/** 与安卓一致的点击标记：白色描边 + 红色十字/圆环，深浅背景上都看得清。 */
internal fun drawPointerMarker(g: Graphics2D, x: Double, y: Double, imageWidth: Int, imageHeight: Int) {
    val radius = (min(imageWidth, imageHeight) * 0.035).coerceIn(14.0, 40.0)
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    val fx = x.toFloat()
    val fy = y.toFloat()
    val r = radius.toFloat()
    listOf(Color.WHITE to 7f, Color(230, 30, 45) to 3.5f).forEach { (color, width) ->
        g.color = color
        g.stroke = BasicStroke(width)
        g.drawOval((fx - r).toInt(), (fy - r).toInt(), (r * 2).toInt(), (r * 2).toInt())
        g.drawLine((fx - r * 1.6f).toInt(), fy.toInt(), (fx + r * 1.6f).toInt(), fy.toInt())
        g.drawLine(fx.toInt(), (fy - r * 1.6f).toInt(), fx.toInt(), (fy + r * 1.6f).toInt())
    }
}
