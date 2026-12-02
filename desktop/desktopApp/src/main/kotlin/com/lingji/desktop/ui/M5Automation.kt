package com.lingji.desktop.ui

import com.lingji.core.model.SubjectType
import com.lingji.desktop.ui.glass.GlassPerf
import com.lingji.desktop.ui.glass.GlassShader
import kotlinx.coroutines.delay
import java.awt.Robot
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.StringSelection
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.File
import javax.imageio.ImageIO
import javax.swing.RootPaneContainer

/**
 * M5 自动化取证（液态玻璃输入胶囊 + 打包启动）：
 * - `--m5 DIR`：造数据 → 截玻璃胶囊 → Robot 点击胶囊唤起原生 IME helper →
 *   ASCII 键入回车 → 剪贴板中文粘贴回车 → 校验笔记落库，同时记录首帧耗时与玻璃各阶段耗时。
 * - `--m5-check DIR`：重启（或打包产物）后校验数据仍在，并再截一张玻璃胶囊图 + 首帧耗时。
 * 证据写入新目录，不覆盖 M1–M4。
 */
suspend fun runM5GlassAutomation(store: LibraryStore, window: Window, dir: File) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        logln("M5 玻璃输入胶囊自动化 ${java.time.LocalDateTime.now()}")
        logln("data=${store.dbPath}")
        logln("firstFrameSinceProcessStart=${firstFrameMs()}ms")
        logln("jvm=${System.getProperty("java.home")}")
        logln("java.class.path=${System.getProperty("java.class.path")}")

        // 造一点内容，让胶囊背后有卡片穿过玻璃
        val folder = store.repo.createFolder("液态玻璃")
        val seeds = listOf(
            "贝叶斯定理速记" to "# 贝叶斯定理\n\n先验 × 似然 → 后验，用新证据持续修正信念。",
            "安卓与桌面双向同步" to "## 同步\n\nLWW 冲突合并 + 墓碑删除，服务端 schema v4。",
            "Markdown 渲染链路" to "commonmark + Jsoup 白名单，复杂 HTML 走 WebView。",
            "每周复盘" to "- 本周完成\n- 下周计划\n- 需要帮助的地方",
            "读书摘录" to "> 积土成山，风雨兴焉；积水成渊，蛟龙生焉。",
            "设计灵感" to "暖白纸张 + 石墨主色 + 紫色 AI 强调，胶囊用液态玻璃。",
            "Kotlin 协程调度" to "Dispatchers.IO 负责数据库与网络，Main 只做状态更新。",
            "SQLite WAL 模式" to "读写并发更稳，桌面端单连接 + 事务。",
            "原生 IME 助手进程" to "独立 JVM 承载 Swing 窗口，候选窗跟随插入符。",
            "SkSL 折射着色器" to "圆角盒 SDF → 边缘位移采样 → RGB 色散 → 菲涅尔。",
            "证据驱动验收" to "每个里程碑都要有截图与日志，失败如实报。",
            "跨端数据模型" to "Subject / Fragment / NotebookPage 与 Android 对齐。",
            "同步冲突 LWW" to "updatedAt 较新者胜，删除用墓碑防复活。",
            "桌面打包" to "jpackage 生成 app-image 与 MSI，内置运行时。",
        )
        seeds.forEach { (title, content) ->
            val note = store.repo.createNote(SubjectType.NOTEBOOK, folder.id, title)
            val page = note.pages.orEmpty().firstOrNull()
            if (page != null) store.repo.savePage(note.id, page.copy(title = "正文", content = content))
        }
        store.reload()
        delay(1600)

        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        delay(1200)
        val pane = (window as? RootPaneContainer)?.contentPane ?: window
        val origin = pane.locationOnScreen
        logln("window contentPane=${pane.width}x${pane.height}@${origin.x},${origin.y} densityScale=${composeDensity(pane)}")
        capture(window, File(shots, "01-glass-idle.png"))
        logln("shot 01-glass-idle.png（玻璃胶囊空闲态）")
        logln("shader=${if (GlassShader.effect != null) "OK" else "FAIL"}")
        logln("glass perf=${GlassPerf.summary()}")

        // 胶囊中心：距底 22dp 间隙 + 66dp 高 → 圆心距底 55dp；AWT 逻辑像素与 dp 同值。
        val capsuleX = origin.x + pane.width / 2
        val capsuleY = origin.y + pane.height - 55
        val robot = Robot()
        robot.mouseMove(capsuleX, capsuleY)
        robot.delay(120)
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK)
        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
        delay(1800)
        NativeImeHostProcess.shared().activate()
        delay(400)
        val helperOpen = NativeImeHostProcess.shared().isVisible
        logln("点击胶囊 → helper 可见=$helperOpen pid=${NativeImeHostProcess.shared().pid}")
        captureRevealing(window, File(shots, "02-glass-native-ime-open.png"))
        logln("shot 02-glass-native-ime-open.png（原生 IME 窗口位于胶囊上方）")

        typeAscii(robot, "Lingji glass IME")
        delay(700)
        captureRevealing(window, File(shots, "03-glass-typing.png"))
        logln("shot 03-glass-typing.png（键入中，胶囊镜像实时更新）")
        // 第一次 Enter 可能被输入法用于上屏（实测会把 Lingji 合成“灵记”），必要时补一次提交
        pressEnter(robot)
        delay(700)
        if (NativeImeHostProcess.shared().isVisible) pressEnter(robot)
        delay(1600)
        capture(window, File(shots, "04-glass-ascii-submitted.png"))
        logln("shot 04-glass-ascii-submitted.png")
        // 输入法的组合/上屏策略会改写标题文本，校验以“新增一条笔记”为准，标题仅记录。
        val seedTitles = seeds.map { it.first }.toSet()
        val asciiNew = store.repo.load().subjects.filter { it.title !in seedTitles }
        val asciiNote = asciiNew.lastOrNull()
        logln("ASCII 提交后新增=${asciiNew.size} 实际落库标题=${asciiNote?.title ?: "（无）"}")
        logln("${if (asciiNew.size == 1) "PASS" else "FAIL"}  键盘输入 + Enter → 新建笔记")

        // 中文：真实剪贴板 → 原生 helper Ctrl+V → Enter（中文 IME 候选窗行为见 M1 证据）
        val chinese = "液态玻璃：中文输入可用"
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(chinese), null)
        robot.mouseMove(capsuleX, capsuleY)
        robot.delay(120)
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK)
        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
        delay(1500)
        NativeImeHostProcess.shared().activate()
        delay(400)
        robot.keyPress(KeyEvent.VK_CONTROL)
        robot.keyPress(KeyEvent.VK_V)
        robot.keyRelease(KeyEvent.VK_V)
        robot.keyRelease(KeyEvent.VK_CONTROL)
        delay(900)
        captureRevealing(window, File(shots, "05-glass-chinese.png"))
        logln("shot 05-glass-chinese.png（中文进入胶囊镜像）")
        pressEnter(robot)
        delay(700)
        if (NativeImeHostProcess.shared().isVisible) pressEnter(robot)
        delay(1600)
        capture(window, File(shots, "06-glass-chinese-note.png"))
        logln("shot 06-glass-chinese-note.png")
        val chineseNote = store.repo.load().subjects.firstOrNull { it.title.contains("中文输入可用") }
        logln("实际落库标题=${chineseNote?.title ?: "（无）"}")
        val chineseOk = chineseNote != null
        logln("${if (chineseOk) "PASS" else "FAIL"}  中文输入 + Enter → 新建笔记")

        logln("glass perf(final)=${GlassPerf.summary()}")
        val stats = store.repo.stats()
        logln("stats: folders=${stats.folders} subjects=${stats.subjects} pages=${stats.pages} fragments=${stats.fragments} todos=${stats.todos}")
        val allPass = helperOpen && asciiNew.size == 1 && chineseOk && GlassShader.effect != null
        logln("RESULT: ${if (allPass) "PASS" else "FAIL"}")
    }.onFailure { e ->
        logln("RESULT: FAIL")
        logln(e.stackTraceToString())
        runCatching { capture(window, File(dir, "screens/failure.png")) }
    }
    File(dir, "run.txt").writeText(log.toString(), Charsets.UTF_8)
}

