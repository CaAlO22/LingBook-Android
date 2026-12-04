package com.lingji.app

import android.app.Application
import com.lingji.app.data.db.ChatContentRepair
import com.lingji.app.data.db.NotebookContentRepair
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.dream.DreamScheduler
import com.lingji.app.data.dream.DreamTriggerObserver
import com.lingji.app.data.phone.AccessibilitySelfHealer
import com.lingji.app.data.reminder.TodoReminderScheduler
import com.lingji.app.data.sync.SyncConfigStore
import com.lingji.app.data.sync.SyncManager
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class LingjiApplication : Application() {

    @Inject
    lateinit var syncManager: SyncManager

    @Inject
    lateinit var syncConfigStore: SyncConfigStore

    @Inject
    lateinit var reminderScheduler: TodoReminderScheduler

    @Inject
    lateinit var dreamScheduler: DreamScheduler

    @Inject
    lateinit var dreamTriggerObserver: DreamTriggerObserver

    @Inject
    lateinit var chatContentRepair: ChatContentRepair

    @Inject
    lateinit var notebookContentRepair: NotebookContentRepair

    @Inject
    lateinit var homeChatDao: HomeChatDao

    override fun onCreate() {
        super.onCreate()
        // 信息岛：无障碍自愈——系统强停会清空无障碍开关，adb 授权后启动即写回
        runCatching { AccessibilitySelfHealer.ensureEnabled(this) }
        // 云同步：设备 ID 为空时在启动阶段生成并落盘，供同步与设置页使用
        syncConfigStore.ensureDeviceId()
        // 云同步：启动时同步一次并开启前台周期同步；未启用时自动空转
        syncManager.start()
        // 信息岛：待办提醒自愈——应用被强行停止或系统清理后 AlarmManager 中的闹钟会丢失，
        // 且已停止的应用收不到开机广播，这里在每次进程启动时重排全部提醒，避免提醒永久失效。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // 命名收口：早期 dream 的「待确认问句」与真·定时提醒共用 NOTICE，用户看到问句却顶着
            // 「灵记 · 定时提醒」标签。按 event_key 前缀改判为 CONFIRM（幂等，改完不再命中），
            // 放在最前面，让修正后的行赶上本轮云同步覆盖其它设备的旧副本。
            runCatching { homeChatDao.retagLegacyConfirmations(System.currentTimeMillis()) }
            // 信息岛：先修复历史超大图片消息，否则启动后读取对应会话会触发 CursorWindow 崩溃
            runCatching { chatContentRepair.repairAll() }
            // 信息岛：笔记本页面正文同样可能塞了超大图片，点开即崩，这里一并自愈
            runCatching { notebookContentRepair.repairAll() }
            runCatching { reminderScheduler.refreshAll() }
            runCatching { dreamScheduler.restore() }
        }
        dreamTriggerObserver.start()
    }
}
