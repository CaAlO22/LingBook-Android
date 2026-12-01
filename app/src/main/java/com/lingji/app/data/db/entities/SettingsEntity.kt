package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "settings")
data class SettingsEntity(
    @PrimaryKey val id: String = "singleton",
    /** 主模型对应的 model_configs.id */
    val primaryModelId: String = "",
    /** 辅助模型对应的 model_configs.id，空表示不使用 */
    val assistantModelId: String = "",
    /** Agent 工具调用温度 */
    val agentTemperature: Double = 0.2,
    /** 笔记页左右横滑手势行为：NONE / TOGGLE_PREVIEW / CHANGE_PAGE */
    val horizontalSwipeAction: String = "TOGGLE_PREVIEW",
    /** 首页默认落地页：CARD_LIST / AGGREGATION / LINGENT */
    val homePageMode: String = "CARD_LIST",
    /** 灵记想说总开关；关闭后不再触发 dream 与主动投递。 */
    val dreamEnabled: Boolean = true,
    /** 闲聊级主动消息开关（被动气泡仍由 dream 更新）。 */
    val chatSayEnabled: Boolean = true,
    /** 紧急级主动消息开关。 */
    val urgentSayEnabled: Boolean = true,
    /** 应用内免打扰时段开关；系统勿扰始终由代码额外检查。 */
    val dndEnabled: Boolean = false,
    /** 免打扰生效方式：SCHEDULED（定时时段）/ INDEFINITE（直到手动关闭）。 */
    val dndMode: String = "SCHEDULED",
    /** 免打扰开始分钟数，0..1439。 */
    val dndStartMinutes: Int = 22 * 60,
    /** 免打扰结束分钟数，0..1439。 */
    val dndEndMinutes: Int = 8 * 60,
    /** 停笔防抖窗口（分钟）。 */
    val dreamDebounceMinutes: Int = 30
)
