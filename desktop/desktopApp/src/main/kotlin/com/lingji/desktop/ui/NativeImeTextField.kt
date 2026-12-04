package com.lingji.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.Frame
import java.awt.Insets
import java.awt.Rectangle
import java.awt.Window
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.text.JTextComponent
import javax.swing.KeyStroke
import javax.swing.RootPaneContainer
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import kotlin.math.roundToInt

/**
 * 原生窗口输入框（M1 组件，所有桌面输入框的基础）。
 *
 * 思路：Compose 只负责展示与位置测量；真正接收键盘/IME 的是独立 JVM helper 进程里的
 * 无边框 Swing 窗口。独立进程可绕开同进程 Compose/Skiko 导致的 IME 候选窗错位
 * （同进程时候选窗会跑到屏幕右下角），微软拼音候选窗因此能正确跟随插入符。
 *
 * 已知限制：多显示器 / 混合 DPI 未验证；首次打开需启动 helper 进程（已做预热）；
 * 关闭后不会自动把焦点还给 Compose 窗口（失焦关闭时故意不抢回焦点）。
 */
@Composable
fun NativeImeTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    ownerWindow: Window? = null,
    singleLine: Boolean = true,
    placeholder: String = "点击打开原生输入窗口（中文 IME）",
    height: Dp = 46.dp,
    mirrorMaxLines: Int = if (singleLine) 1 else 8,
    openSignal: Int = 0,
    autoFocusOnOpen: Boolean = true,
    /** 是否绘制输入框自身的边框/底色；玻璃胶囊里传 false，只保留镜像文字。 */
    chrome: Boolean = true,
    /**
     * 是否让独立进程的 helper 窗口完全透明（不画白底/边框/文字/光标）。
     * 玻璃胶囊用它只保留 Compose 镜像与系统候选窗；普通设置输入框保持 false。
     */
    ghostWindow: Boolean = false,
    /**
     * 是否在 Compose 镜像层自绘闪烁光标（玻璃胶囊开启）。
     * ghost helper 不画光标，位置按 helper 回传的 caret 索引测宽。
     */
    mirrorCaret: Boolean = false,
    /** 覆盖镜像文字样式（玻璃胶囊用）。 */
    textStyle: TextStyle? = null,
    /** 覆盖占位文字颜色。 */
    placeholderColor: ComposeColor? = null,
    /**
     * 原生输入窗口相对输入框的纵向偏移（dp，负数向上）。
     * 玻璃胶囊用它把 helper 窗口放在胶囊上方，避免遮住玻璃本体。
     */
    openOffsetYDp: Float = 0f,
    onEvent: (String) -> Unit = {},
    onOpenChanged: (Boolean) -> Unit = {},
    onOpenRect: (Rectangle) -> Unit = {},
    onCaretChanged: (Int) -> Unit = {},
    onSubmit: (String) -> Unit = {},
    submitOnEnter: Boolean = true,
) {
    val density = LocalDensity.current.density
    val host = remember { NativeImeHostProcess.shared() }
    var fieldBounds by remember { mutableStateOf<Rect?>(null) }
    var isOpen by remember { mutableStateOf(false) }
    var caretIndex by remember { mutableIntStateOf(value.length) }
    var caretOn by remember { mutableStateOf(false) }
    val textMeasurer = rememberTextMeasurer()

    val latestValue by rememberUpdatedState(value)
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestEvent by rememberUpdatedState(onEvent)
    val latestOpenChanged by rememberUpdatedState(onOpenChanged)
    val latestOpenRect by rememberUpdatedState(onOpenRect)
    val latestCaret by rememberUpdatedState(onCaretChanged)
    val latestSubmit by rememberUpdatedState(onSubmit)

    fun openNative() {
        if (isOpen || host.isVisible) return
        val owner = ownerWindow
        val rect = screenRectOf(owner, fieldBounds, density, openOffsetYDp)
        if (owner == null || rect == null) {
            latestEvent("无法打开原生窗口：owner/bounds 未就绪")
            return
        }
        host.onLog = { msg -> SwingUtilities.invokeLater { latestEvent(msg) } }
        host.onText = { text -> SwingUtilities.invokeLater { latestOnChange(text) } }
        host.onCaret = { pos ->
            SwingUtilities.invokeLater {
                // 不能按 latestValue 夹取：粘贴/清空时 TEXT 与 CARET 可能先于重组到达，
                // 旧文本长度会把合法位置压到 0。绘制时再按当前 value 夹取。
                caretIndex = pos.coerceAtLeast(0)
                latestCaret(pos)
            }
        }
        host.onSubmit = { text -> SwingUtilities.invokeLater { latestSubmit(text) } }
        host.onClosed = {
            SwingUtilities.invokeLater {
                isOpen = false
                latestOpenChanged(false)
                latestEvent("原生窗口已关闭")
            }
        }
        val opened = runCatching {
            host.open(rect, latestValue, singleLine, ghostWindow, submitOnEnter)
            host.activate() // 前台进程把 helper 窗口提到前台，避免按键落回 Compose
        }
        if (opened.isFailure) {
            latestEvent("原生窗口打开失败：${opened.exceptionOrNull()?.message}")
            return
        }
        isOpen = true
        caretIndex = latestValue.length
        latestOpenChanged(true)
        latestOpenRect(rect)
        latestEvent("原生输入窗已打开：$rect（density=$density，独立进程）")
    }

    // 预热 helper 进程，降低首次打开延迟
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { host.ensureStarted() } }
    }

    // 外部信号（自动化验证用）：>0 时打开原生窗口
    LaunchedEffect(openSignal) {
        if (openSignal > 0) openNative()
    }

    // 跟随 Compose 窗口移动/缩放；Compose 窗口隐藏/最小化时安全关闭，避免残影
    LaunchedEffect(isOpen) {
        if (!isOpen) return@LaunchedEffect
        while (true) {
            val owner = ownerWindow
            val hidden = owner == null || !owner.isShowing ||
                (owner is Frame && (owner.extendedState and Frame.ICONIFIED) != 0)
            if (hidden) {
                host.close()
                break
            }
            if (!host.isVisible) break
            val rect = screenRectOf(owner, fieldBounds, density, openOffsetYDp)
            if (rect != null) host.move(rect)
            delay(80)
        }
    }

    // 镜像光标闪烁；输入/退格/移动光标/打开时重置为可见
    LaunchedEffect(isOpen, caretIndex, value) {
        caretOn = isOpen
        if (!isOpen) return@LaunchedEffect
        while (true) {
            delay(530)
            caretOn = !caretOn
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .onGloballyPositioned { fieldBounds = Rect(it.localToWindow(Offset.Zero), it.size.toSize()) }
            .then(
                if (chrome) {
                    Modifier
                        .border(
                            1.dp,
                            if (isOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(10.dp),
                        )
                        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(10.dp))
                } else {
                    Modifier
                }
            )
            .focusable()
            .onFocusChanged { if (it.isFocused) openNative() }
            // 不要默认 ripple/悬停高亮：它会在镜像文字下方铺一块方角灰底。
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { openNative() }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val mirrorStyle = textStyle ?: MaterialTheme.typography.bodyLarge
        Text(
            text = if (value.isEmpty()) placeholder else value,
            style = mirrorStyle,
            color = if (value.isEmpty()) placeholderColor ?: MaterialTheme.colorScheme.onSurfaceVariant
            else textStyle?.color ?: MaterialTheme.colorScheme.onSurface,
            maxLines = mirrorMaxLines,
            overflow = TextOverflow.Ellipsis,
        )
        if (mirrorCaret && isOpen && caretOn) {
            val safeCaret = codePointBoundary(value, caretIndex.coerceIn(0, value.length))
            val prefixWidth = textMeasurer.measure(
                text = AnnotatedString(value.substring(0, safeCaret)),
                style = mirrorStyle,
                maxLines = 1,
                softWrap = false,
            ).size.width.toFloat()
            val caretWidthPx = 1.5f * density
            val caretX = prefixWidth.coerceIn(0f, (constraints.maxWidth - caretWidthPx).coerceAtLeast(0f))
            val caretColor = textStyle?.color?.takeIf { it != ComposeColor.Unspecified }
                ?: MaterialTheme.colorScheme.onSurface
            Box(
                Modifier
                    .offset { IntOffset(caretX.roundToInt(), 0) }
                    .width(1.5.dp)
                    .height(20.dp)
                    .background(caretColor, RoundedCornerShape(1.dp))
            )
        }
    }
}

