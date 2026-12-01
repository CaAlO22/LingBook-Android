package com.lingji.app

import android.app.Application
import com.lingji.app.data.db.ChatContentRepair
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
            // 信息岛：先修复历史超大图片消息，否则启动后读取对应会话会触发 CursorWindow 崩溃
            runCatching { chatContentRepair.repairAll() }
            runCatching { reminderScheduler.refreshAll() }
            runCatching { dreamScheduler.restore() }
        }
        dreamTriggerObserver.start()
    }
}
