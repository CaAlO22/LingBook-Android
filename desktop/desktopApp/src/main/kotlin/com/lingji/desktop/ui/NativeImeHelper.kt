package com.lingji.desktop.ui

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Font
import java.awt.Insets
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.io.BufferedReader
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent

/**
 * 原生输入 helper 进程入口（独立 JVM）。
 *
 * 必须在独立进程中承载输入窗口：同进程存在 Compose/Skiko 时，Windows IME 的候选窗
 * 会被丢到屏幕右下角；独立的纯 Swing 进程则能正确跟随插入符（见 desktop-spike/evidence）。
 *
 * 协议：stdin/stdout，UTF-8，逐行，文本一律 Base64。
 *   OPEN x y w h singleLine(0|1) b64(text)
 *   MOVE x y w h
 *   CLOSE          父进程要求隐藏（如 Compose 窗口失焦/最小化）
 *   EXIT           结束进程
 * 输出：
 *   OPENED / FOCUS 0|1
 *   TEXT b64(text) / CARET n
 *   SUBMIT b64(text)   按 Enter 提交（窗口已隐藏）
 *   CLOSED             按 Esc 或失焦隐藏
 */
fun main() = runNativeImeHelper()

/**
 * helper 主体。除独立 `java -cp` 进程外，打包后的 app-image 没有 bin/java.exe，
 * 由主程序用自身启动器 `Lingji.exe --ime-helper` 进入这里（见 Main.kt）。
 */
fun runNativeImeHelper() {
    val out = PrintStream(FileOutputStream(FileDescriptor.out), true, "UTF-8")
    val decoder = Base64.getDecoder()
    val encoder = Base64.getEncoder()

    var frame: JFrame? = null
    var input: JTextComponent? = null
    var singleLine = true
    var ghostMode = false
    var suppress = false
    var gainedAt = 0L

    fun emit(line: String) = out.println(line)
    fun b64(s: String) = encoder.encodeToString(s.toByteArray(StandardCharsets.UTF_8))

    fun hide() {
        val f = frame ?: return
        if (f.isVisible) f.isVisible = false
    }

    fun build(single: Boolean, ghost: Boolean): Pair<JFrame, JTextComponent> {
        val f = JFrame("Lingji Native IME")
        f.isUndecorated = true
        f.defaultCloseOperation = JFrame.HIDE_ON_CLOSE
        f.focusableWindowState = true
        f.isAlwaysOnTop = true

        val panel = JPanel(BorderLayout())
        if (ghost) {
            // 玻璃胶囊模式：窗口只负责接收键盘/IME 与定位候选窗，不画任何像素。
            runCatching {
                f.background = Color(0, 0, 0, 0)
                f.rootPane.isOpaque = false
            }.onFailure { f.opacity = 0f }
            panel.isOpaque = false
            panel.border = BorderFactory.createEmptyBorder()
        } else {
            panel.background = Color.WHITE
            panel.border = BorderFactory.createLineBorder(Color(214, 211, 206))
        }
        val field: JTextComponent = if (single) JTextField() else JTextArea()
        field.font = Font("Microsoft YaHei UI", Font.PLAIN, 15)
        if (field is JTextField) {
            field.margin = Insets(8, 10, 8, 10)
        } else {
            (field as JTextArea).apply {
                lineWrap = true
                wrapStyleWord = true
                border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
            }
        }
        if (ghost) {
            field.isOpaque = false
            field.background = Color(0, 0, 0, 0)
            field.foreground = Color(0, 0, 0, 0)
            field.caretColor = Color(0, 0, 0, 0)
            field.selectionColor = Color(0, 0, 0, 0)
            field.selectedTextColor = Color(0, 0, 0, 0)
            if (field is JTextField) field.border = BorderFactory.createEmptyBorder()
        }
        panel.add(field, BorderLayout.CENTER)
        f.contentPane = panel

        field.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = fire()
            override fun removeUpdate(e: DocumentEvent) = fire()
            override fun changedUpdate(e: DocumentEvent) = fire()
            private fun fire() {
                if (!suppress) emit("TEXT " + b64(field.text))
            }
        })
        field.addCaretListener { emit("CARET ${field.caretPosition}") }

        field.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "helper-esc")
        field.actionMap.put("helper-esc", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                hide()
                emit("CLOSED")
            }
        })
        if (single) {
            (field as JTextField).addActionListener {
                emit("SUBMIT " + b64(field.text))
                hide()
            }
        } else {
            field.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "helper-submit")
            field.actionMap.put("helper-submit", object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) {
                    emit("SUBMIT " + b64(field.text))
                    hide()
                }
            })
        }

        f.addWindowFocusListener(object : WindowFocusListener {
            override fun windowGainedFocus(e: WindowEvent) {
                gainedAt = System.currentTimeMillis()
            }

            override fun windowLostFocus(e: WindowEvent) {
                if (!f.isVisible) return
                if (System.currentTimeMillis() - gainedAt < 250) return
                hide()
                emit("CLOSED")
            }
        })
        return f to field
    }

    fun open(cmd: List<String>) {
        val rect = Rectangle(cmd[1].toInt(), cmd[2].toInt(), cmd[3].toInt(), cmd[4].toInt())
        val single = cmd[5] == "1"
        val text = String(decoder.decode(cmd.getOrNull(6) ?: ""), StandardCharsets.UTF_8)
        val ghost = cmd.getOrNull(7) == "1"
        val pair = if (frame != null && singleLine == single && ghostMode == ghost) {
            frame!! to input!!
        } else {
            frame?.dispose()
            build(single, ghost).also {
                frame = it.first
                input = it.second
                singleLine = single
                ghostMode = ghost
            }
        }
        val (f, field) = pair
        if (!single) {
            field.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0),
                if (cmd.getOrNull(8) == "0") "insert-break" else "helper-submit")
            field.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK), "insert-break")
        }
        suppress = true
        field.text = text
        field.caretPosition = text.length
        suppress = false
        f.setBounds(rect)
        f.isVisible = true
        f.toFront()
        field.requestFocusInWindow()
        SwingUtilities.invokeLater { field.requestFocusInWindow() }
        SwingUtilities.invokeLater {
            SwingUtilities.invokeLater {
                emit("FOCUS " + if (field.hasFocus()) 1 else 0)
            }
        }
        emit("OPENED")
    }

    fun handle(line: String) {
        val cmd = line.split(' ')
        when (cmd.firstOrNull()) {
            "OPEN" -> SwingUtilities.invokeAndWait { open(cmd) }
            "MOVE" -> SwingUtilities.invokeAndWait {
                frame?.setBounds(cmd[1].toInt(), cmd[2].toInt(), cmd[3].toInt(), cmd[4].toInt())
            }
            "FOCUS" -> SwingUtilities.invokeAndWait {
                if (frame?.isVisible == true) input?.requestFocusInWindow()
            }
            "CLOSE" -> SwingUtilities.invokeAndWait { hide() }
            "EXIT" -> {
                SwingUtilities.invokeAndWait { frame?.dispose() }
                out.flush()
                System.exit(0)
            }
        }
    }

    val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
    while (true) {
        val line = reader.readLine() ?: break
        handle(line)
    }
    frame?.dispose()
}
