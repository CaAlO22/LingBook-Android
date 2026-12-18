package com.lingji.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.core.model.Subject
import com.lingji.core.model.TodoItem
import java.awt.Cursor
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import kotlin.math.roundToInt

internal fun Subject.orderedTasks() = todoItems.sortedWith(compareBy({ todoAutoSortDone && it.isDone }, { it.sortOrder }))

@Composable
internal fun TodoRows(note: Subject, store: LibraryStore, edit: (TodoItem) -> Unit, delete: (TodoItem) -> Unit) {
    val rows = remember(note.todoItems, note.todoAutoSortDone) { note.orderedTasks() }
    val list = rememberLazyListState()
    var previous by remember { mutableStateOf(rows.map { it.id }.toSet()) }
    LaunchedEffect(rows) {
        val added = rows.indexOfLast { it.id !in previous }
        previous = rows.map { it.id }.toSet()
        if (added >= 0) list.scrollToItem(added)
    }
    var source by remember { mutableIntStateOf(-1) }
    var y by remember { mutableFloatStateOf(0f) }
    val group = remember(rows, note.todoAutoSortDone, source) {
        if (note.todoAutoSortDone && source in rows.indices) {
            val split = rows.indexOfFirst { it.isDone }.let { if (it < 0) rows.size else it }
            if (rows[source].isDone) split..rows.lastIndex else 0 until split
        } else rows.indices
    }
    val target by remember(group) { derivedStateOf {
        if (source < 0 || group.isEmpty()) -1 else
            list.layoutInfo.visibleItemsInfo.minByOrNull { kotlin.math.abs(it.offset + it.size / 2f - y) }
                ?.index?.coerceIn(group) ?: source
    } }
    val drop by rememberUpdatedState(target)
    val edge = with(LocalDensity.current) { 40.dp.toPx() }
    LaunchedEffect(source, group) {
        if (source < 0) return@LaunchedEffect
        while (true) {
            withFrameNanos { }
            val bottom = list.layoutInfo.viewportEndOffset
            val speed = when {
                y < edge && target > group.first -> y - edge
                y > bottom - edge && target < group.last -> y + edge - bottom
                else -> 0f
            }
            if (speed != 0f) list.scrollBy(speed.coerceIn(-edge, edge) * .28f)
        }
    }

    // 手势属于列表，自动滚动回收原行时仍能继续拖动。松手后才提交一次排序。
    Box(Modifier.fillMaxSize().clipToBounds()) {
        LazyColumn(Modifier.fillMaxSize().pointerInput(rows, note.todoAutoSortDone) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (down.position.x !in 0f..28.dp.toPx()) return@awaitEachGesture
                val row = list.layoutInfo.visibleItemsInfo.firstOrNull {
                    down.position.y >= it.offset && down.position.y < it.offset + it.size
                } ?: return@awaitEachGesture
                source = row.index
                y = down.position.y
                down.consume()
                try {
                    val released = drag(down.id) { y = it.position.y; it.consume() }
                    if (released && drop in rows.indices && source != drop)
                        store.moveTodo(rows[source].id, rows[drop].id)
                } finally { source = -1 }
            }
        }, state = list) {
            itemsIndexed(rows, key = { _, item -> item.id }) { index, item ->
                val marker = if (target == index && target != source) Accent else Outline
                if (target == index && target < source) HorizontalDivider(color = marker)
                Row(Modifier.fillMaxWidth().background(if (index == source) AccentSoft else Color.Transparent)
                    .padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(28.dp, 40.dp).pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR))),
                        contentAlignment = Alignment.Center) { Glyph(Mark.Grip, InkSoft, 16) }
                    Checkbox(item.isDone, { store.toggleTodo(item.id) })
                    Text(item.content, Modifier.weight(1f).action { edit(item) }.padding(6.dp), fontSize = 15.sp,
                        color = if (item.isDone) InkSoft else Ink, textDecoration = if (item.isDone) TextDecoration.LineThrough else null)
                    ReminderButton(note, item.id, store)
                    DeskButton("", Mark.Edit, title = "编辑待办") { edit(item) }
                    Options(title = "待办操作", items = buildList {
                        add("复制内容" to {
                            runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(item.content), null) }
                                .onSuccess { store.toast("已复制") }.onFailure { store.toast("无法写入剪贴板") }
                            Unit
                        })
                        fun movable(to: Int) = to in rows.indices && (!note.todoAutoSortDone || rows[to].isDone == item.isDone)
                        if (movable(index - 1)) add("上移" to { store.moveTodo(item.id, rows[index - 1].id) })
                        if (movable(index + 1)) add("下移" to { store.moveTodo(item.id, rows[index + 1].id) })
                        add("删除待办" to { delete(item) })
                    })
                }
                if (target != index || target >= source) HorizontalDivider(color = marker)
            }
        }
        rows.getOrNull(source)?.let { item ->
            Surface(modifier = Modifier.offset { IntOffset(0, (y - 23.dp.toPx()).roundToInt()) }.fillMaxWidth(),
                color = CardWhite, shape = RoundedCornerShape(10.dp), shadowElevation = 6.dp) {
                Text(item.content, Modifier.padding(14.dp), color = Accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
