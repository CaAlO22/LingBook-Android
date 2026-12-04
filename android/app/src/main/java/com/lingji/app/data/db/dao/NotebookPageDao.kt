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

    /** 信息岛：只需要页数时用 COUNT，避免把整本页面的图片 Base64 读进内存。 */
    @Query("SELECT COUNT(*) FROM notebook_pages WHERE subjectId = :subjectId")
    suspend fun countBySubject(subjectId: String): Int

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

    // ── 体积保护与自愈（与聊天侧同一套策略）──

    /** 正文超过阈值的页面 id；WHERE 里的 length() 在 SQLite 内部计算，不经过 CursorWindow。 */
    @Query("SELECT id FROM notebook_pages WHERE length(CAST(content AS BLOB)) > :thresholdBytes")
    suspend fun getOversizedPageIds(thresholdBytes: Int): List<String>

    @Query("SELECT id FROM notebook_pages WHERE subjectId = :subjectId AND length(CAST(content AS BLOB)) > :thresholdBytes")
    suspend fun getOversizedPageIdsInSubject(subjectId: String, thresholdBytes: Int): List<String>

    @Query("SELECT substr(content, :start, :count) FROM notebook_pages WHERE id = :id")
    suspend fun readContentChunk(id: String, start: Int, count: Int): String?

    @Query("UPDATE notebook_pages SET content = :content, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateContent(id: String, content: String, updatedAt: Long)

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
