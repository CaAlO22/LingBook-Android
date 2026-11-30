package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.lingji.app.data.db.entities.AgentMemoryEntity

@Dao
interface AgentMemoryDao {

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

    @Query("DELETE FROM agent_memories WHERE id = :id")
    suspend fun deleteById(id: String)

    /**
     * 事务内完成去重与档案上限校验，返回 1=已插入，0=内容已存在，-1=profile 已满。
     * 并发 remember 调用不会同时通过检查。
     */
    @Transaction
    suspend fun insertIfAllowed(memory: AgentMemoryEntity, profileLimit: Int): Int {
        if (getAllOnce().any { it.content == memory.content }) return 0
        if (memory.category == "profile" && countByCategory("profile") >= profileLimit) return -1
        insert(memory)
        return 1
    }
}