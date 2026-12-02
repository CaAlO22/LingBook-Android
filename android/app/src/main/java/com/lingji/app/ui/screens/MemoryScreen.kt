package com.lingji.app.ui.screens

import android.widget.Toast
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.lingji.app.R
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.data.db.entities.DiaryEntity
import com.lingji.app.data.db.entities.DiaryRevisionEntity
import com.lingji.app.data.db.entities.HabitAuditEntity
import com.lingji.app.data.db.entities.HabitEntity
import com.lingji.app.data.db.entities.ProfileClueEntity
import com.lingji.app.ui.components.mouseDragPageSwitch
import com.lingji.app.ui.viewmodel.MemoryViewModel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val MEMORY_CATEGORIES = listOf(
    "profile" to R.string.memory_cat_profile,
    "preference" to R.string.memory_cat_preference,
    "event" to R.string.memory_cat_event,
    "fact" to R.string.memory_cat_fact
)

private val DATE_PATTERN = Regex("^\\d{4}-\\d{2}-\\d{2}$")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryScreen(
    onBack: () -> Unit,
    viewModel: MemoryViewModel = hiltViewModel()
) {
    val memories by viewModel.memories.collectAsState()
    val diaries by viewModel.diaries.collectAsState()
    val habits by viewModel.habits.collectAsState()
    val profileClues by viewModel.profileClues.collectAsState()
    val diaryRevisions by viewModel.diaryRevisions.collectAsState()
    val habitAudits by viewModel.habitAudits.collectAsState()
    val habitStatementHistory by viewModel.habitStatementHistory.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current
    // 信息岛：四个记忆分类改为横向 Pager，支持左右滑动切换；pagerState 自带 saveable，
    // 旋转屏幕或进程恢复后仍停在原页。每页的滚动位置也独立保存，滑出去再滑回来不会回到顶部。
    val pagerState = rememberPagerState(pageCount = { 4 })
    val scope = rememberCoroutineScope()
    val pageListStates = List(4) { rememberLazyListState() }
    var editing by remember { mutableStateOf<AgentMemoryEntity?>(null) }
    var showAdd by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<AgentMemoryEntity?>(null) }
    var deletingDiary by remember { mutableStateOf<DiaryEntity?>(null) }
    var editingDiary by remember { mutableStateOf<DiaryEntity?>(null) }
    var draftDiaryBody by remember { mutableStateOf("") }
    var diaryHistory by remember { mutableStateOf<DiaryEntity?>(null) }
    var pendingRollback by remember { mutableStateOf<Pair<DiaryEntity, DiaryRevisionEntity>?>(null) }
    var editingHabit by remember { mutableStateOf<HabitEntity?>(null) }
    var draftHabitStatement by remember { mutableStateOf("") }
    var retiringHabit by remember { mutableStateOf<HabitEntity?>(null) }
    var habitHistory by remember { mutableStateOf<HabitEntity?>(null) }
    var draftContent by remember { mutableStateOf("") }
    var draftCategory by remember { mutableStateOf("fact") }

    LaunchedEffect(Unit) { viewModel.load() }
    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.consumeMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.memory_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    // 仅「记忆」页可新增，滑动切页时按钮随当前页出现或隐藏。
                    if (pagerState.currentPage == 0) {
                        IconButton(onClick = {
                            draftContent = ""
                            draftCategory = "fact"
                            showAdd = true
                        }) {
                            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.memory_add))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            CapsuleTabRow(
                labels = listOf(
                    R.string.memory_tab_memories,
                    R.string.memory_tab_diary,
                    R.string.memory_tab_habits,
                    R.string.memory_tab_clues
                ),
                selectedIndex = pagerState.currentPage,
                onSelect = { index -> scope.launch { pagerState.animateScrollToPage(index) } }
            )
            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .mouseDragPageSwitch(pagerState, scope)
            ) { page ->
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(start = 16.dp, end = 16.dp, top = 12.dp),
                    state = pageListStates[page],
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when (page) {
                        0 -> {
                            if (memories.isEmpty()) {
                                item {
                                    EmptyText(stringResource(R.string.memory_empty))
                                }
                            }
                            MEMORY_CATEGORIES.forEach { (category, labelRes) ->
                                val group = memories.filter { it.category == category }
                                if (group.isNotEmpty()) {
                                    item(key = "header_$category") {
                                        Text(
                                            stringResource(labelRes),
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(top = 10.dp)
                                        )
                                    }
                                    items(group, key = { it.id }) { memory ->
                                        MemoryCard(
                                            memory = memory,
                                            onEdit = {
                                                editing = memory
                                                draftContent = memory.content
                                                draftCategory = memory.category
                                            },
                                            onDelete = { deleting = memory }
                                        )
                                    }
                                }
                            }
                        }

                        1 -> {
                            if (diaries.isEmpty()) {
                                item { EmptyText(stringResource(R.string.diary_empty)) }
                            }
                            items(diaries, key = { it.id }) { diary ->
                                DiaryCard(
                                    diary = diary,
                                    onEdit = {
                                        editingDiary = diary
                                        draftDiaryBody = diary.body
                                    },
                                    onHistory = {
                                        viewModel.loadDiaryRevisions(diary.id)
                                        diaryHistory = diary
                                    },
                                    onDelete = { deletingDiary = diary }
                                )
                            }
                        }

                        2 -> {
                            if (habits.isEmpty()) {
                                item { EmptyText(stringResource(R.string.habit_empty)) }
                            }
                            val active = habits.filter { it.status == "active" }
                            val archived = habits.filter { it.status == "archived" }
                            if (active.isNotEmpty()) {
                                item(key = "habits_active_header") {
                                    SectionTitle(stringResource(R.string.habit_active))
                                }
                                items(active, key = { "habit_${it.key}" }) { habit ->
                                    HabitCard(
                                        habit = habit,
                                        onEdit = {
                                            editingHabit = habit
                                            draftHabitStatement = habit.statement
                                        },
                                        onRetire = { retiringHabit = habit },
                                        onHistory = {
                                            viewModel.loadHabitHistory(habit.key)
                                            habitHistory = habit
                                        }
                                    )
                                }
                            }
                            if (archived.isNotEmpty()) {
                                item(key = "habits_archived_header") {
                                    SectionTitle(stringResource(R.string.habit_archived))
                                }
                                items(archived, key = { "habit_${it.key}" }) { habit ->
                                    HabitCard(
                                        habit = habit,
                                        onEdit = {
                                            editingHabit = habit
                                            draftHabitStatement = habit.statement
                                        },
                                        onRetire = null,
                                        onHistory = {
                                            viewModel.loadHabitHistory(habit.key)
                                            habitHistory = habit
                                        }
                                    )
                                }
                            }
                        }

                        else -> {
                            if (profileClues.isEmpty()) {
                                item { EmptyText(stringResource(R.string.clue_empty)) }
                            }
                            items(profileClues, key = { it.id }) { clue ->
                                ProfileClueCard(
                                    clue = clue,
                                    onConfirm = { viewModel.confirmProfileClue(clue) },
                                    onIgnore = { viewModel.ignoreProfileClue(clue) }
                                )
                            }
                        }
                    }
                    item { Spacer(modifier = Modifier.size(24.dp)) }
                }
            }
        }
    }

    if (showAdd || editing != null) {
        AlertDialog(
            onDismissRequest = { showAdd = false; editing = null },
            title = {
                Text(stringResource(if (editing != null) R.string.memory_edit else R.string.memory_add))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MEMORY_CATEGORIES.forEach { (category, labelRes) ->
                            FilterChip(
                                selected = draftCategory == category,
                                onClick = { draftCategory = category },
                                label = { Text(stringResource(labelRes), style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                    OutlinedTextField(
                        value = draftContent,
                        onValueChange = { draftContent = it },
                        label = { Text(stringResource(R.string.memory_content_hint)) },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.save(editing?.id, draftContent, draftCategory)
                    showAdd = false
                    editing = null
                }) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { showAdd = false; editing = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    editingDiary?.let { diary ->
        AlertDialog(
            onDismissRequest = { editingDiary = null },
            title = { Text(stringResource(R.string.diary_edit)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(diary.date, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(
                        value = draftDiaryBody,
                        onValueChange = { draftDiaryBody = it },
                        label = { Text(stringResource(R.string.diary_edit_hint)) },
                        minLines = 7,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)
                    )
                    Text(
                        stringResource(R.string.diary_edit_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.editDiary(diary.id, draftDiaryBody)
                    editingDiary = null
                }) { Text(stringResource(R.string.diary_save)) }
            },
            dismissButton = {
                TextButton(onClick = { editingDiary = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    diaryHistory?.let { diary ->
        AlertDialog(
            onDismissRequest = { diaryHistory = null },
            title = { Text(stringResource(R.string.diary_history)) },
            text = {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (diaryRevisions.isEmpty()) {
                        item { Text(stringResource(R.string.diary_history_empty)) }
                    }
                    items(diaryRevisions, key = { it.id }) { revision ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    "${revisionKindLabel(revision.kind)} · ${formatTime(revision.createdAt)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    revision.body,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 5,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(vertical = 6.dp)
                                )
                                TextButton(onClick = { pendingRollback = diary to revision }) {
                                    Text(stringResource(R.string.diary_restore))
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { diaryHistory = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }

    pendingRollback?.let { (diary, revision) ->
        AlertDialog(
            onDismissRequest = { pendingRollback = null },
            title = { Text(stringResource(R.string.diary_restore)) },
            text = { Text(stringResource(R.string.diary_restore_confirm, revisionKindLabel(revision.kind))) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.rollbackDiary(diary.id, revision.id)
                    pendingRollback = null
                    diaryHistory = null
                }) { Text(stringResource(R.string.diary_restore)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRollback = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    editingHabit?.let { habit ->
        AlertDialog(
            onDismissRequest = { editingHabit = null },
            title = { Text(stringResource(R.string.habit_edit)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draftHabitStatement,
                        onValueChange = { draftHabitStatement = it },
                        label = { Text(stringResource(R.string.habit_statement_hint)) },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        stringResource(R.string.habit_edit_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.reviseHabit(habit.key, draftHabitStatement)
                    editingHabit = null
                }) { Text(stringResource(R.string.diary_save)) }
            },
            dismissButton = {
                TextButton(onClick = { editingHabit = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    retiringHabit?.let { habit ->
        AlertDialog(
            onDismissRequest = { retiringHabit = null },
            title = { Text(stringResource(R.string.habit_retire)) },
            text = { Text(stringResource(R.string.habit_retire_confirm, habit.statement)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.retireHabit(habit.key)
                    retiringHabit = null
                }) { Text(stringResource(R.string.habit_retire)) }
            },
            dismissButton = {
                TextButton(onClick = { retiringHabit = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    habitHistory?.let { habit ->
        AlertDialog(
            onDismissRequest = { habitHistory = null },
            title = { Text(stringResource(R.string.habit_history)) },
            text = {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 440.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item {
                        Text(
                            habit.statement,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    item { SectionTitle(stringResource(R.string.habit_statement_history)) }
                    if (habitStatementHistory.isEmpty()) {
                        item { Text(stringResource(R.string.habit_history_empty)) }
                    }
                    items(habitStatementHistory, key = { it.id }) { revision ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(revision.statement, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    "${revision.actor} · ${formatTime(revision.revisedAt)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                        }
                    }
                    item { SectionTitle(stringResource(R.string.habit_audit_history)) }
                    if (habitAudits.isEmpty()) {
                        item { Text(stringResource(R.string.habit_audit_empty)) }
                    }
                    items(habitAudits, key = { it.id }) { audit ->
                        HabitAuditRow(audit)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { habitHistory = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }

    deleting?.let { memory ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.workflow_delete)) },
            text = { Text(stringResource(R.string.memory_delete_confirm, memory.content)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(memory.id)
                    deleting = null
                }) { Text(stringResource(R.string.workflow_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    deletingDiary?.let { diary ->
        AlertDialog(
            onDismissRequest = { deletingDiary = null },
            title = { Text(stringResource(R.string.diary_delete)) },
            text = { Text(stringResource(R.string.diary_delete_confirm, diary.date)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteDiary(diary.id)
                    deletingDiary = null
                }) { Text(stringResource(R.string.workflow_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deletingDiary = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

/** 胶囊分段切换高度。 */
private val CAPSULE_TAB_HEIGHT = 36.dp

/**
 * 顶部切换栏：胶囊形状的分段控件。
 *
 * 选中项是一枚滑动的纸白胶囊，配灵记主色文字；容器用浅石色衬托，
 * 替代 Material 默认的整条下划线 TabRow，与首页三页切换胶囊保持同一套视觉语言。
 */
@Composable
private fun CapsuleTabRow(
    labels: List<Int>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
            .padding(4.dp)
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val tabWidth = maxWidth / labels.size
            val indicatorOffset by animateDpAsState(
                targetValue = tabWidth * selectedIndex,
                animationSpec = tween(durationMillis = 220),
                label = "memoryTabIndicator"
            )
            Box(
                modifier = Modifier
                    .offset(x = indicatorOffset)
                    .width(tabWidth)
                    .height(CAPSULE_TAB_HEIGHT)
                    .shadow(
                        elevation = 1.dp,
                        shape = RoundedCornerShape(percent = 50),
                        clip = false
                    )
                    .clip(RoundedCornerShape(percent = 50))
                    .background(MaterialTheme.colorScheme.surface)
            )
            Row(modifier = Modifier.fillMaxWidth()) {
                labels.forEachIndexed { index, labelRes ->
                    val selected = index == selectedIndex
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(CAPSULE_TAB_HEIGHT)
                            .clip(RoundedCornerShape(percent = 50))
                            .clickable { onSelect(index) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(labelRes),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 24.dp)
    )
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 10.dp)
    )
}

@Composable
private fun MemoryCard(
    memory: AgentMemoryEntity,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(memory.content, style = MaterialTheme.typography.bodyMedium)
                Text(
                    formatTime(memory.createdAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onEdit) {
                Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun DiaryCard(
    diary: DiaryEntity,
    onEdit: () -> Unit,
    onHistory: () -> Unit,
    onDelete: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = diary.date,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onHistory) {
                    Icon(Icons.Default.History, contentDescription = stringResource(R.string.diary_history), modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.diary_edit), modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.diary_delete), modifier = Modifier.size(18.dp))
                }
            }
            if (diary.summaryStale) {
                AssistChip(
                    onClick = {},
                    label = { Text(stringResource(R.string.diary_summary_stale)) },
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            if (diary.summary.isNotBlank()) {
                Text(
                    text = diary.summary,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            Text(
                text = diary.body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
    }
}

@Composable
private fun HabitCard(
    habit: HabitEntity,
    onEdit: () -> Unit,
    onRetire: (() -> Unit)?,
    onHistory: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            Text(habit.statement, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = habit.key,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 8.dp)
            ) {
                AssistChip(
                    onClick = {},
                    label = { Text(stringResource(R.string.habit_score, formatScore(habit.score))) }
                )
                AssistChip(
                    onClick = {},
                    label = { Text(stringResource(R.string.habit_support_days, habit.supportDays)) }
                )
                if (habit.needsRecheck) {
                    AssistChip(
                        onClick = {},
                        label = { Text(stringResource(R.string.habit_needs_recheck)) }
                    )
                }
            }
            val evidence = evidenceDates(habit.evidenceJson)
            if (evidence.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.habit_evidence, evidence.joinToString("、")),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                TextButton(onClick = onHistory) {
                    Text(stringResource(R.string.habit_history))
                }
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.habit_edit), modifier = Modifier.size(18.dp))
                }
                if (onRetire != null) {
                    IconButton(onClick = onRetire) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.habit_retire), modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileClueCard(
    clue: ProfileClueEntity,
    onConfirm: () -> Unit,
    onIgnore: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            Text(clue.content, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = stringResource(R.string.clue_evidence, evidenceDates(clue.evidenceJson).joinToString("、")),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp)
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onIgnore) {
                    Text(stringResource(R.string.clue_ignore))
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onConfirm) {
                    Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(stringResource(R.string.clue_confirm), modifier = Modifier.padding(start = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun HabitAuditRow(audit: HabitAuditEntity) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                "${audit.action} · ${audit.actor} · ${formatTime(audit.createdAt)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Text(audit.detail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            val scoreBefore = audit.beforeScore?.let(::formatScore)
            val scoreAfter = audit.afterScore?.let(::formatScore)
            if (scoreBefore != null || scoreAfter != null) {
                Text(
                    "${scoreBefore ?: "—"} → ${scoreAfter ?: "—"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun revisionKindLabel(kind: String): String = when (kind) {
    "before_edit" -> stringResource(R.string.diary_before_edit)
    "before_rollback" -> stringResource(R.string.diary_before_rollback)
    else -> kind
}

private fun formatTime(timestamp: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timestamp))

private fun formatScore(score: Double): String = String.format(Locale.getDefault(), "%.2f", score)

private fun evidenceDates(json: String): List<String> =
    Regex("\"([^\"]+)\"").findAll(json)
        .map { it.groupValues[1] }
        .filter { DATE_PATTERN.matches(it) }
        .distinct()
        .toList()
