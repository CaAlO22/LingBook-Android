package com.lingji.app.ui.chat

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.lingji.app.data.db.entities.HomeFragmentEntity
import com.lingji.app.domain.model.FragmentAssignment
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
    fragments: List<HomeFragmentEntity>,
    onRecord: (String, (Boolean) -> Unit) -> Unit,
    onDeleteFragment: (HomeFragmentEntity, (Boolean) -> Unit) -> Unit,
    onEditFragment: (HomeFragmentEntity, String, (Boolean) -> Unit) -> Unit,
    onOrganizeFragments: () -> Unit,
    plan: List<FragmentAssignment>,
    archiving: Boolean,
    onConfirmPlan: (Set<Long>) -> Unit,
    onDismissPlan: () -> Unit,
    notice: Int?,
    onNoticeShown: () -> Unit,
    onDismiss: () -> Unit
) {
    var inputText by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val inputFocusRequester = remember { FocusRequester() }
    var deleting by remember { mutableStateOf<HomeFragmentEntity?>(null) }
    var editing by remember { mutableStateOf<HomeFragmentEntity?>(null) }
    var writing by remember { mutableStateOf(false) }
    var showOrganizeConfirm by remember { mutableStateOf(false) }
    val fragmentDateFormat = remember { SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()) }
    val context = LocalContext.current

    LaunchedEffect(notice) {
        if (notice != null) {
            Toast.makeText(context, notice, Toast.LENGTH_LONG).show()
            onNoticeShown()
        }
    }

    fun finishWrite(saved: Boolean) {
        writing = false
        if (!saved) Toast.makeText(context, R.string.fragment_write_failed, Toast.LENGTH_LONG).show()
    }

    val submitInput: () -> Unit = {
        val text = inputText.text.trim()
        if (!writing && text.isNotBlank()) {
            writing = true
            onRecord(text) { saved ->
                if (saved) inputText = TextFieldValue("")
                finishWrite(saved)
            }
        }
    }

    BackHandler { if (!writing) onDismiss() }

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
                    enabled = !writing,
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
                items(fragments.size, key = { fragments[it].id }) { index ->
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
                                    onClick = { editing = fragment },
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
                                    onClick = { deleting = fragment },
                                    modifier = Modifier.size(20.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = stringResource(R.string.cd_delete),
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
                    enabled = !writing,
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.fragment_organize_count, fragments.size),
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
                        readOnly = writing,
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
                val canSend = !writing && inputText.text.isNotBlank()
                TextButton(
                    onClick = submitInput,
                    enabled = canSend,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.height(44.dp)
                ) {
                    Text(
                        text = stringResource(R.string.fragment_record),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (canSend) MaterialTheme.colorScheme.tertiary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                    )
                }
            }
        }
    }

    deleting?.let { row ->
        DeleteConfirmDialog(
            title = stringResource(R.string.delete),
            text = stringResource(R.string.delete_fragment_confirm),
            onConfirm = {
                if (!writing) {
                    writing = true
                    onDeleteFragment(row) { saved ->
                        deleting = null
                        finishWrite(saved)
                    }
                }
            },
            onDismiss = { if (!writing) deleting = null }
        )
    }

    editing?.let { row ->
        var editContent by remember(row.id) { mutableStateOf(row.content) }
        val dismiss = { if (!writing) editing = null }
        LingjiDialog(
            onDismissRequest = dismiss,
            title = { Text(stringResource(R.string.edit_fragment)) },
            text = {
                GlassOutlinedTextField(
                    value = editContent,
                    onValueChange = { editContent = it },
                    readOnly = writing,
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 4,
                    maxLines = 8
                )
            },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.save),
                    enabled = !writing && editContent.isNotBlank(),
                    onClick = {
                        if (!writing) {
                            writing = true
                            onEditFragment(row, editContent) { saved ->
                                if (saved) editing = null
                                finishWrite(saved)
                            }
                        }
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(text = stringResource(R.string.cancel), onClick = dismiss)
            }
        )
    }

    if (showOrganizeConfirm) {
        LingjiDialog(
            onDismissRequest = { showOrganizeConfirm = false },
            title = { Text(stringResource(R.string.organize)) },
            text = { Text(stringResource(R.string.fragment_plan_request)) },
            confirmButton = {
                LingjiDialogConfirmButton(
                    text = stringResource(R.string.fragment_plan_generate),
                    onClick = {
                        showOrganizeConfirm = false
                        onOrganizeFragments()
                    }
                )
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = { showOrganizeConfirm = false }
                )
            }
        )
    }

    // 方案到达时不能打断正在进行的编辑或删除。
    if (plan.isNotEmpty() && editing == null && deleting == null && !showOrganizeConfirm && !writing) {
        FragmentPlanDialog(plan, fragments, archiving, onConfirmPlan, onDismissPlan)
    }
}

@Composable
private fun FragmentPlanDialog(
    plan: List<FragmentAssignment>,
    fragments: List<HomeFragmentEntity>,
    archiving: Boolean,
    onConfirm: (Set<Long>) -> Unit,
    onDismiss: () -> Unit
) {
    val dateFormat = remember { SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.getDefault()) }
    val current = remember(fragments) { fragments.associateBy { it.id } }
    var excluded by remember(plan) { mutableStateOf(emptySet<Long>()) }
    val eligible = plan.filter { current[it.source.id] == it.source }.map { it.source.id }.toSet()
    val selected = eligible - excluded
    LingjiDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fragment_plan_title)) },
        text = {
            LazyColumn {
                items(plan, key = { it.source.id }) { (source, target) ->
                    val checked = source.id in selected
                    Row(
                        modifier = Modifier.fillMaxWidth().toggleable(
                            value = checked,
                            enabled = !archiving && source.id in eligible,
                            onValueChange = { checkedNow ->
                                excluded = if (checkedNow) excluded - source.id else excluded + source.id
                            }
                        ).padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked, onCheckedChange = null, enabled = !archiving && source.id in eligible)
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(
                                text = source.timestamp?.let { dateFormat.format(Date(it)) }
                                    ?: stringResource(R.string.fragment_time_unknown),
                                style = MaterialTheme.typography.labelSmall
                            )
                            Text(source.content)
                            Text(
                                text = when {
                                    source.id !in eligible -> stringResource(R.string.fragment_source_changed)
                                    target.create -> stringResource(R.string.fragment_target_new, target.title)
                                    else -> stringResource(R.string.fragment_target_existing, target.title)
                                },
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            LingjiDialogConfirmButton(
                text = if (archiving) stringResource(R.string.fragment_archiving)
                    else stringResource(R.string.fragment_archive_confirm, selected.size),
                enabled = !archiving && selected.isNotEmpty(),
                onClick = { onConfirm(selected) }
            )
        },
        dismissButton = {
            if (!archiving) LingjiDialogDismissButton(text = stringResource(R.string.cancel), onClick = onDismiss)
        }
    )
}
