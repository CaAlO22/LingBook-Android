package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.DreamStateEntity

@Dao
interface DreamStateDao {
    @Query("SELECT * FROM dream_state WHERE id = 1")
    suspend fun getOnce(): DreamStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: DreamStateEntity)

    @Query("UPDATE dream_state SET watermark = :watermark, lastDreamAt = :finishedAt WHERE id = 1")
    suspend fun complete(watermark: Long, finishedAt: Long)

    @Query("UPDATE dream_state SET watermark = MAX(watermark, :watermark), lastDreamAt = :finishedAt, lastDailyAt = :dailyAt WHERE id = 1")
    suspend fun completeDaily(watermark: Long, finishedAt: Long, dailyAt: Long)

    /** 只在日期切换时初始化额度，避免覆盖并发投递刚消耗的 chatUsed。 */
    @Query("UPDATE dream_state SET quotaDate = :date, chatQuota = :quota, chatUsed = :used WHERE id = 1 AND quotaDate != :date")
    suspend fun initializeQuota(date: String, quota: Int, used: Int = 0)

    /** 投递前原子占用今日额度；日期不是今天或额度已满时返回 0。 */
    @Query("UPDATE dream_state SET chatUsed = chatUsed + 1 WHERE id = 1 AND quotaDate = :date AND chatUsed < chatQuota")
    suspend fun consumeChatQuota(date: String): Int

    /**
     * 归还被拦截时预占的额度：候选最终没有说出口（免打扰结束后已迟到作废等）时把它退回来，
     * 否则用户当天唯一一次闲聊机会会被一条永远发不出去的消息吃掉。
     * 只退还同一天的占用（跨零点后额度本就重置），且不会减成负数。
     */
    @Query("UPDATE dream_state SET chatUsed = chatUsed - 1 WHERE id = 1 AND quotaDate = :date AND chatUsed > 0")
    suspend fun releaseChatQuota(date: String): Int

    @Query("UPDATE dream_state SET lastImportanceAt = :at WHERE id = 1")
    suspend fun updateImportanceAt(at: Long)

    @Query("UPDATE dream_state SET lastDeepSleepAt = :at WHERE id = 1")
    suspend fun updateDeepSleepAt(at: Long)
}