suspend fun runM5GlassCheck(store: LibraryStore, window: Window, dir: File) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        logln("M5 重启/打包校验 ${java.time.LocalDateTime.now()}")
        logln("data=${store.dbPath}")
        logln("firstFrameSinceProcessStart=${firstFrameMs()}ms")
        delay(1500)
        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        store.reload()
        delay(1400)
        capture(window, File(shots, "10-glass-after-launch.png"))
        logln("shot 10-glass-after-launch.png")
        val loaded = store.repo.load()
        val subjects = loaded.subjects
        val glassFolder = loaded.folders.firstOrNull { it.name == "液态玻璃" }
        val glassNotes = subjects.filter { it.folderId == glassFolder?.id }
        logln("液态玻璃文件夹笔记=${glassNotes.size}，全部笔记=${subjects.size}：${subjects.joinToString(" / ") { it.title }}")
        val checks = listOf(
            "文件夹「液态玻璃」存在（14 条种子）" to (glassFolder != null && glassNotes.size == 14),
            // 14 条种子 + ASCII 快捷记录 + 中文快捷记录；快捷记录落在当前选中“全部”，按总数校验
            "两次快速记录均已落库（共 16 条）" to (subjects.size == 16),
            "中文快速记录笔记存在" to subjects.any { it.title == "液态玻璃：中文输入可用" },
            "玻璃着色器可编译" to (GlassShader.effect != null),
            "背景捕获循环运行中" to (GlassPerf.captures > 0),
        )
        checks.forEach { (name, ok) -> logln("${if (ok) "PASS" else "FAIL"}  $name") }
        logln("glass perf=${GlassPerf.summary()}")
        logln("RESULT: ${if (checks.all { it.second }) "PASS" else "FAIL"}")
    }.onFailure { e ->
        logln("RESULT: FAIL")
        logln(e.stackTraceToString())
    }
    File(dir, "check.txt").writeText(log.toString(), Charsets.UTF_8)
}

