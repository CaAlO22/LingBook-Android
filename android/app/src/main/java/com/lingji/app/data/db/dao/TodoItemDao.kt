package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.TodoItemEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface TodoItemDao {
    @Query("SELECT * FROM todo_items ORDER BY sortOrder ASC, createdAt ASC")
    fun getAllTodoItems(): Flow<List<TodoItemEntity>>

    @Query("SELECT * FROM todo_items WHERE subjectId = :subjectId ORDER BY sortOrder ASC, createdAt ASC")
    suspend fun getTodoItemsBySubjectOnce(subjectId: String): List<TodoItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: TodoItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<TodoItemEntity>)

    @Query("DELETE FROM todo_items WHERE subjectId = :subjectId")
    suspend fun deleteBySubject(subjectId: String)

    @Query("DELETE FROM todo_items WHERE id = :id")
    suspend fun deleteById(id: String)

    /** 勾选/取消勾选。[completedAt] 由调用方给：勾选时是完成那一刻，取消时传 0（不保留旧值）。 */
    @Query("UPDATE todo_items SET isDone = :isDone, updatedAt = :updatedAt, completedAt = :completedAt WHERE id = :id")
    suspend fun updateDone(id: String, isDone: Boolean, updatedAt: Long, completedAt: Long)

    @Query("UPDATE todo_items SET content = :content, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateContent(id: String, content: String, updatedAt: Long)

    @Query("SELECT * FROM todo_items WHERE id = :id LIMIT 1")
    suspend fun getByIdOnce(id: String): TodoItemEntity?

    /** 信息岛：编辑待办同时更新正文与提醒设置。 */
    @Query(
        "UPDATE todo_items SET content = :content, reminderEnabled = :reminderEnabled, " +
            "reminderMinutes = :reminderMinutes, reminderAt = :reminderAt, updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun updateContentAndReminder(
        id: String,
        content: String,
        reminderEnabled: Boolean,
        reminderMinutes: Int,
        reminderAt: Long,
        updatedAt: Long
    )

    /** 信息岛：仅更新待办提醒设置。 */
    @Query(
        "UPDATE todo_items SET reminderEnabled = :reminderEnabled, reminderMinutes = :reminderMinutes, " +
            "reminderAt = :reminderAt, updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun updateReminder(
        id: String,
        reminderEnabled: Boolean,
        reminderMinutes: Int,
        reminderAt: Long,
        updatedAt: Long
    )

    /** 当前学科下的最大排序位次；没有条目时返回 -1。 */
    @Query("SELECT COALESCE(MAX(sortOrder), -1) FROM todo_items WHERE subjectId = :subjectId")
    suspend fun maxSortOrder(subjectId: String): Int

    /** 当前学科下的最小排序位次；没有条目时返回 null。 */
    @Query("SELECT MIN(sortOrder) FROM todo_items WHERE subjectId = :subjectId")
    suspend fun minSortOrder(subjectId: String): Int?

    @Query("UPDATE todo_items SET sortOrder = :sortOrder, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateSortOrder(id: String, sortOrder: Int, updatedAt: Long)

    /** 新周期重置：勾选与完成时间一起清零，否则上一周期的「完成于」会留到本周期。 */
    @Query("UPDATE todo_items SET isDone = 0, updatedAt = :updatedAt, completedAt = 0 WHERE subjectId = :subjectId AND isDone = 1")
    suspend fun resetDoneBySubject(subjectId: String, updatedAt: Long)

    // ── 云同步 ──

    @Query("SELECT * FROM todo_items WHERE updatedAt > :since")
    suspend fun getUpdatedSince(since: Long): List<TodoItemEntity>

    @Query("SELECT * FROM todo_items")
    suspend fun getAllOnce(): List<TodoItemEntity>

    @Query("DELETE FROM todo_items")
    suspend fun deleteAll()
}
