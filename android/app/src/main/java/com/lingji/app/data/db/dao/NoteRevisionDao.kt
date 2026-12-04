package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.NoteRevisionEntity

@Dao
interface NoteRevisionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(revision: NoteRevisionEntity)

    @Query("SELECT * FROM note_revisions WHERE subjectId = :subjectId ORDER BY createdAt DESC LIMIT 1")
    suspend fun getLatestForSubject(subjectId: String): NoteRevisionEntity?

    @Query("SELECT * FROM note_revisions WHERE subjectId = :subjectId AND batchId = :batchId ORDER BY createdAt ASC")
    suspend fun getByBatchForSubject(subjectId: String, batchId: String): List<NoteRevisionEntity>

    @Query("DELETE FROM note_revisions WHERE subjectId = :subjectId AND batchId = :batchId")
    suspend fun deleteByBatchForSubject(subjectId: String, batchId: String)

    @Query("DELETE FROM note_revisions WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM note_revisions WHERE subjectId = :subjectId AND id NOT IN (SELECT id FROM note_revisions WHERE subjectId = :subjectId ORDER BY createdAt DESC LIMIT :keep)")
    suspend fun trimForSubject(subjectId: String, keep: Int)

    /** 同一页面最近一次修订的时间：正文可能含整页图片 Base64，用它把连写修订收敛成一条。 */
    @Query("SELECT createdAt FROM note_revisions WHERE pageId = :pageId ORDER BY createdAt DESC LIMIT 1")
    suspend fun getLatestCreatedAtForPage(pageId: String): Long?

    // ── 体积自愈：修订快照同样整份保存了正文，超过单行预算时读取会抛 CursorWindow ──

    @Query("SELECT id FROM note_revisions WHERE length(CAST(prevContent AS BLOB)) > :thresholdBytes")
    suspend fun getOversizedRevisionIds(thresholdBytes: Int): List<String>

    @Query("SELECT substr(prevContent, :start, :count) FROM note_revisions WHERE id = :id")
    suspend fun readPrevContentChunk(id: String, start: Int, count: Int): String?

    @Query("UPDATE note_revisions SET prevContent = :prevContent WHERE id = :id")
    suspend fun updatePrevContent(id: String, prevContent: String)
}
