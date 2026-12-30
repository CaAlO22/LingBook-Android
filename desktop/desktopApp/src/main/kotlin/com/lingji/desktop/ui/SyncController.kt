package com.lingji.desktop.ui

import com.lingji.core.sync.AgentInfo
import com.lingji.core.sync.SyncConfig
import com.lingji.core.sync.SyncRepository
import com.lingji.core.sync.SyncResult
import com.lingji.desktop.data.sync.DesktopSyncConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * M4 云同步状态容器：配置读写 + 手动同步 / 合并恢复。
 *
 * 所有网络与落库动作都在 IO 线程执行，成功后刷新本地库状态（列表 / 统计），
 * 让「安卓端推上来的数据」立即可见于桌面 UI。
 */
class SyncController(
    private val configStore: DesktopSyncConfigStore,
    private val repository: SyncRepository,
    private val store: LibraryStore,
    private val scope: CoroutineScope,
    private val afterSync: () -> Unit = {},
    private val autoSync: Boolean = true,
) {
    private var autoStarted = false

    data class UiState(
        val open: Boolean = false,
        val config: SyncConfig,
        val deviceId: String,
        val syncing: Boolean = false,
        val result: String? = null,
        val lastResult: SyncResult? = null,
        val agent: AgentInfo? = null,
        val lastRev: Long,
        val lastSyncAt: Long,
    )

    private val _state = MutableStateFlow(
        UiState(
            config = configStore.loadConfig(),
            deviceId = configStore.deviceId,
            lastRev = configStore.lastRev,
            lastSyncAt = configStore.lastSyncAt,
        )
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    fun openSettings() = _state.update { it.copy(open = true) }

    fun closeSettings() = _state.update { it.copy(open = false) }

    fun reload() = _state.update {
        it.copy(
            config = configStore.loadConfig(),
            deviceId = configStore.deviceId,
            lastRev = configStore.lastRev,
            lastSyncAt = configStore.lastSyncAt,
        )
    }

    fun setNotes(enabled: Boolean) = updateConfig { it.copy(syncNotes = enabled) }

    fun setWorkflows(enabled: Boolean) = updateConfig { it.copy(syncWorkflows = enabled) }

    fun setChat(enabled: Boolean) = updateConfig { it.copy(syncChat = enabled) }

    fun setModels(enabled: Boolean) = updateConfig { it.copy(syncModels = enabled) }

    fun setTokens(enabled: Boolean) = updateConfig { it.copy(syncTokens = enabled) }

    fun setHost(value: String) = updateConfig { it.copy(host = value.trim()) }

    fun setPort(value: String) {
        val port = value.filter { it.isDigit() }.take(5).toIntOrNull() ?: return
        updateConfig { it.copy(port = port) }
    }

    fun setToken(value: String) = updateConfig { it.copy(token = value.trim()) }

    fun setDeviceId(value: String) {
        configStore.deviceId = value
        _state.update { it.copy(deviceId = configStore.deviceId) }
    }

    private fun updateConfig(block: (SyncConfig) -> SyncConfig) {
        val config = block(configStore.loadConfig())
        configStore.saveConfig(config)
        _state.update { it.copy(config = config) }
    }

    fun syncNow() {
        if (!_state.value.syncing) runAction { repository.syncNow() }
    }

    /** 从云端合并恢复：保留本机数据，仅用云端较新的记录覆盖。 */
    fun restoreMerge() {
        if (!_state.value.syncing) runAction {
            repository.restoreFromCloud(mergeLocal = true)
        }
    }

    /** 应用启动后自动同步一次，之后每 3 分钟拉取一次；未配置同步时静默跳过。 */
    fun startAutoSync() {
        if (!autoSync || autoStarted) return
        autoStarted = true
        scope.launch {
            delay(AUTO_SYNC_STARTUP_DELAY_MS)
            while (isActive) {
                val config = configStore.loadConfig()
                if (config.enabled && config.isValid && !_state.value.syncing) syncNow()
                delay(AUTO_SYNC_INTERVAL_MS)
            }
        }
    }

    private fun runAction(block: suspend () -> SyncResult) {
        if (_state.value.syncing) return
        _state.update { it.copy(syncing = true, result = "正在同步 …") }
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { block() }.getOrElse { SyncResult.Error(it.message ?: it.javaClass.simpleName) }
            }
            withContext(Dispatchers.IO) { store.reload() }
            afterSync()
            _state.update {
                it.copy(
                    syncing = false,
                    result = describe(result),
                    lastResult = result,
                    agent = (result as? SyncResult.Success)?.agentInfo ?: it.agent,
                    lastRev = configStore.lastRev,
                    lastSyncAt = configStore.lastSyncAt,
                    config = configStore.loadConfig(),
                )
            }
        }
    }

    companion object {
        private const val AUTO_SYNC_STARTUP_DELAY_MS = 1_500L
        private const val AUTO_SYNC_INTERVAL_MS = 3L * 60 * 1000

        fun describe(result: SyncResult): String = when (result) {
            SyncResult.Disabled -> "未启用同步：请至少开启一类同步并填写服务器地址"
            is SyncResult.Success ->
                "同步成功：上传 ${result.pushed}，下载 ${result.pulled}，删除 ${result.deleted}（服务端协议 v${result.serverSchemaVersion}）"

            is SyncResult.ServerOutdated ->
                "服务端协议 v${result.serverVersion} 低于本端 v${result.clientVersion}，已拒绝同步，请升级服务端"

            is SyncResult.Error -> "同步失败：${result.message}"
        }
    }
}
