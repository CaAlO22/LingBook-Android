package com.lingji.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration

enum class NotebookWindowClass { COMPACT, EXPANDED }

private const val EXPANDED_SHORT_SIDE_DP = 600

fun classifyNotebookWindow(widthDp: Int, heightDp: Int): NotebookWindowClass {
    return if (minOf(widthDp, heightDp) >= EXPANDED_SHORT_SIDE_DP) {
        NotebookWindowClass.EXPANDED
    } else {
        NotebookWindowClass.COMPACT
    }
}

@Composable
fun rememberNotebookWindowClass(): NotebookWindowClass {
    val configuration = LocalConfiguration.current
    return remember(configuration.screenWidthDp, configuration.screenHeightDp) {
        classifyNotebookWindow(configuration.screenWidthDp, configuration.screenHeightDp)
    }
}
