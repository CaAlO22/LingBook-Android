package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.lingji.app.data.db.entities.HabitAuditEntity

@Dao
interface HabitAuditDao {
    @Insert
    suspend fun insert(entry: HabitAuditEntity)

    @Query("SELECT * FROM habit_audit WHERE habitKey = :key ORDER BY createdAt DESC LIMIT :limit")
    suspend fun getForHabit(key: String, limit: Int = 50): List<HabitAuditEntity>
}
