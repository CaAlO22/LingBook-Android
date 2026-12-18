package com.lingji.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material.icons.filled.StickyNote2
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.lingji.app.R
import com.lingji.app.data.reminder.TodoReminderScheduler
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.model.TodoItem
import com.lingji.app.domain.model.TodoRepeat
import com.lingji.app.domain.model.TodoRepeatType
import com.lingji.app.domain.model.currentPeriodStart
import com.lingji.app.domain.model.isTempTodoSubject
import com.lingji.app.domain.model.nextReminderAt
import com.lingji.app.ui.components.DeleteConfirmDialog
import com.lingji.app.ui.components.ReminderPermissionHint
import com.lingji.app.ui.components.TodoReminderDialog
import com.lingji.app.ui.components.exactAlarmSettingsIntent
import com.lingji.app.ui.components.notificationSettingsIntent
import com.lingji.app.ui.components.rememberEnsureNotificationPermission
import com.lingji.app.ui.components.rememberReminderPermissions
import com.lingji.app.ui.components.reminderShortText
import com.lingji.app.data.db.entities.HomeFragmentEntity
import com.lingji.app.util.TimeFormat
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 聚合页待办条目：未完成待办及其所属待办列表。 */
data class AggregationTodo(
    val subjectId: String,
    val subjectTitle: String,
    val item: TodoItem,
    /** 提醒排序键：最近一次提醒时间；未设置提醒为 null（排在最后）。 */
    val reminderSortAt: Long? = null
)

/** 信息岛：按列表重复规则推导条目下一次提醒时间；未设提醒返回 null。 */
private fun reminderSortAt(item: TodoItem, repeat: TodoRepeat, now: Long): Long? {
    if (!item.reminderEnabled) return null
    return if (repeat.type == TodoRepeatType.ONCE) {
        item.reminderAt.takeIf { it > 0 }
    } else {
        repeat.nextReminderAt(item.reminderMinutes, now)
    }
}

/** 一个待办列表里「本周期仍未完成」的条目，含按重复规则推导的提醒排序键。 */
private fun undoneTodosOf(subject: Subject, now: Long): List<AggregationTodo> {
    val periodStart = subject.todoRepeat.currentPeriodStart(now)
    val resetPending = periodStart != null && subject.todoLastResetAt < periodStart
    return subject.todoItems
        .filter { !it.isDone || resetPending }
        .map {
            AggregationTodo(
                subjectId = subject.id,
                subjectTitle = subject.title,
                item = it,
                reminderSortAt = reminderSortAt(it, subject.todoRepeat, now)
            )
        }
}

/** 聚合条目统一排序：有提醒的在前且按提醒时间由近到远，未设提醒按录入时间垫底。 */
private val aggregationOrder: Comparator<AggregationTodo> = compareBy<AggregationTodo> { it.reminderSortAt == null }
    .thenBy { it.reminderSortAt ?: 0L }
    .thenBy { it.item.createdAt }

/**
 * 汇总所有待办列表中的未完成待办，按提醒时间升序（越近越前）；
 * 未设置提醒的条目排在最后；提醒时间相同时按录入时间升序。
 * 重复周期已到期但尚未重置勾选的列表，其条目按新周期视为未完成，
 * 与进入待办列表时的自动重置行为保持一致。
 *
 * 聚合页临时代办的载体笔记不在本分区展示，由 [buildTempTodos] 单独成区。
 */
internal fun buildAggregationTodos(
    subjects: List<Subject>,
    now: Long = System.currentTimeMillis()
): List<AggregationTodo> = subjects
    .filter { it.type == SubjectType.TODO && !it.isTempTodoSubject() }
    .flatMap { undoneTodosOf(it, now) }
    .sortedWith(aggregationOrder)

