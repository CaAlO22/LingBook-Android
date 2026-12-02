package com.lingji.desktop.data.repository

import com.lingji.core.model.Folder
import com.lingji.core.model.Fragment
import com.lingji.core.model.NotebookPage
import com.lingji.core.model.Subject
import com.lingji.core.model.SubjectType
import com.lingji.core.model.TodoItem
import com.lingji.core.model.TodoRepeat
import com.lingji.core.model.TodoRepeatType
import com.lingji.core.model.generateId
import com.lingji.desktop.data.db.LingjiDesktopDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.ResultSet

data class LibrarySnapshot(
    val folders: List<Folder> = emptyList(),
    val subjects: List<Subject> = emptyList(),
)

data class DbStats(
    val folders: Int,
    val subjects: Int,
    val pages: Int,
    val fragments: Int,
    val todos: Int,
)

/**
 * 本地库仓库：读取整库快照 + 增量写回（对齐 Android 表结构）。
 * 所有方法在 IO 线程执行，UI 通过 StateFlow/状态拷贝刷新。
 */
class LibraryRepository(private val db: LingjiDesktopDb) {

    suspend fun load(): LibrarySnapshot = withContext(Dispatchers.IO) {
        db.read { c -> readSnapshot(c) }
    }

    suspend fun createFolder(name: String, parentId: String? = null): Folder =
        withContext(Dispatchers.IO) {
            val folder = Folder(
                id = generateId(),
                name = name,
                orderIndex = nextFolderOrder(parentId),
                parentId = parentId,
            )
            db.write { c -> upsertFolder(c, folder) }
            folder
        }

    suspend fun deleteFolder(id: String) = withContext(Dispatchers.IO) {
        db.write { c ->
            val now = System.currentTimeMillis()
            recordTombstone(c, "folders", id, now)
            c.prepareStatement("SELECT parentId FROM folders WHERE id = ?").use { ps ->
                ps.setString(1, id)
                ps.executeQuery().use { rs ->
                    val parent = if (rs.next()) rs.getString("parentId") else null
                    c.prepareStatement("UPDATE subjects SET folderId = ? WHERE folderId = ?").use {
                        it.setString(1, parent)
                        it.setString(2, id)
                        it.executeUpdate()
                    }
                    c.prepareStatement("UPDATE folders SET parentId = ? WHERE parentId = ?").use {
                        it.setString(1, parent)
                        it.setString(2, id)
                        it.executeUpdate()
                    }
                }
            }
            c.prepareStatement("DELETE FROM folders WHERE id = ?").use {
                it.setString(1, id)
                it.executeUpdate()
            }
        }
    }

    suspend fun createNote(type: SubjectType, folderId: String?, title: String): Subject =
        withContext(Dispatchers.IO) {
            val subject = Subject.create(title, type).copy(
                id = generateId(),
                folderId = folderId,
                orderIndex = nextSubjectOrder(folderId),
                createdAt = System.currentTimeMillis(),
            )
            val withPages = if (type == SubjectType.NOTEBOOK) {
                val page = NotebookPage(title = "第一页", content = "")
                subject.copy(pages = listOf(page))
            } else subject
            db.write { c ->
                upsertSubject(c, withPages)
                withPages.pages.orEmpty().forEachIndexed { index, page ->
                    upsertPage(c, subject.id, page, index)
                }
            }
            withPages
        }

    suspend fun deleteNote(id: String) = withContext(Dispatchers.IO) {
        db.write { c ->
            val now = System.currentTimeMillis()
            // 子表先写墓碑再级联删除，云端其它设备才能收到删除
            for (table in listOf("fragments", "notebook_pages", "todo_items")) {
                c.prepareStatement("SELECT id FROM $table WHERE subjectId = ?").use { ps ->
                    ps.setString(1, id)
                    ps.executeQuery().use { rs ->
                        while (rs.next()) recordTombstone(c, table, rs.getString(1), now)
                    }
                }
            }
            recordTombstone(c, "subjects", id, now)
            for (table in listOf("fragments", "notebook_pages", "todo_items")) {
                c.prepareStatement("DELETE FROM $table WHERE subjectId = ?").use {
                    it.setString(1, id)
                    it.executeUpdate()
                }
            }
            c.prepareStatement("DELETE FROM subjects WHERE id = ?").use {
                it.setString(1, id)
                it.executeUpdate()
            }
        }
    }

