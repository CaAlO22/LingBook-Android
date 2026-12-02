package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.McpServerEntity

@Dao
interface McpServerDao {

    @Query("SELECT * FROM mcp_servers ORDER BY createdAt ASC")
    suspend fun getAllOnce(): List<McpServerEntity>

    @Query("SELECT * FROM mcp_servers WHERE id = :id")
    suspend fun getByIdOnce(id: String): McpServerEntity?

    @Query("SELECT * FROM mcp_servers WHERE enabled = 1")
    suspend fun getEnabledOnce(): List<McpServerEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(server: McpServerEntity)

    @Query("UPDATE mcp_servers SET name = :name, url = :url, token = :token, enabled = :enabled, updatedAt = :updatedAt WHERE id = :id")
    suspend fun update(id: String, name: String, url: String, token: String, enabled: Boolean, updatedAt: Long)

    @Query("DELETE FROM mcp_servers WHERE id = :id")
    suspend fun deleteById(id: String)
}