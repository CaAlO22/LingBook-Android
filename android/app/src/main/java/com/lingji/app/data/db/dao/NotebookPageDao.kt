package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.NotebookPageEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface NotebookPageDao {
    @Query("SELECT * FROM notebook_pages WHERE subjectId = :subjectId ORDER BY orderIndex ASC")
    fun getPagesBySubject(subjectId: String): Flow<List<NotebookPageEntity>>

    @Query("SELECT * FROM notebook_pages WHERE subjectId = :subjectId ORDER BY orderIndex ASC")
    suspend fun getPagesBySubjectOnce(subjectId: String): List<NotebookPageEntity>

    @Query("SELECT * FROM notebook_pages ORDER BY orderIndex ASC")
    fun getAllPages(): Flow<List<NotebookPageEntity>>

    /**
     * 信息岛：首页卡片只需要页面数量与时间戳，不读取 content。
     * PDF 导入的页面正文是整页图片的 Base64，整库正文一次性载入会把进程堆撑爆，
     * 表现为导入大 PDF 结束后回到首页时闪退。
     */
    @Query(
        "SELECT id, subjectId, title, '' AS content, orderIndex, createdAt, updatedAt, indexedAt " +
            "FROM notebook_pages ORDER BY orderIndex ASC"
    )
    fun getAllPageSummaries(): Flow<List<NotebookPageEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(page: NotebookPageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(pages: List<NotebookPageEntity>)

    @Delete
    suspend fun delete(page: NotebookPageEntity)

    @Query("DELETE FROM notebook_pages WHERE subjectId = :subjectId")
    suspend fun deleteBySubject(subjectId: String)

    @Query("DELETE FROM notebook_pages WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE notebook_pages SET title = :title, content = :content, updatedAt = :updatedAt WHERE id = :id")
    suspend fun update(id: String, title: String, content: String, updatedAt: Long)

    @Query("UPDATE notebook_pages SET indexedAt = :indexedAt WHERE id = :id")
    suspend fun updateIndexedAt(id: String, indexedAt: Long)

    // ── 云同步 ──

    @Query("SELECT * FROM notebook_pages")
    suspend fun getAllOnce(): List<NotebookPageEntity>

    @Query("SELECT * FROM notebook_pages WHERE updatedAt > :since")
    suspend fun getUpdatedSince(since: Long): List<NotebookPageEntity>

    @Query("SELECT * FROM notebook_pages WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): NotebookPageEntity?

    @Query("DELETE FROM notebook_pages")
    suspend fun deleteAll()
}