/**
 * 已勾选的临时代办什么时候该从分区里消失：只在「完成当天」留着，跨过本地 0 点就隐藏。
 *
 * 隐藏是纯展示层的判断——条目仍在载体笔记里，不删除、不同步、不动数据库语义，
 * dream 照样读得到它和它的完成时刻。留着当天是为了用户能反悔、能看清刚勾掉了什么。
 *
 * 升级前勾掉的老条目没有 completedAt（迁移时留 0），退回用 updatedAt 判断：
 * 那批条目「最后一次被改动」基本就是勾选的时刻，否则它们永远藏不起来，分区只增不减。
 * 两个时刻都缺（0）时按隐藏处理，不让一条读不出时间的脏数据常驻。
 */
internal fun tempTodoVisible(item: TodoItem, now: Long = System.currentTimeMillis()): Boolean {
    if (!item.isDone) return true
    val doneAt = if (item.completedAt > 0L) item.completedAt else item.updatedAt
    return doneAt > 0L && TimeFormat.sameLocalDay(doneAt, now)
}

/**
 * 聚合页「临时代办」条目：临时代办载体笔记里当前该展示的待办项。
 *
 * 与待办分区不同，这里当天保留已完成的条目（沉在分区末尾、带删除线）——载体笔记不出现在笔记列表，
 * 勾完就再也看不到的话用户既没法反悔、也没法清理，条目会悄悄堆积；跨天之后再由 [tempTodoVisible] 收起。
 */
internal fun buildTempTodos(
    subjects: List<Subject>,
    now: Long = System.currentTimeMillis()
): List<AggregationTodo> = subjects
    .filter { it.type == SubjectType.TODO && it.isTempTodoSubject() }
    .flatMap { subject ->
        subject.todoItems.filter { tempTodoVisible(it, now) }.map {
            AggregationTodo(
                subjectId = subject.id,
                subjectTitle = subject.title,
                item = it,
                reminderSortAt = reminderSortAt(it, subject.todoRepeat, now)
            )
        }
    }
    .sortedWith(compareBy<AggregationTodo> { it.item.isDone }.then(aggregationOrder))

/** 临时代办载体笔记的重复规则；笔记尚未创建时按一次性处理（提醒选日期 + 时刻）。 */
internal fun tempTodoRepeat(subjects: List<Subject>): TodoRepeat =
    subjects.firstOrNull { it.isTempTodoSubject() }?.todoRepeat ?: TodoRepeat()

/**
 * 分区标题行那个图标要打开的笔记：临时代办载体笔记的 id（`temp-todos`）。
 *
 * 载体笔记是一篇普通 TODO 笔记，只是被笔记列表过滤掉了，所以入口沿用既有的「按 id 打开笔记」
 * 回调（`subject/{id}` 路由），不新建页面栈。
 * 笔记是首次记临时代办时才惰性创建的：还没建就直接返回 null，让图标不出现——
 * 那条路由找不到笔记会渲染一个没有返回键的空白页。
 */
internal fun tempTodoNoteTarget(subjects: List<Subject>): String? =
    subjects.firstOrNull { it.type == SubjectType.TODO && it.isTempTodoSubject() }?.id

/** 未收录碎片按写入时间最新在前；无时间戳的历史碎片视为最早。 */
internal fun sortFragmentsNewestFirst(fragments: List<HomeFragmentEntity>): List<HomeFragmentEntity> =
    fragments.sortedByDescending { it.timestamp ?: 0L }

/**
 * 信息岛：聚合页是否需要提醒权限引导——本页展示了带提醒的待办，却没有通知/精确闹钟授权时，
 * 提醒会弹不出来或延迟，此时在页顶提示（与待办列表页同一套横幅与文案）。
 */
internal fun aggregationHasReminder(
    subjects: List<Subject>,
    todos: List<AggregationTodo>,
    tempTodos: List<AggregationTodo>
): Boolean {
    if ((todos + tempTodos).any { it.item.reminderEnabled }) return true
    // 整表提醒设在笔记上，条目自身不一定带标记，按来源笔记补判
    val shownSubjectIds = todos.map { it.subjectId }.toSet()
    return subjects.any {
        it.type == SubjectType.TODO && !it.isTempTodoSubject() &&
            it.todoReminderEnabled && it.id in shownSubjectIds
    }
}

