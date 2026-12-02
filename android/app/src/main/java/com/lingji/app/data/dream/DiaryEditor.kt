package com.lingji.app.data.dream

import androidx.room.withTransaction
import com.lingji.app.data.db.LingjiDatabase
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.DiaryRevisionDao
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.db.entities.DiaryEntity
import com.lingji.app.data.db.entities.DiaryRevisionEntity
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 用户对日记的无限期编辑与回滚；每次变化留修订快照并传导 needs_recheck。 */
@Singleton
class DiaryEditor @Inject constructor(
    private val database: LingjiDatabase,
    private val diaryDao: DiaryDao,
    private val revisionDao: DiaryRevisionDao,
    private val habitDao: HabitDao
) {
    suspend fun editBody(id: String, body: String, now: Long = System.currentTimeMillis()): DiaryEntity {
        val text = body.trim()
        require(text.isNotEmpty()) { "日记正文不能为空" }
        return database.withTransaction {
            val current = diaryDao.getById(id) ?: error("日记不存在")
            revisionDao.insert(current.toRevision("before_edit", now))
            val updated = current.copy(
                body = text,
                summary = "",
                summaryStale = true,
                editedAt = now,
                revision = current.revision + 1,
                updatedAt = now
            )
            diaryDao.upsert(updated)
            habitDao.markNeedsRecheckByEvidenceDate(current.date, now)
            updated
        }
    }

    suspend fun rollback(diaryId: String, revisionId: String, now: Long = System.currentTimeMillis()): DiaryEntity {
        return database.withTransaction {
            val diary = diaryDao.getById(diaryId) ?: error("日记不存在")
            val revision = revisionDao.getForDiary(diaryId).firstOrNull { it.id == revisionId }
                ?: error("修订记录不存在")
            revisionDao.insert(diary.toRevision("before_rollback", now))
            val updated = diary.copy(
                body = revision.body,
                summary = revision.summary,
                summaryStale = true,
                editedAt = now,
                revision = diary.revision + 1,
                updatedAt = now
            )
            diaryDao.upsert(updated)
            habitDao.markNeedsRecheckByEvidenceDate(diary.date, now)
            updated
        }
    }

    suspend fun revisions(diaryId: String): List<DiaryRevisionEntity> = revisionDao.getForDiary(diaryId)

    private fun DiaryEntity.toRevision(kind: String, now: Long) = DiaryRevisionEntity(
        id = UUID.randomUUID().toString(),
        diaryId = id,
        diaryDate = date,
        body = body,
        summary = summary,
        kind = kind,
        createdAt = now
    )
}
