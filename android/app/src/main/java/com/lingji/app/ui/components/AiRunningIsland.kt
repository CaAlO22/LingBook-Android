package com.lingji.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.lingji.app.ui.viewmodel.AiIslandLine

/**
 * 统一的 AI 运行岛，悬浮在应用上方中央。
 *
 * @param visible 是否显示。
 * @param title 当前 AI 操作标题，例如"正在整理…"。
 * @param lines 按换行拆分后的流式输出行；长句自动换行，组件高度固定为三行，超出时始终滚动到最新内容。
 *        思考内容（[AiIslandLine.isReasoning] 为 true）会与普通输出隔离显示，不会写入最终生成内容。
 */
@Composable
fun AiRunningIsland(
    visible: Boolean,
    title: String,
    lines: List<AiIslandLine>,
    onStop: () -> Unit = {},
    showStop: Boolean = true,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically { -it / 2 },
        exit = fadeOut() + slideOutVertically { -it / 2 },
        modifier = modifier.zIndex(100f)
    ) {
        // 信息岛：AI 岛避开状态栏与挖孔/刘海。部分机型/横屏折叠屏的状态栏高度大于原来的
        // 固定 32dp，岛会被系统栏盖住上半截，看起来"只显示了一半"。
        val topInset = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = topInset + 8.dp, start = 24.dp, end = 24.dp),
            contentAlignment = Alignment.TopCenter
        ) {
            IslandContent(title = title, lines = lines, onStop = onStop, showStop = showStop)
        }
    }
}

@Composable
private fun IslandContent(
    title: String,
    lines: List<AiIslandLine>,
    onStop: () -> Unit,
    showStop: Boolean
) {
    val scrollState = rememberScrollState()
    // 固定 3 行高度，随系统字号缩放
    val threeLineHeight = with(LocalDensity.current) {
        (MaterialTheme.typography.bodySmall.lineHeight * 3).toDp()
    }
    val pulse = rememberInfiniteTransition(label = "island_pulse")
    val pulseAlpha by pulse.animateFloat(
        initialValue = 0.4f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_alpha"
    )

    // 信息岛：内容改为自动换行后只可见最近几行，最多保留最近若干条，避免长输出时把全部行都排版一遍
    val visibleLines = lines.takeLast(12)

    // 信息岛：长句换行后会超出三行高度，始终跟随到底部，保证最新文字可见，用户能判断 AI 是否卡住
    LaunchedEffect(scrollState) {
        snapshotFlow { scrollState.maxValue }.collect { scrollState.scrollTo(it) }
    }

    Box(
        modifier = Modifier
            .shadow(10.dp, RoundedCornerShape(28.dp))
            .clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.96f))
            .widthIn(min = 200.dp, max = 360.dp)
            .padding(horizontal = 20.dp, vertical = 8.dp)
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(MaterialTheme.colorScheme.tertiary.copy(alpha = pulseAlpha))
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    // 标题里带着「手机操控中… · 【任务】中的【节点】」，节点名偏长时折行而不是直接省略
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (showStop) {
                    IconButton(
                        onClick = onStop,
                        modifier = Modifier.size(22.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Stop,
                            contentDescription = "停止",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }

            if (visibleLines.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(threeLineHeight)
                        .verticalScroll(scrollState)
                ) {
                    visibleLines.forEach { line ->
                        Text(
                            text = line.text.ifBlank { " " },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (line.isReasoning) {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            fontStyle = if (line.isReasoning) FontStyle.Italic else FontStyle.Normal,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}
