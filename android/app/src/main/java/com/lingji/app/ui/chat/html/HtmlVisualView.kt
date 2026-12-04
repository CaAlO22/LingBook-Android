package com.lingji.app.ui.chat.html

import android.webkit.WebView
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lingji.app.R
import com.lingji.app.ui.components.takeIfUsable

private fun Color.toCssHex(): String = String.format("#%06X", 0xFFFFFF and this.toArgb())

/** 流式期间未闭合围栏的占位卡片。 */
@Composable
fun HtmlPendingCard(modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.tertiary
            )
            Text(
                text = stringResource(R.string.html_visual_loading),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 内联图示：静态快照 Image + 点击打开全屏沙箱交互。
 * 快照按 (内容 hash, 宽度, 主题) 缓存，宽度/主题变化自动重渲染。
 */
@Composable
fun HtmlVisualView(
    html: String,
    widthPx: Int,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val bg = MaterialTheme.colorScheme.background.toCssHex()
    val fg = MaterialTheme.colorScheme.onBackground.toCssHex()
    val key = remember(html, widthPx, bg, fg) {
        HtmlSnapshotRenderer.cacheKey(html, widthPx, "$bg|$fg")
    }
    var bitmap by remember(key) { mutableStateOf(HtmlSnapshotRenderer.cached(key)) }
    var failed by remember(key) { mutableStateOf(false) }
    var retryTick by remember(key) { mutableStateOf(0) }
    var showInteractive by remember { mutableStateOf(false) }
    // 已知快照尺寸：重新渲染期间按原高度占位，避免高度塌陷后恢复造成列表跳变
    val knownSize = remember(key) { HtmlSnapshotRenderer.sizeOf(key) }

    LaunchedEffect(key, retryTick) {
        if (bitmap == null && !failed) {
            val result = HtmlSnapshotRenderer.render(context, html, widthPx, bg, fg)
            if (result != null) {
                HtmlSnapshotRenderer.put(key, result)
                bitmap = result
            } else {
                failed = true
            }
        }
    }

    // 快照位归 HtmlSnapshotRenderer 的 LruCache 所有（已登记为共享，任何释放策略都不会回收它），
    // 本组件只画不释放。这里的守卫用统一兜底：万一被别的持有者回收，宁可少画一帧也不要崩。
    val bmp = bitmap.takeIfUsable()
    when {
        bmp != null -> {
            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .clickable { showInteractive = true }
            ) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = stringResource(R.string.html_visual_interactive),
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(bmp.width.toFloat() / bmp.height.coerceAtLeast(1).toFloat())
                )
                Surface(
                    shape = RoundedCornerShape(topStart = 10.dp, bottomEnd = 10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
                    modifier = Modifier.align(Alignment.BottomEnd)
                ) {
                    Text(
                        text = stringResource(R.string.html_visual_interactive),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }
        failed -> {
            // 降级：渲染不出来也要让用户看到内容本身，而不是只剩一块空白。
            var showSource by remember(key) { mutableStateOf(true) }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                modifier = modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.html_visual_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { showSource = !showSource }) {
                            Text(
                                stringResource(
                                    if (showSource) R.string.html_visual_hide_source
                                    else R.string.html_visual_show_source
                                )
                            )
                        }
                        TextButton(onClick = { failed = false; retryTick++ }) {
                            Text(stringResource(R.string.html_visual_retry))
                        }
                    }
                    if (showSource) {
                        SelectionContainer {
                            Text(
                                text = html,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 240.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(top = 4.dp)
                            )
                        }
                    }
                }
            }
        }
        else -> {
            if (knownSize != null && knownSize[1] > 0) {
                Box(
                    modifier = modifier
                        .fillMaxWidth()
                        .aspectRatio(knownSize[0].toFloat() / knownSize[1].toFloat()),
                    contentAlignment = Alignment.Center
                ) {
                    HtmlPendingCard()
                }
            } else {
                HtmlPendingCard(modifier)
            }
        }
    }

    if (showInteractive) {
        HtmlVisualSheet(html = html, backgroundCss = bg, foregroundCss = fg, onDismiss = { showInteractive = false })
    }
}

/** 全屏沙箱交互：同一时刻至多一个活 WebView，关闭即销毁。 */
@Composable
fun HtmlVisualSheet(
    html: String,
    backgroundCss: String,
    foregroundCss: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val wrapped = remember(html, backgroundCss, foregroundCss) {
        HtmlSandbox.wrapHtml(html, backgroundCss, foregroundCss, withBridge = false)
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.html_visual_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.html_visual_close),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            HtmlSandbox.configure(this, ctx)
                            loadDataWithBaseURL(HtmlSandbox.ASSET_ORIGIN, wrapped, "text/html", "utf-8", null)
                        }
                    },
                    onRelease = { it.destroy() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            }
        }
    }
}