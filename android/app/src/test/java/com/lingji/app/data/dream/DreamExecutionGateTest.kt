package com.lingji.app.data.dream

import com.google.gson.JsonObject
import com.lingji.app.data.db.entities.DreamStateEntity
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

    @Test fun offlineOutdatedOrMissingLeaseFallsBackToLocalButOtherOwnerStillSkips() = runBlocking {
        coEvery { sync.syncNow(any()) } returnsMany listOf(
            SyncResult.Error("offline"), SyncResult.ServerOutdated(6),
            SyncResult.Success(0, 0, 0), SyncResult.Success(0, 0, 0, agent = lease(false))
        )
        repeat(3) { assertEquals(true, runModel()) }
        assertEquals(false, runModel())
        assertEquals(3, calls)
        coVerify(exactly = 0) { api.command(any(), any(), any(), any()) }
    }

    @Test fun fallbackTicketAllowsLocalWriteWhileSharedSyncConfigured() = runBlocking {
        coEvery { sync.syncNow(any()) } returns SyncResult.Error("offline")
        var fallback = false
        val result = gate.execute({ false }) { ticket ->
            fallback = ticket.shared
            ticket.ensureCurrent()
            true
        }
        assertEquals(true, result)
        assertEquals(false, fallback)
    }

    @Test fun restoringCheckpointKeepsNewerLocalProgress() {
        val remote = DreamStateEntity(
            watermark = 100, lastDreamAt = 100, quotaDate = "2026-12-18", chatQuota = 2,
            chatUsed = 1, lastImportanceAt = 100, lastDailyAt = 100, lastDeepSleepAt = 0
        )
        val local = remote.copy(
            watermark = 300, lastDreamAt = 300, quotaDate = "2026-12-30", chatQuota = 2,
            chatUsed = 1, lastImportanceAt = 250, lastDailyAt = 300, lastDeepSleepAt = 200
        )
        assertEquals(
            DreamStateEntity(
                id = 1, watermark = 300, lastDreamAt = 300, quotaDate = "2026-12-30",
                chatQuota = 2, chatUsed = 1, lastImportanceAt = 250, lastDailyAt = 300,
                lastDeepSleepAt = 200
            ),
            DreamExecutionGate.mergeState(remote, local)
        )
        assertEquals(remote, DreamExecutionGate.mergeState(remote, null))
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
