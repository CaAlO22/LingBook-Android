package com.lingji.desktop.sync

import com.lingji.core.sync.SyncApi
import com.lingji.core.sync.SyncApiException
import com.lingji.core.sync.SyncConfig
import com.lingji.desktop.data.db.LingjiDesktopDb
import com.lingji.desktop.data.sync.DesktopServerConfigStore
import com.lingji.desktop.data.sync.DesktopSyncConfigStore
import com.lingji.desktop.data.sync.EmbeddedServerConfig
import com.lingji.desktop.ui.EmbeddedServerController
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 信息岛：内嵌同步服务的监听范围与设置持久化。
 *
 * 局域网监听（0.0.0.0）必须真的能被本机其它网卡地址访问到，否则手机填了地址也连不上；
 * 本机客户端则始终走回环，并跟随内嵌服务的端口和令牌。
 */
class EmbeddedServerControllerTest {

    @TempDir
    lateinit var tmp: File

    private fun controller(db: LingjiDesktopDb, config: EmbeddedServerConfig): EmbeddedServerController {
        val serverConfig = DesktopServerConfigStore(db).apply { save(config) }
        return EmbeddedServerController(File(tmp, "server"), serverConfig, DesktopSyncConfigStore(db))
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    @Test
    fun `lan server answers on every local address and requires its token`() {
        val port = freePort()
        val db = LingjiDesktopDb(File(tmp, "client/lingji.db"))
        val server = controller(db, EmbeddedServerConfig(lan = true, port = port, token = "lan-token"))
        try {
            server.start()
            val state = server.state.value
            assertTrue(state.running, state.message)
            assertTrue(state.message.contains("0.0.0.0:$port"), state.message)

            val api = SyncApi()
            assertTrue(api.ping("http://127.0.0.1:$port", "lan-token") > 0)
            val lan = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull()
            if (lan != null) {
                // 只有真的绑在 0.0.0.0 上，非回环网卡地址才会响应
                assertTrue(api.ping("http://${lan.hostAddress}:$port", "lan-token") > 0, "局域网地址应可访问")
            }
            val denied = assertFailsWith<SyncApiException> { api.ping("http://127.0.0.1:$port", "") }
            assertEquals(401, denied.statusCode)

            // 首次启动：客户端默认指向内嵌服务（回环地址 + 同一端口 + 同一令牌）
            val client = DesktopSyncConfigStore(db).loadConfig()
            assertEquals("127.0.0.1", client.host)
            assertEquals(port, client.port)
            assertEquals("lan-token", client.token)
        } finally {
            server.stop()
            db.close()
        }
    }

    @Test
    fun `server settings persist and changing the port restarts the service`() {
        val first = freePort()
        val second = freePort()
        val db = LingjiDesktopDb(File(tmp, "client/lingji.db"))
        val server = controller(db, EmbeddedServerConfig(port = first))
        try {
            server.start()
            assertTrue(server.state.value.running)
            assertTrue(SyncApi().ping("http://127.0.0.1:$first", "") > 0)

            server.apply(EmbeddedServerConfig(lan = true, port = second, token = ""))
            assertTrue(server.state.value.running, server.state.value.message)
            assertTrue(SyncApi().ping("http://127.0.0.1:$second", "") > 0)
            assertFailsWith<Exception> { SyncApi().ping("http://127.0.0.1:$first", "") }

            val saved = DesktopServerConfigStore(db).load()
            assertTrue(saved.lan)
            assertEquals(second, saved.port)
            val client = DesktopSyncConfigStore(db).loadConfig()
            assertEquals("127.0.0.1", client.host)
            assertEquals(second, client.port)

            server.setEnabled(false)
            assertFalse(server.state.value.running)
            assertFalse(DesktopServerConfigStore(db).load().enabled)
        } finally {
            server.stop()
            db.close()
        }
    }

    @Test
    fun `client pointing at another server keeps its own address and token`() {
        val port = freePort()
        val db = LingjiDesktopDb(File(tmp, "client/lingji.db"))
        val external = SyncConfig(
            syncNotes = true, syncWorkflows = false, syncChat = false,
            syncModels = false, syncTokens = false,
            host = "192.168.1.10", port = 9999, token = "external",
        )
        DesktopSyncConfigStore(db).saveConfig(external)
        val server = controller(db, EmbeddedServerConfig(port = port))
        try {
            server.start()
            val client = DesktopSyncConfigStore(db).loadConfig()
            assertEquals("192.168.1.10", client.host)
            assertEquals(9999, client.port)
            assertEquals("external", client.token)
        } finally {
            server.stop()
            db.close()
        }
    }
}
