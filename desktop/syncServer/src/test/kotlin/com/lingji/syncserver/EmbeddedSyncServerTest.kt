package com.lingji.syncserver

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.ServerSocket
import kotlin.test.assertTrue

/** 内嵌服务端口被占用时必须返回 Failed（由桌面端提示并回退），而不是抛异常拖垮客户端。 */
class EmbeddedSyncServerTest {

    @TempDir
    lateinit var tmp: File

    @Test
    fun `occupied port yields Failed without throwing`() {
        ServerSocket(0).use { socket ->
            val server = EmbeddedSyncServer(dataDir = File(tmp, "data"), port = socket.localPort)
            val result = server.start()
            assertTrue(result is EmbeddedSyncServer.StartResult.Failed, "expected Failed, got $result")
            assertTrue(result.portInUse, "should be classified as port in use: ${result.message}")
            server.stop()
        }
    }
}
