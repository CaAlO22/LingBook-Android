package com.lingji.desktop.ui

import java.awt.Rectangle
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * 独立 JVM 输入 helper 的客户端（单例）。
 *
 * 为什么独立进程：同一进程里只要存在 Compose/Skiko，AWT 窗口的 IME 候选窗就会被
 * 丢到屏幕右下角；独立纯 Swing 进程能正确跟随插入符。进程常驻（首次打开后复用），
 * 通过 stdin/stdout 行协议同步文本、光标、提交与关闭事件。
 */
class NativeImeHostProcess private constructor() {
    var onText: ((String) -> Unit)? = null
    var onCaret: ((Int) -> Unit)? = null
    var onSubmit: ((String) -> Unit)? = null
    var onClosed: (() -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var lastText: String = ""

    @Volatile
    var isVisible: Boolean = false
        private set

    @Volatile
    var pid: Long = -1
        private set

    @Synchronized
    fun ensureStarted() {
        if (process?.isAlive == true) return
        val javaHome = System.getProperty("java.home")
        val launcher = File(javaHome, "bin/java.exe").takeIf { it.exists() }
            ?: File(javaHome, "bin/java").takeIf { it.exists() }
        val cmd = if (launcher != null) {
            // 开发态/装好 JDK 的机器：独立 JVM + classpath 直启 helper。
            listOf(
                launcher.absolutePath,
                "-Dfile.encoding=UTF-8",
                "-cp", System.getProperty("java.class.path"),
                "com.lingji.desktop.ui.NativeImeHelperKt",
            )
        } else {
            // jpackage app-image 的运行时没有 bin/java.exe：用自身启动器加 --ime-helper 再起一个进程。
            val self = ProcessHandle.current().info().command().orElse(null)
                ?: error("找不到可用的 Java 启动器，也无法定位当前应用启动器")
            listOf(self, "--ime-helper")
        }
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        process = p
        pid = p.pid()
        writer = BufferedWriter(OutputStreamWriter(p.outputStream, StandardCharsets.UTF_8))
        Thread({ readLoop(p) }, "native-ime-host-reader").apply { isDaemon = true; start() }
        onLog?.invoke("helper 进程已启动 pid=${p.pid()}")
    }

    private fun readLoop(p: Process) {
        try {
            BufferedReader(InputStreamReader(p.inputStream, StandardCharsets.UTF_8)).useLines { lines ->
                for (line in lines) {
                    val idx = line.indexOf(' ')
                    val tag = if (idx < 0) line else line.substring(0, idx)
                    val rest = if (idx < 0) "" else line.substring(idx + 1)
                    when (tag) {
                        "TEXT" -> {
                            lastText = String(decoder.decode(rest), StandardCharsets.UTF_8)
                            onText?.invoke(lastText)
                        }
                        "CARET" -> onCaret?.invoke(rest.toIntOrNull() ?: 0)
                        "SUBMIT" -> {
                            isVisible = false
                            val text = String(decoder.decode(rest), StandardCharsets.UTF_8)
                            onSubmit?.invoke(text)
                            onClosed?.invoke()
                        }
                        "CLOSED" -> {
                            isVisible = false
                            onClosed?.invoke()
                        }
                        "OPENED" -> onLog?.invoke("helper 窗口已显示 text=[$lastText]")
                        "FOCUS" -> onLog?.invoke("helper 焦点(自动)=$rest")
                        else -> onLog?.invoke("helper: $line")
                    }
                }
            }
            onLog?.invoke("helper 进程已退出")
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun send(line: String) {
        val w = writer ?: return
        runCatching {
            w.write(line)
            w.newLine()
            w.flush()
        }
    }

    fun open(rect: Rectangle, text: String, singleLine: Boolean = true, ghost: Boolean = false, submitOnEnter: Boolean = true) {
        ensureStarted()
        lastText = text
        isVisible = true
        send(
            "OPEN ${rect.x} ${rect.y} ${rect.width} ${rect.height} ${if (singleLine) 1 else 0} " +
                encoder.encodeToString(text.toByteArray(StandardCharsets.UTF_8)) +
                " ${if (ghost) 1 else 0} ${if (submitOnEnter) 1 else 0}"
        )
    }

    fun move(rect: Rectangle) {
        if (isVisible) send("MOVE ${rect.x} ${rect.y} ${rect.width} ${rect.height}")
    }

    /**
     * 由前台的应用进程把 helper 窗口提到前台并夺取键盘焦点。
     *
     * 跨进程的新窗口默认拿不到 Windows foreground 锁，会出现“窗口在顶层但按键仍
     * 落回 Compose 窗口”的问题；前台进程用 AttachThreadInput + SetForegroundWindow
     * 可以合法转交前台。幂等，可重复调用。
     */
    fun activate() {
        if (!isVisible || pid <= 0) return
        Thread({
            runCatching {
                val script = File(System.getProperty("java.io.tmpdir"), "lingji-activate-helper.ps1")
                script.writeText(ACTIVATE_SCRIPT)
                ProcessBuilder(
                    "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
                    "-File", script.absolutePath, "-TargetPid", pid.toString(),
                ).redirectErrorStream(true).start().waitFor()
                if (isVisible) send("FOCUS")
            }
        }, "native-ime-activate").apply { isDaemon = true }.start()
    }

    fun close() {
        if (isVisible) {
            isVisible = false
            send("CLOSE")
        }
    }

    fun shutdown() {
        runCatching { send("EXIT") }
        process?.destroy()
        process = null
        writer = null
        isVisible = false
    }

    companion object {
        @Volatile
        private var instance: NativeImeHostProcess? = null

        fun shared(): NativeImeHostProcess =
            instance ?: synchronized(this) { instance ?: NativeImeHostProcess().also { instance = it } }
    }
}

private const val ACTIVATE_SCRIPT = """param([int]${'$'}TargetPid)
Add-Type @"
using System;
using System.Text;
using System.Runtime.InteropServices;
public class LingjiWinAct {
  public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);
  [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc cb, IntPtr lParam);
  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr hWnd);
  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, StringBuilder sb, int max);
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hWnd);
  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
  [DllImport("user32.dll")] public static extern bool AttachThreadInput(uint idAttach, uint idAttachTo, bool attach);
  [DllImport("user32.dll")] public static extern bool BringWindowToTop(IntPtr hWnd);
  [DllImport("user32.dll")] public static extern IntPtr SetFocus(IntPtr hWnd);
  [DllImport("kernel32.dll")] public static extern uint GetCurrentThreadId();
  public static IntPtr Find(int pid, string part) {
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
}
"@
${'$'}dlg = [LingjiWinAct]::Find(${'$'}TargetPid, "Lingji Native IME")
if (${'$'}dlg -eq [IntPtr]::Zero) { Write-Output "helper window not found"; exit 1 }
${'$'}fg = [LingjiWinAct]::GetForegroundWindow()
[uint32]${'$'}fgPid = 0
${'$'}fgThread = [LingjiWinAct]::GetWindowThreadProcessId(${'$'}fg, [ref]${'$'}fgPid)
${'$'}cur = [LingjiWinAct]::GetCurrentThreadId()
[LingjiWinAct]::AttachThreadInput(${'$'}fgThread, ${'$'}cur, ${'$'}true) | Out-Null
[LingjiWinAct]::BringWindowToTop(${'$'}dlg) | Out-Null
[LingjiWinAct]::SetForegroundWindow(${'$'}dlg) | Out-Null
[LingjiWinAct]::SetFocus(${'$'}dlg) | Out-Null
Start-Sleep -Milliseconds 60
[LingjiWinAct]::AttachThreadInput(${'$'}fgThread, ${'$'}cur, ${'$'}false) | Out-Null
Write-Output "ok""""