/** 不把镜像光标切进 surrogate pair 中间（emoji）；普通中英文索引原样返回。 */
private fun codePointBoundary(text: String, index: Int): Int {
    var i = index.coerceIn(0, text.length)
    if (i > 0 && i < text.length &&
        Character.isLowSurrogate(text[i]) && Character.isHighSurrogate(text[i - 1])
    ) {
        i--
    }
    return i
}

/**
 * Compose 坐标 -> AWT 屏幕坐标。
 *
 * Compose 的 px = dp * density（本机 density 与 Windows 缩放一致，如 150% 时 1.5），
 * AWT 的 locationOnScreen 使用逻辑像素，所以需要除以 density。这里以 Compose 根
 * 定位的坐标原点（contentPane 左上角）为基准，避免标题栏偏移。
 */
private fun screenRectOf(owner: Window?, bounds: Rect?, density: Float, offsetYDp: Float = 0f): Rectangle? {
    if (owner == null || bounds == null || !owner.isShowing || density <= 0f) return null
    val content: Component = (owner as? RootPaneContainer)?.contentPane ?: owner
    val origin = content.locationOnScreen
    return Rectangle(
        origin.x + (bounds.left / density).roundToInt(),
        origin.y + (bounds.top / density).roundToInt() + offsetYDp.roundToInt(),
        maxOf(1, (bounds.width / density).roundToInt()),
        maxOf(1, (bounds.height / density).roundToInt()),
    )
}

