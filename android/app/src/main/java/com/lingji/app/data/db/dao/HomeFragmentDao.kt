package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import com.lingji.app.data.db.entities.FragmentEntity
import com.lingji.app.data.db.entities.HomeFragmentEntity
import com.lingji.app.data.db.entities.SubjectEntity
import com.lingji.app.domain.model.FragmentAssignment
import com.lingji.app.domain.model.generateId
import kotlinx.coroutines.flow.Flow

/** 未收录碎片属于本机，独立于会话的生命周期。 */
@Dao
abstract class HomeFragmentDao {
    @Query("SELECT * FROM home_fragments ORDER BY position, id")
    abstract fun observe(): Flow<List<HomeFragmentEntity>>

    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM home_fragments")
    protected abstract suspend fun nextPosition(): Int

    @Insert
    protected abstract suspend fun insert(row: HomeFragmentEntity): Long

    @Transaction
    open suspend fun append(content: String, timestamp: Long): Long {
        require(content.isNotBlank())
        return insert(HomeFragmentEntity(position = nextPosition(), content = content, timestamp = timestamp))
    }

    @Query("UPDATE home_fragments SET content = :content WHERE id = :id AND content = :original")
    abstract suspend fun edit(id: Long, original: String, content: String): Int

    @Query("DELETE FROM home_fragments WHERE id = :id AND content = :original AND timestamp IS :timestamp")
    abstract suspend fun remove(id: Long, original: String, timestamp: Long?): Int

    @Query("SELECT * FROM home_fragments WHERE id = :id")
    protected abstract suspend fun find(id: Long): HomeFragmentEntity?

    @Query("SELECT title FROM subjects WHERE id = :id AND LOWER(type) = 'fragment'")
    protected abstract suspend fun fragmentNoteTitle(id: String): String?

    @Query("""
        SELECT COALESCE(MAX(orderIndex), -1) + 1 FROM (
            SELECT orderIndex FROM subjects WHERE folderId IS NULL
            UNION ALL SELECT orderIndex FROM folders WHERE parentId IS NULL
        )
    """)
    protected abstract suspend fun nextRootOrder(): Int

    @Insert
    protected abstract suspend fun createNote(subject: SubjectEntity): Long

    @Insert
    protected abstract suspend fun insertArchived(fragment: FragmentEntity): Long

    /**
     * 每个归档项单独提交。源行的自增 ID 只消费一次，重试、并发确认和重启无需另存去重表。
     * 新建目标、写入原文和移除源行必须一起成功，异常向外抛出让 Room 回滚。
     */
    @Transaction
    open suspend fun archive(item: FragmentAssignment): Boolean {
        val (source, target) = item
        if (find(source.id) != source) return false
        val title = fragmentNoteTitle(target.id)
        if (title == null && target.create) {
            val created = createNote(SubjectEntity(
                id = target.id, title = target.title, type = "fragment",
                aggregatedNote = "", prevAggregatedNote = null, studyPlan = "",
                createdAt = System.currentTimeMillis(), orderIndex = nextRootOrder()
            ))
            check(created != -1L)
        } else if (title != target.title) {
            return false
        }
        val archived = insertArchived(FragmentEntity(
            id = generateId(), subjectId = target.id, content = source.content,
            timestamp = source.timestamp ?: 0L, isUnmerged = true
        ))
        check(archived != -1L)
        check(remove(source.id, source.content, source.timestamp) == 1)
        return true
    }
}
