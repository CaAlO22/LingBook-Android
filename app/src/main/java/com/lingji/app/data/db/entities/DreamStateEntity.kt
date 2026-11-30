package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 灵记想说的设备级运行状态：内容水位线、每日闲聊额度、插队限流与周深睡水位线。 */
@Entity(tableName = "dream_state")
data class DreamStateEntity(
    @PrimaryKey val id: Int = 1,
    val watermark: Long,
    val lastDreamAt: Long,
    val quotaDate: String,
    val chatQuota: Int,
    val chatUsed: Int,
    val lastImportanceAt: Long,
    /** 上一次每日整理覆盖到的原始内容时间点，与轻量 dream 水位线分离。 */
    val lastDailyAt: Long = 0,
    /** 上一次成功 weekly deep_sleep 的时间；一周内重复调用由应用拒绝。 */
    val lastDeepSleepAt: Long = 0
)
