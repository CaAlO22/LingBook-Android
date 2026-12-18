package com.lingji.app.data.dream

import com.google.gson.JsonObject
import com.lingji.app.data.sync.AgentLeaseClient
import com.lingji.app.data.sync.SyncConfig
import com.lingji.app.data.sync.SyncConfigStore
import com.lingji.app.data.sync.SyncRepository
import com.lingji.app.data.sync.SyncResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class DreamExecutionGateTest {
    private val api = mockk<AgentLeaseClient>(relaxed = true)
    private val config = mockk<SyncConfigStore>()
    private val sync = mockk<SyncRepository>()
    private val gate = DreamExecutionGate(mockk(), config, sync, mockk(), api)
    private var target = SyncConfig(true, false, false, false, false, "localhost", 8765, "")
    private var now = 100L
    private var calls = 0

    init {
        every { config.loadConfig() } answers { target }
        every { config.allowAgent } returns true
        every { api.elapsedNow() } answers { now }
        every { api.request(any()) } answers { JsonObject().apply { addProperty("op", firstArg<String>()) } }
        coEvery { api.eligible() } returns true
    }

    private fun lease(active: Boolean) = JsonObject().apply {
        addProperty("active", active)
        addProperty("serverTime", 1000000L)
        addProperty("until", 1600000L)
        addProperty("epoch", 8)
    }

    private suspend fun runModel() = gate.execute({ false }) { ticket ->
        ticket.beforeModel()
        calls++
        true
    }

    @Test fun offlineOutdatedMissingAndPassiveCannotStartAModel() = runBlocking {
        coEvery { sync.syncNow(any()) } returnsMany listOf(
            SyncResult.Error("offline"), SyncResult.ServerOutdated(6),
            SyncResult.Success(0, 0, 0), SyncResult.Success(0, 0, 0, agent = lease(false))
        )
        repeat(4) { assertEquals(false, runModel()) }
        assertEquals(0, calls)
    }

    @Test fun localOrModelsOnlyKeepsWorkingWithoutServer() = runBlocking {
        target = target.copy(syncNotes = false)
        assertEquals(true, runModel())
        target = target.copy(syncModels = true)
        assertEquals(true, runModel())
        assertEquals(2, calls)
        coVerify(exactly = 0) { sync.syncNow(any()) }
    }

    @Test fun manualTransferBlocksTheRepairRequest() = runBlocking {
        coEvery { sync.syncNow(any()) } returns SyncResult.Success(0, 0, 0, agent = lease(true))
        coEvery { api.command(any(), any(), any(), any()) } returnsMany listOf(lease(true), lease(false))
        val completed = gate.execute({ false }) { ticket ->
            repeat(2) {
                ticket.beforeModel()
                calls++
            }
            true
        }
        assertEquals(false, completed)
        assertEquals(1, calls)
    }

    @Test fun deadlineUsesElapsedTimeAndExpiredOutputIsNotWritten() = runBlocking {
        coEvery { sync.syncNow(any()) } returns SyncResult.Success(0, 0, 0, agent = lease(true))
        val result = gate.execute({ false }) { ticket ->
            now += 600_000L
            ticket.ensureCurrent()
            true
        }
        assertEquals(false, result)
    }
}
