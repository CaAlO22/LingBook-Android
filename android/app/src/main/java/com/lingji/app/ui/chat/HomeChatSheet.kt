package com.lingji.app.ui.chat

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.lingji.app.R
import com.lingji.app.ui.components.DeleteConfirmDialog
import com.lingji.app.ui.components.GlassOutlinedTextField
import com.lingji.app.ui.components.GlassSurface
import com.lingji.app.ui.components.LingjiDialog
import com.lingji.app.ui.components.LingjiDialogConfirmButton
import com.lingji.app.ui.components.LingjiDialogDismissButton
import com.lingji.app.ui.components.arrowKeyCursorBehavior
import com.lingji.app.ui.components.enterSendBehavior
import com.lingji.app.ui.viewmodel.HomeFragmentData
import com.lingji.app.util.copyPlainText
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 碎片输入面板（全屏浮层，仅笔记列表页入口）。
 * 三页重构后 Agent 对话已独立为 Lingent 页，本面板只保留碎片模式：
 * 碎片列表、编辑/删除、整理与快速记录输入。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeChatSheet(
    fragments: List<HomeFragmentData>,
    onRecord: (String) -> Unit,
    onDeleteFragment: (Int) -> Unit,
    onEditFragment: (Int, String) -> Unit,
    onOrganizeFragments: () -> Unit,
    onDismiss: () -> Unit
) {
    var inputText by remember { mutableStateOf(TextFieldValue("")) }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val inputFocusRequester = remember { FocusRequester() }
    var pendingDeleteFragmentIndex by remember { mutableStateOf<Int?>(null) }
    var editingFragmentIndex by remember { mutableStateOf<Int?>(null) }
    var showOrganizeConfirm by remember { mutableStateOf(false) }
    val fragmentDateFormat = remember { SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()) }
    val context = LocalContext.current

    val submitInput: () -> Unit = {
        val text = inputText.text.trim()
        if (text.isNotBlank()) {
            onRecord(text)
            inputText = TextFieldValue("")
        }
    }

    BackHandler(onBack = onDismiss)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp)
                .align(Alignment.Center)
                .statusBarsPadding()
                .imePadding()
        ) {
            // --- Top Bar ---
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.fragment_mode),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.weight(1f))
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Close",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // --- Fragment list ---
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                items(fragments.size) { index ->
                    val fragment = fragments[index]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        GlassSurface(
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                // 长按碎片气泡复制正文
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .combinedClickable(
                                        onClick = {},
                                        onLongClick = { context.copyPlainText(fragment.content) }
                                    )
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                Text(
                                    text = "[${index + 1}]",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.padding(end = 6.dp, top = 2.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = fragment.content,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    if (fragment.timestamp != null) {
                                        Text(
                                            text = fragmentDateFormat.format(Date(fragment.timestamp)),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                            modifier = Modifier.padding(top = 2.dp)
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { editingFragmentIndex = index },
                                    modifier = Modifier.size(20.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Edit,
                                        contentDescription = stringResource(R.string.cd_edit),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { pendingDeleteFragmentIndex = index },
                                    modifier = Modifier.size(20.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = "删除碎片",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // --- Organize button ---
            if (fragments.isNotEmpty()) {
                Surface(
                    onClick = { showOrganizeConfirm = true },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = "整理 (${fragments.size} 条碎片)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onTertiary,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp)
                    )
                }
            }

            // --- Input Area ---
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                GlassSurface(
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    BasicTextField(
                        value = inputText,
                        onValueChange = { inputText = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                            .focusRequester(inputFocusRequester)
                            .arrowKeyCursorBehavior(inputText, { inputText = it }) { textLayout }
                            .enterSendBehavior(submitInput),
                        maxLines = 5,
                        onTextLayout = { textLayout = it },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.tertiary),
                        decorationBox = { innerTextField ->
                            Box(modifier = Modifier.fillMaxWidth()) {
                                if (inputText.text.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.home_fragment_bar_hint),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    )
                                }
                                innerTextField()
                            }
                        }
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                val canSend = inputText.text.isNotBlank()
                TextButton(
                    onClick = submitInput,
                    enabled = canSend,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.height(44.dp)
                ) {
                    Text(
                        text = "记录",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (canSend) MaterialTheme.colorScheme.tertiary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                    )
                }
            }
        }
    }

    pendingDeleteFragmentIndex?.let { index ->
        DeleteConfirmDialog(
            title = stringResource(R.string.delete),
            text = stringResource(R.string.delete_fragment_confirm),
            onConfirm = {
                onDeleteFragment(index)
                pendingDeleteFragmentIndex = null
            },
            onDismiss = { pendingDeleteFragmentIndex = null }
        )
    }

    editingFragmentIndex?.let { index ->
        val fragment = fragments.getOrNull(index)
        if (fragment == null) {
            // 碎片已在编辑期间被移除（如被整理），关闭编辑弹窗。
            LaunchedEffect(Unit) { editingFragmentIndex = null }
        } else {
            var editContent by remember(index, fragment.content) { mutableStateOf(fragment.content) }
            LingjiDialog(
                onDismissRequest = { editingFragmentIndex = null },
                title = { Text(stringResource(R.string.edit_fragment)) },
                text = {
                    GlassOutlinedTextField(
                        value = editContent,
                        onValueChange = { editContent = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 4,
                        maxLines = 8
                    )
                },
                confirmButton = {
                    LingjiDialogConfirmButton(
                        text = stringResource(R.string.save),
                        enabled = editContent.isNotBlank(),
                        onClick = {
                            onEditFragment(index, editContent)
                            editingFragmentIndex = null
                        }
                    )
                },
                dismissButton = {
                    LingjiDialogDismissButton(
                        text = stringResource(R.string.cancel),
                        onClick = { editingFragmentIndex = null }
                    )
                }
            )
        }
    }

    if (showOrganizeConfirm) {
        DeleteConfirmDialog(
            title = stringResource(R.string.organize),
            text = stringResource(R.string.organize_clear_confirm),
            confirmText = stringResource(R.string.organize),
            onConfirm = {
                onOrganizeFragments()
                showOrganizeConfirm = false
            },
            onDismiss = { showOrganizeConfirm = false }
        )
    }
}