/**
 * 信息岛：提醒通知落到聚合页某分区/条目时，它在 LazyColumn 里的下标。
 *
 * 分区顺序固定为「权限提示条（0~2 条）→ 临时代办标题 →（录入框）→ 临时代办条目 →
 * 未完成待办标题 → 未完成待办条目 → 碎片」，空态提示只在三个分区都空时出现，
 * 那种情况下无需定位，直接回页首。找不到目标条目时落到该分区标题，不闪跳。
 */
internal fun aggregationFocusIndex(
    section: String,
    itemId: String?,
    tempIds: List<String>,
    todoIds: List<String>,
    leadingItems: Int = 0,
    inputOpen: Boolean = false
): Int {
    val tempHeader = leadingItems
    val tempOffset = leadingItems + 1 + (if (inputOpen) 1 else 0)
    if (section == TodoReminderScheduler.SECTION_TEMP) {
        val at = itemId?.let { tempIds.indexOf(it) } ?: -1
        return if (at >= 0) tempOffset + at else tempHeader
    }
    if (todoIds.isEmpty()) return tempHeader
    val todoHeader = tempOffset + tempIds.size
    val at = itemId?.let { todoIds.indexOf(it) } ?: -1
    return if (at >= 0) todoHeader + 1 + at else todoHeader
}

/**
 * 首页聚合页：临时代办、未完成待办与未收录碎片三个分区。
 *
 * - 临时代办：条目就在这篇隐藏待办笔记里，添加 / 修改 / 设提醒 / 删除 / 勾选全部在页内完成，
 *   不跳笔记编辑页；分区常驻，页面原本全空时也能直接记一条。勾掉的条目当天留在末尾（便于反悔），
 *   跨过本地 0 点自动隐藏——只是不展示，库里还在，dream 仍读得到。标题行「＋」左边的笔记图标
 *   用来打开这篇隐藏的载体笔记（笔记列表里看不到它，条目多时从那里整体查看与清理）。
 * - 未完成待办：点卡片跳所属待办列表，勾选直接标记完成。
 * - 未收录碎片：点卡片打开底部碎片输入面板。
 */
