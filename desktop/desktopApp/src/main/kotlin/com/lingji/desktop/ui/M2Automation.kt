package com.lingji.desktop.ui

import com.lingji.core.model.Subject
import com.lingji.core.model.PageIndexEntry
import com.lingji.core.model.TodoRepeat
import com.lingji.core.model.TodoRepeatType
import com.lingji.desktop.data.io.NotebookPdf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.lingji.core.model.SubjectType
import com.lingji.core.model.TodoItem
import com.lingji.desktop.data.io.LibraryIo
import kotlinx.coroutines.delay
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Window
import java.awt.event.KeyEvent
import java.io.File
import javax.imageio.ImageIO

/**
 * M2 自动化取证：
 * - `--ui DIR`：建库 → 截图（列表 / 编辑器 / 预览含表格与 HTML 块 / 待办 / 原生输入回车提交）→ 导出 JSON+Markdown。
 * - `--check DIR`：用同一数据库重启，读库截图并逐项校验持久化结果。
 * 证据全部写进 DIR（新目录），不覆盖 M1 的 evidence。
 */
suspend fun runM2UiAutomation(store: LibraryStore, window: Window, dir: File) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        logln("M2 UI 自动化 ${java.time.LocalDateTime.now()}")
        logln("data=${store.dbPath}")
        logln("window=${window.bounds}")

        delay(1200)
        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        delay(600)
        logln("bounds(capture)=${window.bounds} alwaysOnTop=${window.isAlwaysOnTop}")

        capture(window, File(shots, "00-welcome.png"))
        // 造数据：文件夹 + 笔记本（表格/代码/行内 HTML/复杂 HTML 块）+ 待办 + 碎片
        val folder = store.repo.createFolder("学习")
        val note = store.repo.createNote(SubjectType.NOTEBOOK, folder.id, "灵记桌面版 M2")
        val firstPage = note.pages.orEmpty().first()
        store.repo.savePage(note.id, firstPage.copy(title = "渲染验证", content = DEMO_MARKDOWN))

        val todo = store.repo.createNote(SubjectType.TODO, null, "今日待办")
        store.repo.upsertTodo(todo.id, TodoItem(content = "验证 SQLite 持久化", sortOrder = 0))
        store.repo.upsertTodo(todo.id, TodoItem(content = "检查表格与 HTML 兜底", sortOrder = 1))
        store.repo.upsertTodo(todo.id, TodoItem(content = "导出 JSON / Markdown", sortOrder = 2, isDone = true))

        val fragment = store.repo.createNote(SubjectType.FRAGMENT, folder.id, "碎片示例")
        store.repo.updateSubject(
            fragment.copy(
                aggregatedNote = "# 碎片聚合\n\n- 碎片输入 → AI 合并（M3 接入）\n- 桌面端已具备本地编辑与渲染能力"
            )
        )

        store.reload()
        val robot = Robot()
        suspend fun dialog(key: Int, shot: String) {
            check(window.isFocused) { "测试窗口已失焦" }
            robot.keyPress(KeyEvent.VK_CONTROL)
            try { robot.keyPress(key); robot.keyRelease(key) } finally { robot.keyRelease(KeyEvent.VK_CONTROL) }
            delay(850)
            val surface = window.ownedWindows.firstOrNull { it.isFocused } ?: window
            check(surface.isFocused) { "对话框已失焦" }
            capture(surface, File(shots, shot))
            robot.keyPress(KeyEvent.VK_ESCAPE)
            robot.keyRelease(KeyEvent.VK_ESCAPE)
            delay(550)
            check(store.state.value.editor != null) { "对话框未打开" }
        }
        store.openNote(fragment.id)
        store.updatePlan("## 三天阅读计划\n\n- 第一天　浏览目录，标出核心问题\n- 第二天　整理重点，写一段摘要\n- 第三天　合上书，试着向朋友复述")
        store.addFragment("每次读完一章，先用自己的话写下核心观点。")
        store.addFragment("将书中的例子与本周遇到的问题联系起来。")
        check(store.flush())
        delay(850)
        capture(window, File(shots, "00-fragments.png"))
        dialog(KeyEvent.VK_L, "00-plan.png")
        store.closeEditor()
        delay(900)
        capture(window, File(shots, "01-library.png"))
        logln("shot 01-library.png")

        store.openNote(note.id)
        delay(900)
        capture(window, File(shots, "02-editor-source.png"))
        logln("shot 02-editor-source.png")

        val page = store.state.value.editor!!.subject.pages.orEmpty().first()
        store.applyPageIndex(page, PageIndexEntry(page.id, page.title, listOf("排版", "富文本", "表格"), "验证笔记的表格和代码显示效果"))
        check(store.flush())
        dialog(KeyEvent.VK_F, "02-index.png")
        val book = store.state.value.editor!!.subject
        withContext(Dispatchers.IO) {
            val pdf = File(dir, "pages.pdf")
            NotebookPdf.write(pdf, book, 1..1)
            check(NotebookPdf.read(pdf, null, true).pages.orEmpty().first().content.contains("灵记"))
            check(NotebookPdf.read(pdf, null, false).pages.orEmpty().first().content.startsWith("![PDF "))
        }
        logln("PASS PDF 导出、中文回读及原版式导入")
        store.togglePreview()
        delay(3500) // 等 JavaFX WebView 首次初始化
        capture(window, File(shots, "03-preview-top.png"))
        logln("shot 03-preview-top.png")

        check(window.isFocused) { "测试窗口已失焦" }
        robot.mouseMove(window.bounds.x + 460, window.bounds.y + 620)
        robot.mouseWheel(10)
        delay(900)
        capture(window, File(shots, "04-preview-html.png"))
        logln("shot 04-preview-html.png（滚轮下滑，WebView HTML 块）")

        store.openNote(todo.id)
        store.setRepeat(TodoRepeat(TodoRepeatType.WEEKDAYS))
        val time = java.time.LocalTime.now().plusHours(2)
        store.setReminder(null, ReminderTime(minutes = time.hour * 60 + 15))
        check(store.flush())
        delay(900)
        capture(window, File(shots, "05-todo.png"))
        logln("shot 05-todo.png")
        check(window.isFocused)
        val pane = (window as javax.swing.RootPaneContainer).contentPane
        val origin = pane.locationOnScreen
        val left = origin.x + 44
        val top = origin.y + 298
        check(pane.width > 100 && pane.height > 400)
        robot.mouseMove(left, top)
        val button = java.awt.event.InputEvent.BUTTON1_DOWN_MASK
        robot.mousePress(button)
        try {
            for (i in 1..12) {
                delay(30)
                robot.mouseMove(left, top + i * 5)
            }
            delay(200)
        } finally { robot.mouseRelease(button) }
        delay(500)
        check(store.flush())
        check(store.repo.load().subjects.first { it.id == todo.id }.todoItems.first().content == "检查表格与 HTML 兜底") {
            "未完成拖动排序"
        }
        logln("PASS 鼠标拖动排序")

        // 原生输入窗口真的能写回：打开添加框 → Robot 输入数字（不依赖中英文输入模式）→ Enter
        store.requestTodoInput()
        delay(2200)
        check(NativeImeHostProcess.shared().isVisible) { "原生输入窗口未显示" }
        typeAscii(robot, "724913")
        robot.delay(250)
        robot.keyPress(KeyEvent.VK_ENTER)
        robot.keyRelease(KeyEvent.VK_ENTER)
        delay(1000)
        if (store.repo.stats().todos < 4) {
            // 首次 Enter 可能被输入法用于上屏，补一次
            robot.keyPress(KeyEvent.VK_ENTER)
            robot.keyRelease(KeyEvent.VK_ENTER)
            delay(1000)
        }
        val afterIme = store.repo.stats()
        check(afterIme.todos == 4) { "原生输入未成功提交" }
        logln("native ime submit -> todos=${afterIme.todos} (期望 4)")
        capture(window, File(shots, "06-todo-ime-added.png"))
        logln("shot 06-todo-ime-added.png（NativeImeTextField + Enter 提交）")

        store.closeEditor()
        delay(700)
        capture(window, File(shots, "07-library-after.png"))
        logln("shot 07-library-after.png")

        // 导出
        val snapshot = store.repo.load()
        val json = LibraryIo.writeJson(File(dir, "library.json"), snapshot)
        val mdCount = LibraryIo.writeAllMarkdown(File(dir, "markdown"), snapshot)
        val stats = store.repo.stats()
        logln("stats: folders=${stats.folders} subjects=${stats.subjects} pages=${stats.pages} fragments=${stats.fragments} todos=${stats.todos}")
        logln("export json=${json.absolutePath} (${json.length()} bytes)")
        logln("export markdown count=$mdCount -> ${File(dir, "markdown").absolutePath}")
        snapshot.subjects.forEach { s ->
            logln("subject ${s.type} ${s.id} title=${s.title} folder=${s.folderId} pages=${s.pages?.size ?: 0} todos=${s.todoItems.size}")
        }
        logln("RESULT: PASS")
    }.onFailure { e ->
        logln("RESULT: FAIL")
        logln(e.stackTraceToString())
        runCatching { capture(window, File(dir, "screens/failure.png")) }
    }
    File(dir, "run.txt").writeText(log.toString(), Charsets.UTF_8)
}

