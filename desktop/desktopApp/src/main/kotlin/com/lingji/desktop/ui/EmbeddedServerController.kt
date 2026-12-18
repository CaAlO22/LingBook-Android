package com.lingji.desktop.ui

import com.lingji.desktop.data.sync.DesktopServerConfigStore
import com.lingji.desktop.data.sync.DesktopSyncConfigStore
import com.lingji.desktop.data.sync.EmbeddedServerConfig
import com.lingji.syncserver.EmbeddedSyncServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 信息岛：内嵌同步服务的设置与启停。
 *
 * 服务只在本进程内运行：改监听范围、端口或令牌后先停掉旧实例，再按新配置重启。
 * 本机客户端仍指向内嵌服务时，一并把它的端口和令牌对齐到新配置。
 */
class EmbeddedServerController(
    private val dataDir: File,
    private val configStore: DesktopServerConfigStore,
    private val syncConfigStore: DesktopSyncConfigStore,
    initial: EmbeddedServerConfig = configStore.load(),
) {

    data class UiState(
        val config: EmbeddedServerConfig,
        val running: Boolean = false,
        val message: String = "内嵌同步服务尚未启动。",
        val addresses: List<String> = emptyList(),
    )

    private val _state = MutableStateFlow(UiState(config = initial))
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var server: EmbeddedSyncServer? = null

    /** 按当前配置启动；已经在运行时不做任何事。 */
    fun start() = start(_state.value.config)

    /** 停止服务并释放同步库连接。 */
    fun stop() {
        server?.stop()
        server = null
        _state.update { it.copy(running = false, addresses = emptyList(), message = "内嵌同步服务已停止。") }
    }

    /** 保存设置并按新配置重启；启动失败时服务保持停止，原因写在 [UiState.message]。 */
    fun apply(config: EmbeddedServerConfig) {
        val previous = _state.value.config
        server?.stop()
        server = null
        configStore.save(config)
        _state.update { UiState(config = config) }
        start(previous)
    }

    fun setEnabled(enabled: Boolean) = apply(_state.value.config.copy(enabled = enabled))

    private fun start(previous: EmbeddedServerConfig) {
        if (server != null) return
        val config = _state.value.config
        if (!config.enabled) {
            _state.update { it.copy(running = false, addresses = emptyList(), message = "内嵌同步服务已关闭。") }
            return
        }
        val created = EmbeddedSyncServer(
            dataDir = dataDir,
            port = config.port,
            token = config.token.ifBlank { null },
            host = config.host,
        )
        when (val result = created.start()) {
            is EmbeddedSyncServer.StartResult.Started -> {
                server = created
                _state.update {
                    it.copy(
                        running = true,
                        message = "已启动：监听 ${config.host}:${config.port}（协议 v${result.schemaVersion}）",
                        addresses = if (config.lan) lanAddresses(config.port) else emptyList(),
                    )
                }
                alignClient(previous, config)
            }
            is EmbeddedSyncServer.StartResult.Failed -> _state.update {
                it.copy(
                    running = false,
                    addresses = emptyList(),
                    message = (if (result.portInUse) "端口 ${config.port} 已被占用：" else "启动失败：") + result.message,
                )
            }
        }
    }

    /** 客户端仍指向内嵌服务时，把端口和令牌一并对齐，否则本机同步会连不上自己的服务。 */
    private fun alignClient(previous: EmbeddedServerConfig, next: EmbeddedServerConfig) {
        val client = syncConfigStore.loadConfig()
        val targetsEmbedded = !syncConfigStore.hasConfiguredServer() ||
            (client.host.isLoopbackHost() && client.port == previous.port)
        if (!targetsEmbedded) return
        syncConfigStore.saveConfig(client.copy(host = next.clientHost, port = next.port, token = next.token))
    }

    private fun String.isLoopbackHost(): Boolean = this == "127.0.0.1" || this == "localhost" || this == "::1"

    /** 局域网监听时可填给其他设备的地址；只取已启用的非回环 IPv4 网卡。 */
    private fun lanAddresses(port: Int): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { "http://${it.hostAddress}:$port" }
            .distinct()
    }.getOrDefault(emptyList())
}