@Composable
fun HomeAggregationPage(
    subjects: List<Subject>,
    fragments: List<HomeFragmentEntity>,
    /**
     * 按 id 打开某篇笔记的编辑页（聚合页沿用宿主 `SubjectGalleryScreen.onSubjectClick`）。
     * 待办卡片用一次；临时代办标题行的笔记图标也用同一个入口打开载体笔记，不另起页面栈。
     */
    onTodoClick: (String) -> Unit,
    onTodoComplete: (subjectId: String, itemId: String) -> Unit,
    onFragmentClick: () -> Unit,
    onTempTodoAdd: (content: String, reminderEnabled: Boolean, reminderMinutes: Int, reminderAt: Long) -> Unit,
    onTempTodoToggle: (itemId: String, done: Boolean) -> Unit,
    onTempTodoUpdate: (itemId: String, content: String, reminderEnabled: Boolean, reminderMinutes: Int, reminderAt: Long) -> Unit,
    onTempTodoDelete: (itemId: String) -> Unit,
    /** 信息岛：点提醒通知进聚合页时的定位请求，递增计数器；0 表示没有待定位。 */
    focusRequest: Int = 0,
    focusSection: String = TodoReminderScheduler.SECTION_TEMP,
    focusItemId: String? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val todos = remember(subjects) { buildAggregationTodos(subjects) }
    /**
     * 本地日扳机：跨 0 点后把已勾选的临时代办收起，不能等用户重进页面。
     *
     * 只睡到下一个本地 0 点，醒来换一次时间戳让 tempTodos 重算；离开页面时协程随组合一起取消。
     * 未完成待办分区不挂这个 key，日常排序与滚动位置不会因为翻页重算被打断。
     */
    var dayStamp by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(TimeFormat.millisUntilNextLocalDay(System.currentTimeMillis()))
            dayStamp = System.currentTimeMillis()
        }
    }
    val tempTodos = remember(subjects, dayStamp) { buildTempTodos(subjects) }
    val tempRepeat = remember(subjects) { tempTodoRepeat(subjects) }
    // 载体笔记存在时才有「打开笔记」入口（见 tempTodoNoteTarget）
    val tempNoteId = remember(subjects) { tempTodoNoteTarget(subjects) }
    val sortedFragments = remember(fragments) { sortFragmentsNewestFirst(fragments) }
    val dateFormat = remember { SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()) }
    val ensureNotificationPermission = rememberEnsureNotificationPermission()
    // 页内录入状态：新增输入框展开与否、编辑弹窗、提醒弹窗、删除二次确认。
    var addingTempTodo by rememberSaveable { mutableStateOf(false) }
    var editingTempTodoId by remember { mutableStateOf<String?>(null) }
    var reminderTempTodoId by remember { mutableStateOf<String?>(null) }
    var pendingDeleteTempTodoId by remember { mutableStateOf<String?>(null) }
    // 弹窗持有的是 id，条目可能在弹窗打开期间被完成 / 删除（含 Agent 侧改动），取不到就自动收起。
    val editingTempTodo = remember(tempTodos, editingTempTodoId) {
        tempTodos.firstOrNull { it.item.id == editingTempTodoId }?.item
    }
    val reminderTempTodo = remember(tempTodos, reminderTempTodoId) {
        tempTodos.firstOrNull { it.item.id == reminderTempTodoId }?.item
    }
    val pendingDeleteTempTodo = remember(tempTodos, pendingDeleteTempTodoId) {
        tempTodos.firstOrNull { it.item.id == pendingDeleteTempTodoId }?.item
    }
    val everythingEmpty = todos.isEmpty() && sortedFragments.isEmpty() && tempTodos.isEmpty()
    // 分区标题只数未完成的条目，已完成的沉在分区末尾不计入，避免"（3）"却只看到两条待办。
    val tempPendingCount = remember(tempTodos) { tempTodos.count { !it.item.isDone } }

    // 信息岛：提醒依赖通知权限与精确闹钟，缺失时在页顶引导开启；ON_RESUME 重新取值，授权回来自动收起。
    val listState = rememberLazyListState()
    val permissions = rememberReminderPermissions()
    val hasReminder = aggregationHasReminder(subjects, todos, tempTodos)
    val showNotificationHint = hasReminder && !permissions.notifications
    val showExactAlarmHint = hasReminder && !permissions.exactAlarm

    // 信息岛：点提醒通知进来时滚到对应分区/条目，与待办列表页打开笔记的效果对齐。
    // 冷启动时笔记可能还没读出来，此时先不记账；条目数变化会重新触发，真正滚过才记为已处理。
    var handledFocusRequest by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(focusRequest, todos.size, tempTodos.size) {
        if (focusRequest <= 0 || focusRequest == handledFocusRequest) return@LaunchedEffect
        if (subjects.isEmpty()) return@LaunchedEffect
        val index = aggregationFocusIndex(
            section = focusSection,
            itemId = focusItemId,
            tempIds = tempTodos.map { it.item.id },
            todoIds = todos.map { it.item.id },
            leadingItems = (if (showNotificationHint) 1 else 0) + (if (showExactAlarmHint) 1 else 0),
            inputOpen = addingTempTodo
        )
        listState.animateScrollToItem(index)
        handledFocusRequest = focusRequest
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        // 三页重构后聚合页不再有悬浮碎片胶囊，底部无需预留其高度。
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // ── 提醒权限引导：文案与入口沿用待办列表页 ──
        if (showNotificationHint) {
            item(key = "__permission_notification__") {
                ReminderPermissionHint(
                    text = stringResource(R.string.todo_reminder_permission_notification),
                    onOpen = { runCatching { context.startActivity(notificationSettingsIntent(context)) } }
                )
            }
        }
        if (showExactAlarmHint) {
            item(key = "__permission_exact_alarm__") {
                ReminderPermissionHint(
                    text = stringResource(R.string.todo_reminder_permission_exact),
                    onOpen = { runCatching { context.startActivity(exactAlarmSettingsIntent(context)) } }
                )
            }
        }
        // ── 临时代办：常驻，条目直接在页内录入与管理 ──
        item(key = "__temp_todo_header__") {
            AggregationSectionHeader(
                text = if (tempPendingCount == 0) {
                    stringResource(R.string.aggregation_temp_todo_section_empty)
                } else {
                    stringResource(R.string.aggregation_temp_todo_section, tempPendingCount)
                },
                trailing = {
                    // 打开载体笔记：48dp 触摸框（无障碍下限），图标尺寸与着色跟「+」保持一致，「+」本身不动。
                    tempNoteId?.let { noteId ->
                        IconButton(
                            onClick = { onTodoClick(noteId) },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.MenuBook,
                                contentDescription = stringResource(R.string.aggregation_temp_todo_open_note),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    IconButton(
                        onClick = { addingTempTodo = !addingTempTodo },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = if (addingTempTodo) Icons.Default.Close else Icons.Default.Add,
                            contentDescription = if (addingTempTodo) {
                                stringResource(R.string.aggregation_temp_todo_collapse)
                            } else {
                                stringResource(R.string.aggregation_temp_todo_add)
                            },
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            )
        }
        if (addingTempTodo) {
            item(key = "__temp_todo_input__") {
                // 复用待办列表页的输入条：单行正文 + 该条提醒 + 发送，交互完全一致。
                TodoInputBar(
                    hint = stringResource(R.string.aggregation_temp_todo_hint),
                    repeat = tempRepeat,
                    onEnsureNotificationPermission = ensureNotificationPermission,
                    onSend = { content, enabled, minutes, at ->
                        onTempTodoAdd(content, enabled, minutes, at)
                    }
                )
            }
        }
        items(tempTodos, key = { "temp_${it.item.id}" }) { todo ->
            AggregationCard(
                icon = {
                    Checkbox(
                        // 临时代办允许在页内来回勾选：载体笔记不进笔记列表，
                        // 勾完仍留在本页分区底部（下面 done 样式），不至于勾一下就"消失"。
                        checked = todo.item.isDone,
                        onCheckedChange = { checked -> onTempTodoToggle(todo.item.id, checked) }
                    )
                },
                content = todo.item.content,
                done = todo.item.isDone,
                source = if (todo.item.reminderEnabled) {
                    reminderShortText(tempRepeat, todo.item.reminderMinutes, todo.item.reminderAt)
                } else {
                    null
                },
                time = dateFormat.format(Date(todo.item.createdAt)),
                onClick = { editingTempTodoId = todo.item.id },
                trailing = {
                    IconButton(
                        onClick = { reminderTempTodoId = todo.item.id },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = if (todo.item.reminderEnabled) {
                                Icons.Default.Notifications
                            } else {
                                Icons.Default.NotificationsNone
                            },
                            contentDescription = stringResource(R.string.todo_reminder_title_item),
                            tint = if (todo.item.reminderEnabled) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                            },
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    IconButton(
                        onClick = { pendingDeleteTempTodoId = todo.item.id },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.cd_delete),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            )
        }
        if (everythingEmpty) {
            item(key = "__empty_hint__") {
                AggregationEmptyHint()
            }
        }
        if (todos.isNotEmpty()) {
            item(key = "__todo_header__") {
                AggregationSectionHeader(stringResource(R.string.aggregation_todo_section, todos.size))
            }
            items(todos, key = { "todo_${it.item.id}" }) { todo ->
                AggregationCard(
                    icon = {
                        // 信息岛：聚合页可直接勾选完成待办；完成后条目随即从未完成分区移除。
                        Checkbox(
                            checked = false,
                            onCheckedChange = { checked ->
                                if (checked) onTodoComplete(todo.subjectId, todo.item.id)
                            }
                        )
                    },
                    content = todo.item.content,
                    source = todo.subjectTitle,
                    time = dateFormat.format(Date(todo.item.createdAt)),
                    onClick = { onTodoClick(todo.subjectId) }
                )
            }
        }
        if (sortedFragments.isNotEmpty()) {
            item(key = "__fragment_header__") {
                AggregationSectionHeader(
                    stringResource(R.string.aggregation_fragment_section, sortedFragments.size)
                )
            }
            items(sortedFragments.size, key = { "frag_${sortedFragments[it].id}" }) { index ->
                val fragment = sortedFragments[index]
                AggregationCard(
                    icon = {
                        Icon(
                            imageVector = Icons.Default.StickyNote2,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    content = fragment.content,
                    source = stringResource(R.string.fragments),
                    time = fragment.timestamp?.let { dateFormat.format(Date(it)) },
                    onClick = onFragmentClick
                )
            }
        }
    }

    // 页内编辑：正文 + 提醒一起改，复用待办列表页的编辑弹窗。
    editingTempTodo?.let { item ->
        TodoEditDialog(
            item = item,
            repeat = tempRepeat,
            onEnsureNotificationPermission = ensureNotificationPermission,
            onDismiss = { editingTempTodoId = null },
            onConfirm = { content, enabled, minutes, at ->
                onTempTodoUpdate(item.id, content, enabled, minutes, at)
                editingTempTodoId = null
            }
        )
    }

    // 页内单设提醒：只改提醒，正文原样带回，走的仍是待办项更新与既有调度。
    reminderTempTodo?.let { item ->
        TodoReminderDialog(
            title = stringResource(R.string.todo_reminder_title_item),
            repeat = tempRepeat,
            initialEnabled = item.reminderEnabled,
            initialMinutes = item.reminderMinutes,
            initialAt = item.reminderAt,
            hint = stringResource(R.string.todo_reminder_once_hint) + " " +
                stringResource(R.string.todo_reminder_item_hint),
            onDismiss = { reminderTempTodoId = null },
            onConfirm = { enabled, minutes, at ->
                onTempTodoUpdate(item.id, item.content, enabled, minutes, at)
                reminderTempTodoId = null
            }
        )
    }

    // 删除需二次确认，避免误触丢失条目。
    pendingDeleteTempTodo?.let { item ->
        DeleteConfirmDialog(
            title = stringResource(R.string.delete),
            text = stringResource(R.string.aggregation_temp_todo_delete_confirm),
            onConfirm = {
                onTempTodoDelete(item.id)
                pendingDeleteTempTodoId = null
            },
            onDismiss = { pendingDeleteTempTodoId = null }
        )
    }
}

@Composable
private fun AggregationSectionHeader(
    text: String,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f)
        )
        trailing?.invoke()
    }
}

/** 三分区都为空时的引导文案（临时代办输入框常驻，这里只说明其它两类内容从哪来）。 */
@Composable
private fun AggregationEmptyHint() {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Icon(
            imageVector = Icons.Default.Inbox,
            contentDescription = null,
            modifier = Modifier.size(72.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.22f)
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.aggregation_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.aggregation_empty_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        )
    }
}

@Composable
private fun AggregationCard(
    icon: @Composable () -> Unit,
    content: String,
    source: String?,
    time: String?,
    onClick: () -> Unit,
    done: Boolean = false,
    trailing: (@Composable () -> Unit)? = null
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Column(modifier = Modifier.padding(top = 2.dp, end = 10.dp)) { icon() }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = content,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        // 已完成的临时代办留在本页底部，用删除线与降透明度区分。
                        textDecoration = if (done) TextDecoration.LineThrough else null
                    ),
                    color = MaterialTheme.colorScheme.onSurface.copy(
                        alpha = if (done) 0.45f else 1f
                    )
                )
                if (source != null || time != null) {
                    Row(
                        modifier = Modifier.padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (source != null) {
                            Text(
                                text = source,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        if (time != null) {
                            Text(
                                text = time,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                        }
                    }
                }
            }
            if (trailing != null) {
                Column(
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) { trailing() }
            }
        }
    }
}
