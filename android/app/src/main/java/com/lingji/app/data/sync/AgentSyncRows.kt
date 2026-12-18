package com.lingji.app.data.sync

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lingji.app.data.db.LingjiDatabase
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.data.db.entities.HabitEntity
import com.lingji.app.data.db.entities.ImpressionEntity
import com.lingji.app.data.db.entities.ProfileClueEntity
import javax.inject.Inject
import javax.inject.Singleton

/** 用户可以在任意设备编辑的认知数据。执行进度与候选池则只由持有者提交。 */
@Singleton
class AgentSyncRows @Inject constructor(db: LingjiDatabase) {
    private val memories = db.agentMemoryDao()
    private val habits = db.habitDao()
    private val impressions = db.impressionDao()
    private val clues = db.profileClueDao()
    private val gson = Gson()

    data class Row(val table: String, val id: String, val updatedAt: Long, val entity: Any)

    suspend fun rows(since: Long): List<Row> = buildList {
        memories.updatedSince(since).forEach { add(Row(MEMORY, it.id, it.updatedAt, it)) }
        habits.updatedSince(since).forEach { add(Row(HABIT, it.key, it.updatedAt, it)) }
        impressions.updatedSince(since).forEach { add(Row(IMPRESSION, it.id, it.updatedAt, it)) }
        clues.updatedSince(since).forEach { add(Row(CLUE, it.id, it.updatedAt, it)) }
    }

    suspend fun updatedAt(table: String, id: String): Long? = when (table) {
        MEMORY -> memories.getByIdOnce(id)?.updatedAt
        HABIT -> habits.getByKey(id)?.updatedAt
        IMPRESSION -> impressions.getById(id)?.updatedAt
        CLUE -> clues.getById(id)?.updatedAt
        else -> null
    }

    suspend fun apply(changes: JsonObject): Int {
        var count = 0
        for (table in TABLES) {
            for (element in changes.getAsJsonArray(table) ?: continue) {
                val row = element.asJsonObject
                val id = row[if (table == HABIT) "key" else "id"].asString
                if ((updatedAt(table, id) ?: -1) >= row["updatedAt"].asLong) continue
                when (table) {
                    MEMORY -> memories.insert(gson.fromJson(row, AgentMemoryEntity::class.java))
                    HABIT -> habits.upsert(gson.fromJson(row, HabitEntity::class.java))
                    IMPRESSION -> impressions.upsert(gson.fromJson(row, ImpressionEntity::class.java))
                    CLUE -> clues.upsert(gson.fromJson(row, ProfileClueEntity::class.java))
                }
                count++
            }
        }
        return count
    }

    suspend fun delete(table: String, id: String) {
        when (table) {
            MEMORY -> memories.removeSynced(id)
            HABIT -> habits.removeSynced(id)
            IMPRESSION -> impressions.removeSynced(id)
            CLUE -> clues.removeSynced(id)
        }
    }

    suspend fun clear() {
        memories.clearSynced()
        habits.clearSynced()
        impressions.clearSynced()
        clues.clearSynced()
    }

    companion object {
        const val MEMORY = "agent_memories"
        const val HABIT = "habits"
        const val IMPRESSION = "impressions"
        const val CLUE = "profile_clues"
        val TABLES = setOf(MEMORY, HABIT, IMPRESSION, CLUE)
    }
}
