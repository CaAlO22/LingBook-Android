package com.lingji.core.sync

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncRepositoryTest {

    private fun configStore(
        notes: Boolean = true,
        models: Boolean = false,
        tokens: Boolean = false
    ): InMemorySyncConfigStore = InMemorySyncConfigStore(
        config = SyncConfig(
            syncNotes = notes,
            syncModels = models,
            syncTokens = tokens,
            host = "127.0.0.1",
            port = 8765,
            token = "t"
        )
    )

    private class FakeTransport(
        var serverVersion: Int = SyncProtocol.SCHEMA_VERSION,
        var response: (JsonObject) -> JsonObject = { JsonObject().apply { addProperty("rev", 0) } }
    ) : SyncTransport {
        val payloads = mutableListOf<JsonObject>()
        var syncCalls = 0

        override fun serverInfo(baseUrl: String, token: String) =
            SyncServerInfo(serverTime = 1L, schemaVersion = serverVersion)

        override fun sync(baseUrl: String, token: String, payload: JsonObject): JsonObject {
            syncCalls++
            payloads += payload
            return response(payload)
        }

        override fun resetCloud(baseUrl: String, token: String, deviceId: String, tables: List<String>) = 0L
    }

    private fun row(table: String, id: String, updatedAt: Long, json: String = """{"id":"$id"}"""): SyncRow =
        SyncRow(table = table, id = id, updatedAt = updatedAt, json = json)

    @Test
    fun `server outdated blocks push and keeps watermarks`() = runBlocking {
        val store = InMemorySyncLocalStore().apply {
            putRow(row(SyncRepository.TBL_SUBJECTS, "s1", 100))
        }
        val cfg = configStore().apply { watermarkNotes = 50 }
        val api = FakeTransport(serverVersion = 3)
        val repo = SyncRepository(cfg, api, store)

        val result = repo.syncNow()

        assertTrue(result is SyncResult.ServerOutdated)
        assertEquals(3, (result as SyncResult.ServerOutdated).serverVersion)
        assertEquals(0, api.syncCalls)
        assertEquals(50, cfg.watermarkNotes)
    }

    @Test
    fun `successful sync advances watermarks from pushed and pulled rows`() = runBlocking {
        val store = InMemorySyncLocalStore().apply {
            putRow(row(SyncRepository.TBL_SUBJECTS, "s1", 100))
        }
        val cfg = configStore()
        val api = FakeTransport().apply {
            response = {
                JsonObject().apply {
                    addProperty("rev", 7L)
                    add("changes", JsonObject().apply {
                        add(SyncRepository.TBL_SUBJECTS, JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("id", "remote")
                                addProperty("updatedAt", 200L)
                            })
                        })
                    })
                }
            }
        }
        val repo = SyncRepository(cfg, api, store)

        val result = repo.syncNow()

        assertTrue(result is SyncResult.Success)
        assertEquals(1, (result as SyncResult.Success).pushed)
        assertEquals(1, result.pulled)
        assertEquals(7L, cfg.lastRev)
        assertEquals(200L, cfg.watermarkNotes) // 远端时间戳计入，防回声
        assertEquals(1, api.payloads.size)
        assertEquals(1, api.payloads[0].getAsJsonObject("changes")
            .getAsJsonArray(SyncRepository.TBL_SUBJECTS).size())
    }

    @Test
    fun `second round after success sends empty changes`() = runBlocking {
        val store = InMemorySyncLocalStore().apply {
            putRow(row(SyncRepository.TBL_SUBJECTS, "s1", 100))
        }
        val cfg = configStore()
        val api = FakeTransport().apply {
            response = { JsonObject().apply { addProperty("rev", 1L) } }
        }
        val repo = SyncRepository(cfg, api, store)

        repo.syncNow()
        repo.syncNow()

        val second = api.payloads[1]
        assertEquals(1L, second.get("lastRev").asLong)
        assertEquals(0, second.getAsJsonObject("changes").entrySet().size)
        assertEquals(0, second.getAsJsonArray("tombstones").size())
    }

    @Test
    fun `failure does not advance watermark or rev`() = runBlocking {
        val store = InMemorySyncLocalStore().apply {
            putRow(row(SyncRepository.TBL_SUBJECTS, "s1", 100))
        }
        val cfg = configStore()
        val api = FakeTransport().apply {
            response = { throw IllegalStateException("network down") }
        }
        val repo = SyncRepository(cfg, api, store)

        val result = repo.syncNow()

        assertTrue(result is SyncResult.Error)
        assertEquals(0L, cfg.watermarkNotes)
        assertEquals(0L, cfg.lastRev)
    }

    @Test
    fun `tombstones are pushed and remote tombstones delete local rows`() = runBlocking {
        val store = InMemorySyncLocalStore().apply {
            putRow(row(SyncRepository.TBL_FRAGMENTS, "keep", 10))
            putTombstone(SyncTombstone(SyncRepository.TBL_SUBJECTS, "dead", 300))
        }
        val cfg = configStore().apply { watermarkNotes = 0 }
        val api = FakeTransport().apply {
            response = {
                JsonObject().apply {
                    addProperty("rev", 2L)
                    add("tombstones", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("tbl", SyncRepository.TBL_FRAGMENTS)
                            addProperty("id", "keep")
                            addProperty("deletedAt", 400L)
                        })
                    })
                }
            }
        }
        val repo = SyncRepository(cfg, api, store)

        val result = repo.syncNow() as SyncResult.Success

        val payload = api.payloads[0].getAsJsonArray("tombstones")
        assertEquals(1, payload.size())
        assertEquals("dead", payload[0].asJsonObject.get("id").asString)
        assertEquals(1, result.deleted)
        assertTrue(store.rows(SyncRepository.TBL_FRAGMENTS).isEmpty())
        assertEquals(400L, cfg.watermarkNotes)
    }

    @Test
    fun `merge restore only overwrites newer local rows`() = runBlocking {
        val store = InMemorySyncLocalStore().apply {
            putRow(row(SyncRepository.TBL_SUBJECTS, "local-new", 500))
            putRow(row(SyncRepository.TBL_SUBJECTS, "local-old", 100))
        }
        val cfg = configStore()
        val api = FakeTransport().apply {
            response = {
                JsonObject().apply {
                    addProperty("rev", 3L)
                    add("changes", JsonObject().apply {
                        add(SyncRepository.TBL_SUBJECTS, JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("id", "local-new")
                                addProperty("updatedAt", 200L)
                            })
                            add(JsonObject().apply {
                                addProperty("id", "local-old")
                                addProperty("updatedAt", 300L)
                            })
                        })
                    })
                }
            }
        }
        val repo = SyncRepository(cfg, api, store)

        repo.restoreFromCloud(mergeLocal = true)

        val rows = store.rows(SyncRepository.TBL_SUBJECTS).associateBy { it.id }
        assertEquals(500L, rows["local-new"]?.updatedAt) // 本地更新，不被覆盖
        assertEquals(300L, rows["local-old"]?.updatedAt) // 云端更新，已覆盖
    }

    @Test
    fun `overwrite cloud resets watermark to -1 then pushes everything`() = runBlocking {
        val store = InMemorySyncLocalStore().apply {
            putRow(row(SyncRepository.TBL_SUBJECTS, "s1", 100))
        }
        val cfg = configStore().apply {
            watermarkNotes = 999
            lastRev = 9
        }
        val api = FakeTransport().apply {
            response = { JsonObject().apply { addProperty("rev", 12L) } }
        }
        val repo = SyncRepository(cfg, api, store)

        val result = repo.overwriteCloud()

        assertTrue(result is SyncResult.Success)
        // reset 后水位线归零 (-1)，本轮推送把 s1 带上；随后按推送时间戳推进
        assertEquals(100L, cfg.watermarkNotes)
        assertEquals(12L, cfg.lastRev)
        assertEquals(1, api.payloads.size)
        assertFalse(
            api.payloads[0].getAsJsonObject("changes").keySet().isEmpty()
        )
    }
}
