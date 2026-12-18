package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.lingji.app.data.db.entities.AgentMemoryEntity

/** 记忆写入结果。非 profile 类别达到上限时淘汰最旧条目，evicted 即被删掉的条目。 */
sealed interface MemoryInsertResult {
    data class Inserted(val evicted: List<AgentMemoryEntity>) : MemoryInsertResult
    data class Duplicate(val existing: AgentMemoryEntity) : MemoryInsertResult
    object ProfileFull : MemoryInsertResult
}

@Dao
interface AgentMemoryDao {
    @Query("SELECT * FROM agent_memories WHERE updatedAt > :since")
    suspend fun updatedSince(since: Long): List<AgentMemoryEntity>

    @Query("DELETE FROM agent_memories WHERE id = :id")
    suspend fun removeSynced(id: String)

    @Query("DELETE FROM agent_memories")
    suspend fun clearSynced()

    @Query("SELECT * FROM agent_memories ORDER BY createdAt ASC")
    suspend fun getAllOnce(): List<AgentMemoryEntity>

    @Query("SELECT * FROM agent_memories WHERE category = :category ORDER BY createdAt ASC")
    suspend fun getByCategoryOnce(category: String): List<AgentMemoryEntity>

    @Query("SELECT COUNT(*) FROM agent_memories WHERE category = :category")
    suspend fun countByCategory(category: String): Int

    @Query("SELECT * FROM agent_memories WHERE id = :id")
    suspend fun getByIdOnce(id: String): AgentMemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(memory: AgentMemoryEntity)

    @Query("UPDATE agent_memories SET content = :content, category = :category, updatedAt = :updatedAt WHERE id = :id")
    suspend fun update(id: String, content: String, category: String, updatedAt: Long)

    @Query("INSERT OR REPLACE INTO sync_tombstones(tbl,id,deletedAt) SELECT 'agent_memories',id,MAX(:now,updatedAt+1) FROM agent_memories WHERE id=:id")
    suspend fun markDeletion(id: String, now: Long)

    @Transaction
    suspend fun deleteById(id: String) {
        markDeletion(id, System.currentTimeMillis())
        removeSynced(id)
    }

    /**
     * 事务内完成去重、档案上限校验与超限淘汰。
     * profile 满时拒绝写入；其余类别写入后按 createdAt 淘汰最旧条目。
     */
    @Transaction
    suspend fun insertWithPolicy(memory: AgentMemoryEntity, limits: Map<String, Int>): MemoryInsertResult {
        getAllOnce().firstOrNull { it.content == memory.content }?.let {
            return MemoryInsertResult.Duplicate(it)
        }
        val limit = limits[memory.category]
        if (memory.category == "profile" && limit != null && countByCategory("profile") >= limit) {
            return MemoryInsertResult.ProfileFull
        }
        insert(memory)
        val evicted = limit?.let { trimToLimit(memory.category, it) }.orEmpty()
        return MemoryInsertResult.Inserted(evicted)
    }

    /** 把某类别裁剪到上限，返回被淘汰的最旧条目。 */
    @Transaction
    suspend fun trimToLimit(category: String, limit: Int): List<AgentMemoryEntity> {
        val rows = getByCategoryOnce(category)
        if (rows.size <= limit) return emptyList()
        val overflow = rows.take(rows.size - limit)
        overflow.forEach { deleteById(it.id) }
        return overflow
    }
}