suspend fun runM2Check(store: LibraryStore, window: Window, dir: File) {
    val log = StringBuilder()
    fun logln(line: String) = log.appendLine(line)
    runCatching {
        dir.mkdirs()
        val shots = File(dir, "screens").apply { mkdirs() }
        delay(1500)
        window.isAlwaysOnTop = true
        window.toFront()
        window.requestFocus()
        store.reload()
        delay(900)
        capture(window, File(shots, "10-relaunch.png"))

        val snapshot = store.repo.load()
        val stats = store.repo.stats()
        val notebook = snapshot.subjects.firstOrNull { it.type == SubjectType.NOTEBOOK && it.title == "灵记桌面版 M2" }
        val todo = snapshot.subjects.firstOrNull { it.type == SubjectType.TODO }
        val content = notebook?.pages.orEmpty().firstOrNull()?.content.orEmpty()
        val checks = listOf(
            "文件夹「学习」存在" to snapshot.folders.any { it.name == "学习" },
            "笔记本「灵记桌面版 M2」存在" to (notebook != null),
            "Markdown 内容含表格" to content.contains("| 模块 |"),
            "Markdown 内容含 JavaFX WebView 段落" to content.contains("JavaFX WebView"),
            "学习计划已保存" to snapshot.subjects.any { it.studyPlan.contains("三天阅读计划") },
            "索引关键词可检索" to (notebook?.searchPages("富文本")?.size == 1),
            "重复规则及提醒已保存" to (todo?.todoRepeat?.type == TodoRepeatType.WEEKDAYS && todo.todoReminderEnabled),
            "两条碎片已保存" to snapshot.subjects.any { it.unmergedFragments.size == 2 },
            "拖动顺序已保存" to (todo?.todoItems?.firstOrNull()?.content == "检查表格与 HTML 兜底"),
            "待办 4 条（含原生输入项）" to (todo?.todoItems?.size == 4 && todo.todoItems.any { it.content == "724913" }),
        )
        logln("M2 重启校验 ${java.time.LocalDateTime.now()}")
        logln("data=${store.dbPath}")
        logln("stats: folders=${stats.folders} subjects=${stats.subjects} pages=${stats.pages} fragments=${stats.fragments} todos=${stats.todos}")
        logln("shot 10-relaunch.png")
        checks.forEach { (name, ok) -> logln("${if (ok) "PASS" else "FAIL"}  $name") }
        val exported = File(dir, "library.json")
        val jsonValid = if (exported.exists()) {
            val imported = runCatching { LibraryIo.readJson(exported) }.getOrNull()
            logln("json 回读：${if (imported != null) "PASS subjects=${imported.subjects.size}" else "FAIL"}")
            imported?.subjects?.size == snapshot.subjects.size
        } else {
            logln("json 回读：FAIL 文件不存在")
            false
        }
        val mdDir = File(dir, "markdown")
        logln("markdown 导出文件：${mdDir.listFiles()?.joinToString { it.name } ?: "无"}")
        snapshot.subjects.forEach { s -> logln("subject ${s.type} title=${s.title}") }
        val allPass = checks.all { it.second } && jsonValid && mdDir.listFiles()?.size == snapshot.subjects.size
        logln("RESULT: ${if (allPass) "PASS" else "FAIL"}")
    }.onFailure { e ->
        logln("RESULT: FAIL")
        logln(e.stackTraceToString())
    }
    File(dir, "check.txt").writeText(log.toString(), Charsets.UTF_8)
}

