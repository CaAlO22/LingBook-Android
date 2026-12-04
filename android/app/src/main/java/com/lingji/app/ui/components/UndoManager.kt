package com.lingji.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/**
 * 简单的撤销/重做管理器。
 *
 * 通过 [update] 记录新值，[undo] / [redo] 在状态中导航。
 * 支持通过 [reset] 从外部强制重置当前值并清空历史。
 */
class UndoManager<T>(
    initialValue: T,
    private val maxHistory: Int = 50
) {
    private val undoStack = ArrayDeque<T>()
    private val redoStack = ArrayDeque<T>()
    private var lastPushAt = 0L

    var value by mutableStateOf(initialValue)
        private set

    var canUndo by mutableStateOf(false)
        private set

    var canRedo by mutableStateOf(false)
        private set

    /**
     * 重置当前值并清空撤销/重做历史。
     */
    fun reset(newValue: T) {
        value = newValue
        undoStack.clear()
        redoStack.clear()
        updateStates()
    }

    /**
     * 记录新值。若与当前值相同则忽略；否则压入撤销栈并清空重做栈。
     *
     * @param coalesceMillis 距上次入栈不超过该时长时只更新当前值、不再压一份快照。
     *   笔记本一页正文可能内联整页图片的 Base64，逐键存档会把同一份内容复制几十遍。
     * @param nowMillis 时间注入点，便于单测。
     */
    fun update(
        newValue: T,
        coalesceMillis: Long = 0L,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        if (newValue == value) return
        val coalesced = coalesceMillis > 0L && undoStack.isNotEmpty() &&
            nowMillis - lastPushAt < coalesceMillis
        if (!coalesced) {
            undoStack.addLast(value)
            if (undoStack.size > maxHistory) undoStack.removeFirst()
            lastPushAt = nowMillis
        }
        redoStack.clear()
        value = newValue
        updateStates()
    }

    /**
     * 撤销到上一个记录值。返回当前值（撤销后的值），无可撤销时返回 null。
     */
    fun undo(): T? {
        if (undoStack.isEmpty()) return null
        val previous = undoStack.removeLast()
        redoStack.addLast(value)
        value = previous
        updateStates()
        return value
    }

    /**
     * 重做。返回当前值（重做后的值），无可重做时返回 null。
     */
    fun redo(): T? {
        if (redoStack.isEmpty()) return null
        val next = redoStack.removeLast()
        undoStack.addLast(value)
        value = next
        updateStates()
        return value
    }

    private fun updateStates() {
        canUndo = undoStack.isNotEmpty()
        canRedo = redoStack.isNotEmpty()
    }
}

@Composable
fun <T> rememberUndoManager(
    initialValue: T,
    maxHistory: Int = 50
): UndoManager<T> = remember { UndoManager(initialValue, maxHistory) }