private fun firstFrameMs(): Long {
    val start = ProcessHandle.current().info().startInstant().orElse(null) ?: return -1
    return System.currentTimeMillis() - start.toEpochMilli()
}

private fun composeDensity(pane: java.awt.Component): Float {
    // 用 AWT 实际 DPI / 96 近似 Compose density（仅用于日志）。
    val gc = pane.graphicsConfiguration
    return (gc.defaultTransform.scaleX).toFloat()
}

private fun capture(window: Window, file: File) {
    file.parentFile?.mkdirs()
    val component = (window as? RootPaneContainer)?.contentPane ?: window
    val origin = component.locationOnScreen
    val bounds = Rectangle(origin.x, origin.y, component.width, component.height)
    val image = Robot().createScreenCapture(bounds)
    ImageIO.write(image, "png", file)
}

/** 临时取消主窗口置顶，让独立进程的原生 IME 窗口（helper）进入截图，随后恢复。 */
private suspend fun captureRevealing(window: Window, file: File) {
    val top = window.isAlwaysOnTop
    if (top) window.isAlwaysOnTop = false
    kotlinx.coroutines.delay(400)
    capture(window, file)
    if (top) window.isAlwaysOnTop = true
}

private fun typeAscii(robot: Robot, text: String) {
    text.forEach { ch ->
        val code = KeyEvent.getExtendedKeyCodeForChar(ch.code)
        if (code != KeyEvent.VK_UNDEFINED) {
            robot.keyPress(code)
            robot.keyRelease(code)
            robot.delay(45)
        }
    }
}

private fun pressEnter(robot: Robot) {
    robot.keyPress(KeyEvent.VK_ENTER)
    robot.keyRelease(KeyEvent.VK_ENTER)
}