private fun capture(window: Window, file: File) {
    file.parentFile?.mkdirs()
    val component = (window as? javax.swing.RootPaneContainer)?.contentPane ?: window
    val origin = component.locationOnScreen
    val bounds = Rectangle(origin.x, origin.y, component.width, component.height)
    val image = Robot().createScreenCapture(bounds)
    ImageIO.write(image, "png", file)
}

private fun typeAscii(robot: Robot, text: String) {
    text.forEach { ch ->
        val code = KeyEvent.getExtendedKeyCodeForChar(ch.code)
        if (code != KeyEvent.VK_UNDEFINED) {
            robot.keyPress(code)
            robot.keyRelease(code)
            robot.delay(40)
        }
    }
}

private val DEMO_MARKDOWN = """
# 灵记桌面版 M2

本地优先的知识库 **桌面端骨架**：SQLite 持久化，commonmark 渲染。

## 能力清单

- 文件夹 / 笔记 / 待办列表与编辑
- Markdown 渲染：commonmark + Jsoup 白名单
- 复杂 HTML：JavaFX WebView 兜底
- 导入导出：JSON 与 Markdown

| 模块 | 实现 | 状态 |
| --- | :---: | ---: |
| 数据层 | SQLite JDBC | 完成 |
| Markdown | commonmark | 完成 |
| HTML 兜底 | JavaFX WebView | 验证中 |

```kotlin
fun greeting() = "灵记 desktop M2"
```

行内 HTML：<mark>高亮</mark>、<span style="color:#9333EA">紫色强调</span>；危险标签会被清洗：<script>alert("x")</script>

> 约束：不改 Android 源码；每个里程碑都要有可运行证据。

<div style="padding:14px;background:#F3E8FF;border:1px solid #D8B4FE;border-radius:12px">
  <b>复杂 HTML 块</b><br/>
  这一段由 JavaFX WebView 渲染，覆盖 commonmark 无法表达的 HTML。
</div>
""".trimIndent()

@Suppress("unused")
private fun Subject.debugLine(): String = "$type ${title}"