    suspend fun updateSubject(subject: Subject) = withContext(Dispatchers.IO) {
        db.write { c -> upsertSubject(c, subject) }
    }

    suspend fun updateFolder(folder: Folder) = withContext(Dispatchers.IO) {
        db.write { c -> upsertFolder(c, folder) }
    }

    suspend fun savePage(subjectId: String, page: NotebookPage) = withContext(Dispatchers.IO) {
        db.write { c ->
            upsertPage(c, subjectId, page, order = null)
            touchSubject(c, subjectId)
        }
    }

    suspend fun addPage(subjectId: String, title: String = "新页面"): NotebookPage =
        withContext(Dispatchers.IO) {
            val page = NotebookPage(
                title = title,
                content = "",
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
            )
            db.write { c ->
                val order = c.prepareStatement(
                    "SELECT COALESCE(MAX(orderIndex), -1) + 1 FROM notebook_pages WHERE subjectId = ?"
                ).use {
                    it.setString(1, subjectId)
                    it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
                upsertPage(c, subjectId, page, order)
                touchSubject(c, subjectId)
            }
            page
        }

    suspend fun deletePage(subjectId: String, pageId: String) = withContext(Dispatchers.IO) {
        db.write { c ->
            recordTombstone(c, "notebook_pages", pageId, System.currentTimeMillis())
            c.prepareStatement("DELETE FROM notebook_pages WHERE id = ?").use {
                it.setString(1, pageId)
                it.executeUpdate()
            }
            touchSubject(c, subjectId)
        }
    }

    suspend fun upsertTodo(subjectId: String, item: TodoItem) = withContext(Dispatchers.IO) {
        db.write { c ->
            upsertTodoItem(c, subjectId, item)
            touchSubject(c, subjectId)
        }
    }

    suspend fun deleteTodo(subjectId: String, itemId: String) = withContext(Dispatchers.IO) {
        db.write { c ->
            recordTombstone(c, "todo_items", itemId, System.currentTimeMillis())
            c.prepareStatement("DELETE FROM todo_items WHERE id = ?").use {
                it.setString(1, itemId)
                it.executeUpdate()
            }
            touchSubject(c, subjectId)
        }
    }

    suspend fun importSnapshot(snapshot: LibrarySnapshot) = withContext(Dispatchers.IO) {
        db.write { c ->
            snapshot.folders.forEach { upsertFolder(c, it) }
            snapshot.subjects.forEach { subject ->
                upsertSubject(c, subject)
                subject.pages.orEmpty().forEachIndexed { index, page ->
                    upsertPage(c, subject.id, page, index)
                }
                subject.fragments.forEach { upsertFragment(c, subject.id, it, unmerged = false) }
                subject.unmergedFragments.forEach { upsertFragment(c, subject.id, it, unmerged = true) }
                subject.todoItems.forEach { upsertTodoItem(c, subject.id, it) }
            }
        }
    }

    suspend fun stats(): DbStats = withContext(Dispatchers.IO) {
        db.read { c ->
            fun count(table: String): Int = c.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
            DbStats(count("folders"), count("subjects"), count("notebook_pages"), count("fragments"), count("todo_items"))
        }
    }

    // ───────────────────────── 读取 ─────────────────────────

    private fun readSnapshot(c: Connection): LibrarySnapshot {
        val folders = c.createStatement().use { st ->
            st.executeQuery("SELECT id, name, orderIndex, createdAt, parentId FROM folders ORDER BY orderIndex, createdAt")
                .use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                Folder(
                                    id = rs.getString("id"),
                                    name = rs.getString("name"),
                                    orderIndex = rs.getInt("orderIndex"),
                                    createdAt = rs.getLong("createdAt"),
                                    parentId = rs.getString("parentId"),
                                )
                            )
                        }
                    }
                }
        }
        val subjects = c.createStatement().use { st ->
            st.executeQuery(
                """
                SELECT id, title, type, aggregatedNote, prevAggregatedNote, studyPlan, createdAt,
                       orderIndex, lastOpenedPageId, folderId, todoRepeatType, todoRepeatDays,
                       todoIntervalDays, todoRepeatAnchorAt, todoLastResetAt, todoReminderEnabled,
                       todoReminderMinutes, todoReminderAt, todoAutoSortDone
                FROM subjects ORDER BY orderIndex, createdAt
                """.trimIndent()
            ).use { rs ->
                buildList {
                    while (rs.next()) add(readSubject(rs))
                }
            }
        }.map { subject ->
            when (subject.type) {
                SubjectType.NOTEBOOK -> subject.copy(pages = readPages(c, subject.id))
                SubjectType.FRAGMENT -> {
                    val (merged, unmerged) = readFragments(c, subject.id)
                    subject.copy(fragments = merged, unmergedFragments = unmerged)
                }
                SubjectType.TODO -> subject.copy(todoItems = readTodos(c, subject.id))
            }
        }
        return LibrarySnapshot(folders, subjects)
    }

    private fun readSubject(rs: ResultSet): Subject {
        val days = rs.getString("todoRepeatDays").orEmpty()
            .split(',', ' ')
            .mapNotNull { it.trim().toIntOrNull() }
            .toSet()
        return Subject(
            id = rs.getString("id"),
            title = rs.getString("title"),
            type = runCatching { SubjectType.valueOf(rs.getString("type")) }.getOrDefault(SubjectType.NOTEBOOK),
            aggregatedNote = rs.getString("aggregatedNote").orEmpty(),
            prevAggregatedNote = rs.getString("prevAggregatedNote"),
            studyPlan = rs.getString("studyPlan").orEmpty(),
            createdAt = rs.getLong("createdAt"),
            orderIndex = rs.getInt("orderIndex"),
            pages = null,
            pageIndex = null,
            pageIndexEntries = null,
            lastOpenedPageId = rs.getString("lastOpenedPageId"),
            folderId = rs.getString("folderId"),
            todoItems = emptyList(),
            todoRepeat = TodoRepeat(
                type = runCatching { TodoRepeatType.valueOf(rs.getString("todoRepeatType")) }
                    .getOrDefault(TodoRepeatType.ONCE),
                weekDays = days,
                intervalDays = rs.getInt("todoIntervalDays"),
                anchorAt = rs.getLong("todoRepeatAnchorAt"),
            ),
            todoLastResetAt = rs.getLong("todoLastResetAt"),
            todoReminderEnabled = rs.getInt("todoReminderEnabled") != 0,
            todoReminderMinutes = rs.getInt("todoReminderMinutes"),
            todoReminderAt = rs.getLong("todoReminderAt"),
            todoAutoSortDone = rs.getInt("todoAutoSortDone") != 0,
        )
    }

    private fun readPages(c: Connection, subjectId: String): List<NotebookPage> =
        c.prepareStatement(
            "SELECT id, title, content, createdAt, updatedAt, indexedAt FROM notebook_pages WHERE subjectId = ? ORDER BY orderIndex, createdAt"
        ).use { ps ->
            ps.setString(1, subjectId)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            NotebookPage(
                                id = rs.getString("id"),
                                title = rs.getString("title").orEmpty(),
                                content = rs.getString("content").orEmpty(),
                                createdAt = rs.getLong("createdAt"),
                                updatedAt = rs.getLong("updatedAt"),
                                indexedAt = rs.getLong("indexedAt"),
                            )
                        )
                    }
                }
            }
        }

    private fun readFragments(c: Connection, subjectId: String): Pair<List<Fragment>, List<Fragment>> {
        val merged = mutableListOf<Fragment>()
        val unmerged = mutableListOf<Fragment>()
        c.prepareStatement(
            "SELECT id, content, timestamp, isUnmerged FROM fragments WHERE subjectId = ? ORDER BY timestamp"
        ).use { ps ->
            ps.setString(1, subjectId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val fragment = Fragment(
                        id = rs.getString("id"),
                        content = rs.getString("content").orEmpty(),
                        timestamp = rs.getLong("timestamp"),
                        isMerged = rs.getInt("isUnmerged") == 0,
                    )
                    if (rs.getInt("isUnmerged") == 0) merged += fragment else unmerged += fragment
                }
            }
        }
        return merged to unmerged
    }

    private fun readTodos(c: Connection, subjectId: String): List<TodoItem> =
        c.prepareStatement(
            "SELECT id, content, isDone, sortOrder, createdAt, reminderEnabled, reminderMinutes, reminderAt " +
                "FROM todo_items WHERE subjectId = ? ORDER BY sortOrder, createdAt"
        ).use { ps ->
            ps.setString(1, subjectId)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            TodoItem(
                                id = rs.getString("id"),
                                content = rs.getString("content").orEmpty(),
                                isDone = rs.getInt("isDone") != 0,
                                sortOrder = rs.getInt("sortOrder"),
                                createdAt = rs.getLong("createdAt"),
                                reminderEnabled = rs.getInt("reminderEnabled") != 0,
                                reminderMinutes = rs.getInt("reminderMinutes"),
                                reminderAt = rs.getLong("reminderAt"),
                            )
                        )
                    }
                }
            }
        }

    // ───────────────────────── 写入 ─────────────────────────

    private fun upsertSubject(c: Connection, s: Subject) {
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO subjects(
                id, title, type, aggregatedNote, prevAggregatedNote, studyPlan, createdAt, orderIndex,
                pageIndexJson, lastOpenedPageId, folderId, todoRepeatType, todoRepeatDays,
                todoIntervalDays, todoRepeatAnchorAt, todoLastResetAt, todoReminderEnabled,
                todoReminderMinutes, todoReminderAt, todoAutoSortDone, updatedAt
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, s.id)
            ps.setString(2, s.title)
            ps.setString(3, s.type.name)
            ps.setString(4, s.aggregatedNote)
            ps.setString(5, s.prevAggregatedNote)
            ps.setString(6, s.studyPlan)
            ps.setLong(7, s.createdAt)
            ps.setInt(8, s.orderIndex)
            ps.setString(9, "")
            ps.setString(10, s.lastOpenedPageId)
            ps.setString(11, s.folderId)
            ps.setString(12, s.todoRepeat.type.name)
            ps.setString(13, s.todoRepeat.weekDays.sorted().joinToString(","))
            ps.setInt(14, s.todoRepeat.intervalDays)
            ps.setLong(15, s.todoRepeat.anchorAt)
            ps.setLong(16, s.todoLastResetAt)
            ps.setInt(17, if (s.todoReminderEnabled) 1 else 0)
            ps.setInt(18, s.todoReminderMinutes)
            ps.setLong(19, s.todoReminderAt)
            ps.setInt(20, if (s.todoAutoSortDone) 1 else 0)
            ps.setLong(21, System.currentTimeMillis())
            ps.executeUpdate()
        }
    }

    private fun upsertPage(c: Connection, subjectId: String, page: NotebookPage, order: Int?) {
        if (order == null) {
            // 已有页面只更新内容，保持原顺序
            c.prepareStatement(
                "UPDATE notebook_pages SET title = ?, content = ?, updatedAt = ?, indexedAt = ? WHERE id = ?"
            ).use { ps ->
                ps.setString(1, page.title)
                ps.setString(2, page.content)
                ps.setLong(3, System.currentTimeMillis())
                ps.setLong(4, page.indexedAt)
                ps.setString(5, page.id)
                if (ps.executeUpdate() > 0) return
            }
            val next = c.prepareStatement(
                "SELECT COALESCE(MAX(orderIndex), -1) + 1 FROM notebook_pages WHERE subjectId = ?"
            ).use {
                it.setString(1, subjectId)
                it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
            upsertPage(c, subjectId, page, next)
            return
        }
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO notebook_pages(id, subjectId, title, content, orderIndex, createdAt, updatedAt, indexedAt)
            VALUES (?,?,?,?,?,?,?,?)
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, page.id)
            ps.setString(2, subjectId)
            ps.setString(3, page.title)
            ps.setString(4, page.content)
            ps.setInt(5, order)
            ps.setLong(6, page.createdAt)
            ps.setLong(7, System.currentTimeMillis())
            ps.setLong(8, page.indexedAt)
            ps.executeUpdate()
        }
    }

    private fun upsertFragment(c: Connection, subjectId: String, fragment: Fragment, unmerged: Boolean) {
        c.prepareStatement(
            "INSERT OR REPLACE INTO fragments(id, subjectId, content, timestamp, isUnmerged, updatedAt) VALUES (?,?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, fragment.id)
            ps.setString(2, subjectId)
            ps.setString(3, fragment.content)
            ps.setLong(4, fragment.timestamp)
            ps.setInt(5, if (unmerged) 1 else 0)
            ps.setLong(6, System.currentTimeMillis())
            ps.executeUpdate()
        }
    }

    private fun upsertTodoItem(c: Connection, subjectId: String, item: TodoItem) {
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO todo_items(
                id, subjectId, content, isDone, sortOrder, createdAt, updatedAt,
                reminderEnabled, reminderMinutes, reminderAt
            ) VALUES (?,?,?,?,?,?,?,?,?,?)
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, item.id)
            ps.setString(2, subjectId)
            ps.setString(3, item.content)
            ps.setInt(4, if (item.isDone) 1 else 0)
            ps.setInt(5, item.sortOrder)
            ps.setLong(6, item.createdAt)
            ps.setLong(7, System.currentTimeMillis())
            ps.setInt(8, if (item.reminderEnabled) 1 else 0)
            ps.setInt(9, item.reminderMinutes)
            ps.setLong(10, item.reminderAt)
            ps.executeUpdate()
        }
    }

    private fun upsertFolder(c: Connection, folder: Folder) {
        c.prepareStatement(
            "INSERT OR REPLACE INTO folders(id, name, orderIndex, createdAt, updatedAt, parentId) VALUES (?,?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, folder.id)
            ps.setString(2, folder.name)
            ps.setInt(3, folder.orderIndex)
            ps.setLong(4, folder.createdAt)
            ps.setLong(5, System.currentTimeMillis())
            ps.setString(6, folder.parentId)
            ps.executeUpdate()
        }
    }

    private fun touchSubject(c: Connection, subjectId: String) {
        c.prepareStatement("UPDATE subjects SET updatedAt = ? WHERE id = ?").use {
            it.setLong(1, System.currentTimeMillis())
            it.setString(2, subjectId)
            it.executeUpdate()
        }
    }

    /** 记录一条本地删除墓碑；同一实体重复删除时保留最新时间。 */
    private fun recordTombstone(c: Connection, table: String, id: String, deletedAt: Long) {
        c.prepareStatement(
            "INSERT INTO sync_tombstones(tbl, id, deletedAt) VALUES (?,?,?) " +
                "ON CONFLICT(tbl, id) DO UPDATE SET deletedAt = excluded.deletedAt"
        ).use { ps ->
            ps.setString(1, table)
            ps.setString(2, id)
            ps.setLong(3, deletedAt)
            ps.executeUpdate()
        }
    }

    private fun nextFolderOrder(parentId: String?): Int {
        return db.read { c ->
            val sql = if (parentId == null) {
                "SELECT COALESCE(MAX(orderIndex), -1) + 1 FROM folders WHERE parentId IS NULL"
            } else {
                "SELECT COALESCE(MAX(orderIndex), -1) + 1 FROM folders WHERE parentId = ?"
            }
            c.prepareStatement(sql).use { ps ->
                if (parentId != null) ps.setString(1, parentId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
        }
    }

    private fun nextSubjectOrder(folderId: String?): Int {
        return db.read { c ->
            val sql = if (folderId == null) {
                "SELECT COALESCE(MAX(orderIndex), -1) + 1 FROM subjects WHERE folderId IS NULL"
            } else {
                "SELECT COALESCE(MAX(orderIndex), -1) + 1 FROM subjects WHERE folderId = ?"
            }
            c.prepareStatement(sql).use { ps ->
                if (folderId != null) ps.setString(1, folderId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
        }
    }
}
