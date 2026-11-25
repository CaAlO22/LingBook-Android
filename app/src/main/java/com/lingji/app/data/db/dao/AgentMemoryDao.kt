package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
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
}