/**
 * 无边框原生输入窗口。Swing 组件获得真实焦点后，Windows IME 的候选窗会跟随插入符。
 */
class NativeImeWindow(
    private val ownerWindow: Window,
    singleLine: Boolean,
    initialText: String,
    private val autoFocus: Boolean = true,
    private val onTextChanged: (String) -> Unit,
    private val onSubmit: (String) -> Unit,
    private val onCaretChanged: (Int) -> Unit,
    private val onClosed: () -> Unit,
) : JFrame("Lingji Native IME") {

    val input: JTextComponent = if (singleLine) JTextField(initialText) else JTextArea(initialText)
    private var suppressEvents = false
    private var focusGainedAt = 0L

    init {
        isUndecorated = true
        defaultCloseOperation = DISPOSE_ON_CLOSE
        focusableWindowState = true

        val panel = JPanel(BorderLayout())
        panel.background = Color.WHITE
        panel.border = BorderFactory.createLineBorder(Color(214, 211, 206))
        input.font = Font("Microsoft YaHei UI", Font.PLAIN, 15)
        if (input is JTextField) {
            (input as JTextField).margin = Insets(8, 10, 8, 10)
        } else {
            (input as JTextArea).apply {
                lineWrap = true
                wrapStyleWord = true
                border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
            }
        }
        panel.add(input, BorderLayout.CENTER)
        contentPane = panel

        input.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = fire()
            override fun removeUpdate(e: DocumentEvent) = fire()
            override fun changedUpdate(e: DocumentEvent) = fire()
            private fun fire() {
                if (!suppressEvents) onTextChanged(input.text)
            }
        })
        input.addCaretListener { onCaretChanged(input.caretPosition) }

        input.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "native-esc")
        input.actionMap.put("native-esc", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) =
                closeWindow(submit = false, restoreOwner = true)
        })
        if (singleLine) {
            (input as JTextField).addActionListener {
                closeWindow(submit = true, restoreOwner = true)
            }
        } else {
            input.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "native-submit")
            input.actionMap.put("native-submit", object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) =
                    closeWindow(submit = true, restoreOwner = true)
            })
        }

        addWindowFocusListener(object : WindowFocusListener {
            override fun windowGainedFocus(e: WindowEvent) {
                focusGainedAt = System.currentTimeMillis()
            }

            override fun windowLostFocus(e: WindowEvent) {
                if (!isVisible) return
                // 打开瞬间可能先收到 lostFocus，忽略 250ms 内的抖动
                if (System.currentTimeMillis() - focusGainedAt < 250) return
                closeWindow(submit = false, restoreOwner = false)
            }
        })
    }

    fun open() {
        isVisible = true
        if (!autoFocus) return
        toFront()
        input.requestFocusInWindow()
        SwingUtilities.invokeLater { input.requestFocusInWindow() }
    }

    fun describeInputContext(): String {
        val ctx = input.inputContext
        return "locale=${ctx?.locale} enabled=${ctx?.isCompositionEnabled}"
    }

    fun enableComposition() {
        runCatching { input.inputContext?.setCompositionEnabled(true) }
    }

    fun setScreenBounds(r: Rectangle) {
        if (bounds != r) setBounds(r)
    }

    fun closeWindow(submit: Boolean, restoreOwner: Boolean) {
        if (!isVisible) return
        if (submit) onSubmit(input.text)
        suppressEvents = true
        isVisible = false
        dispose()
        onClosed()
        if (restoreOwner) ownerWindow.toFront()
    }
}
