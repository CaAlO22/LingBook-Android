package com.lingji.desktop

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.desktop.ui.NativeImeHostProcess
import com.lingji.desktop.ui.NativeImeTextField
import com.lingji.desktop.ui.NativeImeWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Toolkit
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.File
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.imageio.ImageIO

/**
 * M1 验证页：对比 Compose 回退输入框与原生窗口输入框，并内置 --verify 自动化。
 * 验证脚本只用于出证据，可随时删除。
 */
@Composable
fun NativeImeDemo(window: ComposeWindow, verifyDir: String?, probeDir: String?, hiddenDir: String? = null, helperDir: String? = null, onExit: () -> Unit) {
    var composeText by remember { mutableStateOf("") }
    var nativeText by remember { mutableStateOf("") }
    var caret by remember { mutableIntStateOf(0) }
    var openSignal by remember { mutableIntStateOf(0) }
    var nativeOpen by remember { mutableStateOf(false) }
    var nativeRect by remember { mutableStateOf<Rectangle?>(null) }
    val logs = remember { mutableStateListOf<String>() }

    fun log(line: String) {
        val stamp = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS"))
        logs += "$stamp  $line"
        println("[demo] $line")
        if (logs.size > 200) logs.removeAt(0)
    }

    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("灵记 Desktop · M1 原生窗口中文输入", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text(
                "CMP 1.13.0 / Kotlin 2.3.21 / JDK ${System.getProperty("java.version")} / ${System.getProperty("os.name")}",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider()

            Text("① Compose 回退输入框（无 IME 环境可用）", fontSize = 13.sp)
            BasicTextField(
                value = composeText,
                onValueChange = { composeText = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 12.dp),
            )

            Text("② 原生窗口输入框（点击打开 JDialog + Swing JTextField）", fontSize = 13.sp)
            NativeImeTextField(
                value = nativeText,
                onValueChange = {
                    nativeText = it
                    log("同步 -> [$it]")
                },
                ownerWindow = window,
                openSignal = openSignal,
                autoFocusOnOpen = verifyDir == null,
                placeholder = "点击此处打开原生输入窗口（微软拼音）",
                onEvent = { log(it) },
                onOpenChanged = { nativeOpen = it },
                onOpenRect = { nativeRect = it },
                onCaretChanged = { caret = it },
                onSubmit = { log("提交: [$it]") },
            )

            Text("原生输入内容: ${nativeText.ifEmpty { "(空)" }}    光标: $caret", fontSize = 13.sp)
            HorizontalDivider()

            Text("事件日志：", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                logs.takeLast(14).forEach {
                    Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        val dirPath = verifyDir ?: return@LaunchedEffect
        runNativeImeVerification(
            dir = File(dirPath),
            window = window,
            log = ::log,
            requestOpen = { openSignal++ },
            isOpen = { nativeOpen },
            currentRect = { nativeRect },
            currentText = { nativeText },
            onFinish = onExit,
        )
    }

    LaunchedEffect(Unit) {
        val dirPath = probeDir ?: return@LaunchedEffect
        runSwingProbeInComposeJvm(File(dirPath), ::log, onExit, window)
    }

    LaunchedEffect(Unit) {
        val dirPath = hiddenDir ?: return@LaunchedEffect
        runNativeHiddenTest(File(dirPath), window, ::log, onExit)
    }

    LaunchedEffect(Unit) {
        val dirPath = helperDir ?: return@LaunchedEffect
        runHelperVerify(File(dirPath), ::log, onExit)
    }
}

private const val SWITCH_IME_SCRIPT = """param([int]${'$'}TargetPid)
Add-Type @"
using System;
using System.Text;
using System.Runtime.InteropServices;
public class ImeSwitch {
  public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);
  [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc cb, IntPtr lParam);
  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr hWnd);
  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] public static extern int GetClassName(IntPtr hWnd, StringBuilder sb, int max);
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, StringBuilder sb, int max);
  [DllImport("user32.dll")] public static extern IntPtr LoadKeyboardLayout(string id, uint flags);
  [DllImport("user32.dll")] public static extern IntPtr SendMessage(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hWnd);
  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
  [DllImport("user32.dll")] public static extern bool AttachThreadInput(uint idAttach, uint idAttachTo, bool attach);
  [DllImport("user32.dll")] public static extern bool BringWindowToTop(IntPtr hWnd);
  [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hWnd, int cmd);
  [DllImport("user32.dll")] public static extern IntPtr SetFocus(IntPtr hWnd);
  [DllImport("kernel32.dll")] public static extern uint GetCurrentThreadId();

  public static IntPtr FindByPidTitle(int pid, string part) {
    IntPtr found = IntPtr.Zero;
    EnumWindows(delegate(IntPtr h, IntPtr l) {
      uint p; GetWindowThreadProcessId(h, out p);
      if (p == (uint)pid && IsWindowVisible(h)) {
        StringBuilder t = new StringBuilder(256); GetWindowText(h, t, 256);
        if (t.ToString().Contains(part)) { found = h; return false; }
      }
      return true;
    }, IntPtr.Zero);
    return found;
  }
  public static string Describe(int pid) {
    StringBuilder all = new StringBuilder();
    EnumWindows(delegate(IntPtr h, IntPtr l) {
      uint p; GetWindowThreadProcessId(h, out p);
      if (p == (uint)pid && IsWindowVisible(h)) {
        StringBuilder c = new StringBuilder(256); GetClassName(h, c, 256);
        StringBuilder t = new StringBuilder(256); GetWindowText(h, t, 256);
        all.Append(c).Append("|").Append(t).Append("; ");
      }
      return true;
    }, IntPtr.Zero);
    return all.ToString();
  }
}
"@
${'$'}dlg = [ImeSwitch]::FindByPidTitle(${'$'}TargetPid, "Lingji Native IME Prototype")
if (${'$'}dlg -eq [IntPtr]::Zero) {
  Write-Output ("window not found; windows=" + [ImeSwitch]::Describe(${'$'}TargetPid))
  exit 1
}
${'$'}fg0 = [ImeSwitch]::GetForegroundWindow()
[uint32]${'$'}fgPid = 0
${'$'}fgThread = [ImeSwitch]::GetWindowThreadProcessId(${'$'}fg0, [ref]${'$'}fgPid)
${'$'}curThread = [ImeSwitch]::GetCurrentThreadId()
[ImeSwitch]::AttachThreadInput(${'$'}fgThread, ${'$'}curThread, ${'$'}true) | Out-Null
[ImeSwitch]::ShowWindow(${'$'}dlg, 5) | Out-Null
[ImeSwitch]::BringWindowToTop(${'$'}dlg) | Out-Null
[ImeSwitch]::SetForegroundWindow(${'$'}dlg) | Out-Null
[ImeSwitch]::AttachThreadInput(${'$'}fgThread, ${'$'}curThread, ${'$'}false) | Out-Null
Start-Sleep -Milliseconds 500
${'$'}fg = [ImeSwitch]::GetForegroundWindow()
${'$'}sb = New-Object System.Text.StringBuilder 256
[ImeSwitch]::GetWindowText(${'$'}fg, ${'$'}sb, 256) | Out-Null
Write-Output ("mainHwnd=" + ${'$'}dlg + " foreground=[" + ${'$'}sb.ToString() + "]")"""

private suspend fun runNativeImeVerification(
    dir: File,
    window: ComposeWindow,
    log: (String) -> Unit,
    requestOpen: () -> Unit,
    isOpen: () -> Boolean,
    currentRect: () -> Rectangle?,
    currentText: () -> String,
    onFinish: () -> Unit,
) {
    val result = StringBuilder()
    fun rl(s: String) {
        result.appendLine(s)
        log(s)
    }

    val script = File(dir, "switch-ime.ps1")
    withContext(Dispatchers.IO) {
        dir.mkdirs()
        script.writeText(SWITCH_IME_SCRIPT)
    }

    rl("灵记 Desktop · 原生窗口 IME 验证")
    rl("时间: ${LocalDateTime.now()}")
    rl("JDK: ${System.getProperty("java.version")} / OS: ${System.getProperty("os.name")} ${System.getProperty("os.version")}")
    rl("CMP: 1.13.0 / Kotlin: 2.3.21")
    val gc = window.graphicsConfiguration
    rl("屏幕: ${Toolkit.getDefaultToolkit().screenSize} scale=${gc.defaultTransform.scaleX}")

    suspend fun waitOpen(timeoutMs: Long): Boolean {
        var waited = 0L
        while (!isOpen() && waited < timeoutMs) {
            delay(50)
            waited += 50
        }
        return isOpen()
    }

    suspend fun runActivateScript(): String = withContext(Dispatchers.IO) {
        val pid = ProcessHandle.current().pid()
        val p = ProcessBuilder(
            "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
            "-File", script.absolutePath, "-TargetPid", pid.toString(),
        )
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        out
    }

    val robot = Robot()
    fun typeText(text: String) {
        for (ch in text) {
            val code = when (ch) {
                in 'a'..'z' -> KeyEvent.VK_A + (ch - 'a')
                in 'A'..'Z' -> KeyEvent.VK_A + (ch - 'A')
                in '0'..'9' -> KeyEvent.VK_0 + (ch - '0')
                else -> continue
            }
            robot.keyPress(code)
            robot.keyRelease(code)
            robot.delay(150)
        }
    }

    suspend fun shot(name: String) {
        val screen = Rectangle(Toolkit.getDefaultToolkit().screenSize)
        val img = robot.createScreenCapture(screen)
        withContext(Dispatchers.IO) {
            ImageIO.write(img, "png", File(dir, name))
            currentRect()?.let { r ->
                val x = maxOf(0, r.x - 60)
                val y = maxOf(0, r.y - 80)
                val w = minOf(img.width - x, r.width + 320)
                val h = minOf(img.height - y, r.height + 300)
                if (w > 0 && h > 0) {
                    val crop: BufferedImage = img.getSubimage(x, y, w, h)
                    ImageIO.write(crop, "png", File(dir, name.replace(".png", "-crop.png")))
                }
            }
        }
    }

    delay(900)
    // 独立 helper 进程会在打开时自行获得焦点；无需再用 PowerShell 抢前台
    // （抢前台会把输入焦点从 helper 抢回 Compose 窗口）
    delay(400)
    requestOpen()
    if (!waitOpen(8000)) {
        rl("FAIL: 原生窗口未打开")
        withContext(Dispatchers.IO) { File(dir, "native-ime-result.txt").writeText(result.toString()) }
        delay(300)
        onFinish()
        return
    }
    rl("原生窗口已打开，rect=${currentRect()}")
    delay(800)
    // 真实点击一次原生输入框：确保 Swing 焦点在 JTextField 且插入符可见
    currentRect()?.let { r ->
        robot.mouseMove(r.x + r.width / 2, r.y + r.height / 2)
        robot.mousePress(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
        robot.mouseRelease(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
    }
    delay(600)
    run {
        val kfm = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
        rl("AWT focusOwner=${kfm.focusOwner?.javaClass?.name} activeWindow=${kfm.activeWindow?.javaClass?.name}")
    }
    shot("native-0-before.png")

    typeText("lingji")
    delay(700)
    shot("native-1-preedit-candidates.png")
    rl("输入 lingji 后：Compose 同步文本=[${currentText()}]")

    robot.keyPress(KeyEvent.VK_SPACE)
    robot.keyRelease(KeyEvent.VK_SPACE)
    delay(600)
    shot("native-2-committed.png")
    rl("空格提交后文本=[${currentText()}]")

    robot.keyPress(KeyEvent.VK_ENTER)
    robot.keyRelease(KeyEvent.VK_ENTER)
    delay(800)
    shot("native-3-enter-closed.png")
    rl("Enter 后 open=${isOpen()} 文本=[${currentText()}]")

    // 第二轮：Esc 关闭
    requestOpen()
    if (!waitOpen(8000)) rl("FAIL: 第二次打开失败")
    delay(800)
    currentRect()?.let { r ->
        robot.mouseMove(r.x + r.width / 2, r.y + r.height / 2)
        robot.mousePress(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
        robot.mouseRelease(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
    }
    delay(500)
    typeText("nihao")
    delay(700)
    shot("native-4-second-candidates.png")
    // 第一次 Esc 会被 IME 吃掉（取消组合态），第二次才会到达 Swing 的关闭动作
    robot.keyPress(KeyEvent.VK_ESCAPE)
    robot.keyRelease(KeyEvent.VK_ESCAPE)
    delay(300)
    robot.keyPress(KeyEvent.VK_ESCAPE)
    robot.keyRelease(KeyEvent.VK_ESCAPE)
    delay(700)
    shot("native-5-esc-closed.png")
    rl("Esc 后 open=${isOpen()} 文本=[${currentText()}]")

    withContext(Dispatchers.IO) { File(dir, "native-ime-result.txt").writeText(result.toString()) }
    delay(300)
    onFinish()
}

/**
 * 诊断用：在 Compose 进程内创建一个与 NativeImeWindow 等价的独立 JFrame，
 * 用真实点击激活后输入，检验“同一 JVM 内存在 ComposeWindow”是否影响 IME 候选定位。
 */
private suspend fun runSwingProbeInComposeJvm(
    dir: File,
    log: (String) -> Unit,
    onFinish: () -> Unit,
    composeWindow: ComposeWindow,
) {
    withContext(Dispatchers.IO) { dir.mkdirs() }
    // 先隐藏 Compose 窗口，判断“同进程内存在可见 Skiko 窗口”是否是候选窗跑偏的诱因
    composeWindow.isVisible = false
    delay(400)
    log("probe: Compose 窗口已隐藏，创建独立 JFrame")
    val frame = javax.swing.JFrame("Swing IME Probe")
    val field = javax.swing.JTextField("", 20)
    field.font = java.awt.Font("Microsoft YaHei UI", java.awt.Font.PLAIN, 15)
    frame.layout = java.awt.BorderLayout()
    frame.add(field, java.awt.BorderLayout.NORTH)
    frame.setBounds(400, 920, 700, 46)
    frame.isUndecorated = true
    frame.isAlwaysOnTop = true
    frame.isVisible = true
    javax.swing.SwingUtilities.invokeLater { field.requestFocusInWindow() }

    val robot = Robot()
    delay(1500)
    robot.mouseMove(600, 940)
    robot.mousePress(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
    robot.mouseRelease(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
    delay(500)
    javax.swing.SwingUtilities.invokeLater { field.requestFocusInWindow() }
    delay(400)
    for (ch in "nihao") {
        val code = KeyEvent.VK_A + (ch - 'a')
        robot.keyPress(code)
        robot.keyRelease(code)
        robot.delay(150)
    }
    delay(1200)
    val img = robot.createScreenCapture(Rectangle(Toolkit.getDefaultToolkit().screenSize))
    withContext(Dispatchers.IO) {
        ImageIO.write(img, "png", File(dir, "probe-compose-jvm-candidates.png"))
    }
    log(
        "probe text=[${field.text}] focusOwner=" +
            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner?.javaClass?.name
    )
    frame.dispose()
    delay(300)
    onFinish()
}

/**
 * 对照实验：隐藏 ComposeWindow 后，用 NativeImeWindow（同一组件）承载输入并真实敲键，
 * 判断“同进程存在可见 Skiko 窗口”是否就是候选窗不显示的根因。
 */
private suspend fun runNativeHiddenTest(
    dir: File,
    composeWindow: ComposeWindow,
    log: (String) -> Unit,
    onFinish: () -> Unit,
) {
    withContext(Dispatchers.IO) { dir.mkdirs() }
    val result = StringBuilder()
    fun rl(s: String) {
        result.appendLine(s)
        log(s)
    }
    rl("隐藏 Compose 窗口后使用 NativeImeWindow 输入「nihao」")
    composeWindow.isVisible = false
    delay(700)

    val dlg = NativeImeWindow(
        ownerWindow = composeWindow,
        singleLine = true,
        initialText = "",
        autoFocus = true,
        onTextChanged = {},
        onSubmit = {},
        onCaretChanged = {},
        onClosed = {},
    )
    val rect = Rectangle(400, 920, 700, 46)
    dlg.setScreenBounds(rect)
    dlg.open()
    delay(1200)
    rl("open=${dlg.isVisible} rect=$rect InputContext=${dlg.describeInputContext()}")

    val robot = Robot()
    robot.mouseMove(rect.x + rect.width / 2, rect.y + rect.height / 2)
    robot.mousePress(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
    robot.mouseRelease(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
    delay(500)
    for (ch in "nihao") {
        val code = KeyEvent.VK_A + (ch - 'a')
        robot.keyPress(code)
        robot.keyRelease(code)
        robot.delay(150)
    }
    delay(1200)
    val kfm = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
    rl("focusOwner=${kfm.focusOwner?.javaClass?.name} activeWindow=${kfm.activeWindow?.javaClass?.name}")
    rl("text=[${dlg.input.text}]")
    val img = robot.createScreenCapture(Rectangle(Toolkit.getDefaultToolkit().screenSize))
    withContext(Dispatchers.IO) {
        ImageIO.write(img, "png", File(dir, "native-hidden-candidates.png"))
        val x = maxOf(0, rect.x - 60)
        val y = maxOf(0, rect.y - 120)
        ImageIO.write(img.getSubimage(x, y, minOf(img.width - x, rect.width + 320), minOf(img.height - y, rect.height + 300)), "png", File(dir, "native-hidden-crop.png"))
        File(dir, "native-hidden-result.txt").writeText(result.toString())
    }
    dlg.dispose()
    delay(300)
    onFinish()
}

/**
 * 独立 helper 进程验证：真实打开 helper 输入窗 -> 点击激活 -> 微软拼音输入 ->
 * 截图检查候选窗是否跟随插入符（而不是屏幕右下）。
 */
private suspend fun runHelperVerify(
    dir: File,
    log: (String) -> Unit,
    onFinish: () -> Unit,
) {
    withContext(Dispatchers.IO) { dir.mkdirs() }
    val result = StringBuilder()
    fun rl(s: String) {
        result.appendLine(s)
        log(s)
    }
    val host = NativeImeHostProcess.shared()
    var latest = ""
    host.onLog = { rl(it) }
    host.onText = {
        latest = it
        rl("TEXT -> [$it]")
    }
    host.onSubmit = { submit ->
        latest = submit
        rl("SUBMIT [$submit]")
    }
    host.onClosed = { rl("CLOSED 事件") }

    rl("灵记 Desktop · helper 独立进程 IME 验证")
    rl("时间: ${LocalDateTime.now()}  JDK: ${System.getProperty("java.version")}")
    val rect = Rectangle(400, 920, 700, 46)
    val robot = Robot()

    suspend fun waitVisible(timeoutMs: Long): Boolean {
        var waited = 0L
        while (!host.isVisible && waited < timeoutMs) {
            delay(50)
            waited += 50
        }
        return host.isVisible
    }

    suspend fun shot(name: String) {
        val img = robot.createScreenCapture(Rectangle(Toolkit.getDefaultToolkit().screenSize))
        withContext(Dispatchers.IO) {
            ImageIO.write(img, "png", File(dir, name))
            val x = maxOf(0, rect.x - 60)
            val y = maxOf(0, rect.y - 140)
            val w = minOf(img.width - x, rect.width + 320)
            val h = minOf(img.height - y, rect.height + 340)
            ImageIO.write(img.getSubimage(x, y, w, h), "png", File(dir, name.replace(".png", "-crop.png")))
        }
    }

    fun typeWord(word: String) {
        for (ch in word) {
            val code = KeyEvent.VK_A + (ch - 'a')
            robot.keyPress(code)
            robot.keyRelease(code)
            robot.delay(150)
        }
    }

    rl("打开 helper 输入窗 rect=$rect")
    host.open(rect, "")
    if (!waitVisible(15000)) {
        rl("FAIL: helper 窗口未打开")
        withContext(Dispatchers.IO) { File(dir, "helper-result.txt").writeText(result.toString()) }
        host.shutdown()
        delay(300)
        onFinish()
        return
    }
    delay(1500)
    robot.mouseMove(rect.x + rect.width / 2, rect.y + rect.height / 2)
    robot.mousePress(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
    robot.mouseRelease(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
    delay(600)
    shot("helper-0-before.png")

    typeWord("lingji")
    delay(900)
    shot("helper-1-candidates.png")
    rl("输入 lingji 后 text=[$latest]")

    robot.keyPress(KeyEvent.VK_SPACE)
    robot.keyRelease(KeyEvent.VK_SPACE)
    delay(700)
    shot("helper-2-committed.png")
    rl("空格提交后 text=[$latest]")

    robot.keyPress(KeyEvent.VK_ENTER)
    robot.keyRelease(KeyEvent.VK_ENTER)
    delay(800)
    shot("helper-3-enter-closed.png")
    rl("Enter 后 visible=${host.isVisible} text=[$latest]")

    rl("第二轮：Esc 关闭")
    host.open(rect, "")
    if (!waitVisible(6000)) rl("FAIL: 第二次打开失败")
    delay(1000)
    robot.mouseMove(rect.x + rect.width / 2, rect.y + rect.height / 2)
    robot.mousePress(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
    robot.mouseRelease(java.awt.event.InputEvent.BUTTON1_DOWN_MASK)
    delay(500)
    typeWord("nihao")
    delay(900)
    shot("helper-4-second-candidates.png")
    robot.keyPress(KeyEvent.VK_ESCAPE)
    robot.keyRelease(KeyEvent.VK_ESCAPE)
    delay(300)
    robot.keyPress(KeyEvent.VK_ESCAPE)
    robot.keyRelease(KeyEvent.VK_ESCAPE)
    delay(700)
    shot("helper-5-esc-closed.png")
    rl("Esc 后 visible=${host.isVisible} text=[$latest]")

    withContext(Dispatchers.IO) { File(dir, "helper-result.txt").writeText(result.toString()) }
    host.shutdown()
    delay(300)
    onFinish()
}
