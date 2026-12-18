package com.lingji.syncserver

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.ktor.server.engine.EmbeddedServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest

/**
 * 与 `server/test_workflow_sync.py` 逐条对应的交叉合约测试：
 * 同一组用例、同一组断言，跑在 Kotlin/Ktor 实现上。
 */
class SyncServerContractTest {

    private lateinit var tmp: File
    private lateinit var store: SyncStore
    private lateinit var engine: EmbeddedServer<*, *>
    private var port: Int = 0

    private val baseUrl: String get() = "http://127.0.0.1:$port"

    @BeforeEach
    fun setUp() {
        tmp = Files.createTempDirectory("lingji-sync-test").toFile()
        port = ServerSocket(0).use { it.localPort }
        store = SyncStore(File(tmp, "sync.db"), File(tmp, "assets"))
        engine = buildSyncServer(store, null, "127.0.0.1", port)
        engine.start(wait = false)
        waitReady()
    }

    @AfterEach
    fun tearDown() {
        runCatching { engine.stop(0, 1000) }
        runCatching { store.close() }
        runCatching { tmp.deleteRecursively() }
    }

    private fun waitReady() {
        repeat(50) {
            runCatching {
                val (status, _) = request("GET", "/api/ping", null)
                if (status == 200) return
            }
            Thread.sleep(100)
        }
        error("server did not start")
    }

    // ── HTTP 工具 ──

    private fun request(
        method: String,
        path: String,
        body: ByteArray?,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, ByteArray> {
        val conn = URI(baseUrl + path).toURL().openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 5000
        conn.readTimeout = 60000
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (body != null) {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
        }
        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        conn.disconnect()
        return status to bytes
    }

    private fun json(method: String, path: String, payload: Any?): Pair<Int, JsonObject> {
        val body = payload?.let { gson().toJson(it).toByteArray(Charsets.UTF_8) }
        val (status, bytes) = request(
            method, path, body,
            if (body != null) mapOf("Content-Type" to "application/json") else emptyMap(),
        )
        val text = bytes.toString(Charsets.UTF_8)
        return status to (runCatching { JsonParser.parseString(text).asJsonObject }.getOrElse { JsonObject() })
    }

    private fun sync(payload: JsonObject): JsonObject {
        val (status, body) = json("POST", "/api/sync", payload)
        assertEquals(200, status, body.toString())
        return body
    }

    private fun gson() = com.google.gson.Gson()

    private fun workflow(wid: String = "w1", ts: Long = 1000) = JsonObject().apply {
        addProperty("id", wid); addProperty("name", "签到"); addProperty("description", "")
        addProperty("createdAt", ts); addProperty("updatedAt", ts)
    }

    private fun node(wid: String = "w1", nid: String = "n1", ts: Long = 1000) = JsonObject().apply {
        addProperty("id", nid); addProperty("workflowId", wid); addProperty("orderIndex", 0)
        addProperty("name", "开始"); addProperty("markdown", "#描述\n![图](lingji://img/a.png)")
        addProperty("createdAt", ts); addProperty("updatedAt", ts)
    }

    private fun asset(wid: String = "w1", name: String = "a.png", ts: Long = 1000) = JsonObject().apply {
        addProperty("id", "$wid/$name"); addProperty("workflowId", wid); addProperty("name", name)
        addProperty("updatedAt", ts); addProperty("base64", "AQID"); addProperty("mime", "image/png")
    }

    private fun payloadForSize(size: Int): ByteArray {
        val pattern = ByteArray(256) { it.toByte() }
        val out = ByteArray(size)
        var i = 0
        while (i < size) {
            val take = minOf(pattern.size, size - i)
            System.arraycopy(pattern, 0, out, i, take)
            i += take
        }
        return out
    }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun assetInit(assetId: String, sha: String, size: Long): Pair<Int, JsonObject> =
        json("POST", "/api/asset/init", mapOf("assetId" to assetId, "sha256" to sha, "size" to size))

    private fun assetChunk(uploadId: String, index: Int, data: ByteArray): Pair<Int, JsonObject> {
        val (status, bytes) = request(
            "PUT", "/api/asset/chunk?uploadId=$uploadId&index=$index", data,
            mapOf("Content-Type" to "application/octet-stream"),
        )
        return status to (runCatching { JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject }
            .getOrElse { JsonObject() })
    }

    private fun assetComplete(uploadId: String): Pair<Int, JsonObject> =
        json("POST", "/api/asset/complete", mapOf("uploadId" to uploadId))

    private fun assetDownload(assetId: String, offset: Long? = null, length: Long? = null): Pair<Int, ByteArray> {
        val query = if (offset != null) "?id=$assetId&offset=$offset&length=$length" else "?id=$assetId"
        return request("GET", "/api/asset$query", null)
    }

    private fun uploadAsset(assetId: String, data: ByteArray, corruptIndex: Int? = null): JsonObject {
        val sha = sha256(data)
        val (status, plan) = assetInit(assetId, sha, data.size.toLong())
        assertEquals(200, status, plan.toString())
        val chunkSize = plan.get("chunkSize").asInt
        plan.getAsJsonArray("missing").forEach { element ->
            val index = element.asInt
            var chunk = data.copyOfRange(
                index * chunkSize,
                minOf((index + 1) * chunkSize, data.size),
            )
            if (index == corruptIndex) chunk[0] = (chunk[0].toInt() xor 0xFF).toByte()
            assetChunk(plan.get("uploadId").asString, index, chunk)
        }
        return plan
    }

    private fun counts(): Map<String, Int> {
        val overview = store.adminOverview()
        return overview.getAsJsonArray("tables").associate {
            val obj = it.asJsonObject
            obj.get("tbl").asString to obj.get("entities").asInt
        }
    }

    // ── 用例（对应 Python 同名测试）──

    @Test
    fun leaseFencesLateCommitsAndTransfersProgress() {
        fun request(who: String, op: String, ticket: JsonObject? = null): JsonObject = JsonObject().apply {
            addProperty("deviceId", "shared")
            addProperty("schemaVersion", 7)
            add("agent", JsonObject().apply {
                addProperty("op", op)
                addProperty("instance", who)
                if (ticket != null) {
                    add("epoch", ticket["epoch"])
                    add("seq", ticket["seq"])
                    add("checkpoint", JsonObject().apply {
                        addProperty("lightRev", 0)
                        addProperty("dailyDate", "2026-12-14")
                    })
                }
            })
            if (ticket != null) add("changes", JsonObject().apply {
                add("agent_memories", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("id", "memory-$who")
                        addProperty("updatedAt", 123)
                    })
                })
            })
        }
        fun agent(who: String, op: String) = sync(request(who, op)).getAsJsonObject("agent")
        val first = agent("one", "begin")
        assertTrue(first["active"].asBoolean)
        assertFalse(agent("two", "begin")["active"].asBoolean)
        assertTrue(agent("one", "acquire")["active"].asBoolean)
        val commit = request("one", "commit", first)
        assertTrue(sync(commit)["agent"].asJsonObject["committed"].asBoolean)
        assertEquals(412, json("POST", "/api/sync", commit).first)
        val late = agent("one", "begin")
        assertTrue(agent("two", "take")["active"].asBoolean)
        assertEquals(412, json("POST", "/api/sync", request("one", "commit", late)).first)
        val b = sync(request("two", "begin"))
        assertEquals(1, b["rev"].asInt)
        assertEquals("2026-12-14", b["agent"].asJsonObject["checkpoint"].asJsonObject["dailyDate"].asString)
        assertEquals(1, b["changes"].asJsonObject["agent_memories"].asJsonArray.size())
        agent("two", "release")
        assertTrue(agent("one", "acquire")["active"].asBoolean)
    }

    @Test
    fun leaseSurvivesRestartAndExpiresExactlyAtDeadline() {
        var time = 1000L
        val file = File(tmp, "restart.db")
        fun open() = SyncStore(file, File(tmp, "restart-assets")) { time }
        fun acquire(db: SyncStore, name: String) = db.sync("same", 0L, null, null, 7, JsonObject().apply {
            addProperty("op", "acquire")
            addProperty("instance", name)
        })["agent"].asJsonObject
        val before = open()
        val start = try { acquire(before, "first") } finally { before.close() }
        val after = open()
        try {
            time = start["until"].asLong - 1
            assertFalse(acquire(after, "second")["active"].asBoolean)
            time++
            val next = acquire(after, "second")
            assertTrue(next["active"].asBoolean)
            assertTrue(next["epoch"].asLong > start["epoch"].asLong)
        } finally {
            after.close()
        }
    }

    @Test
    fun pingReportsSchemaV7() {
        val (status, body) = json("GET", "/api/ping", null)
        assertEquals(200, status)
        assertEquals(7, body.get("schemaVersion").asInt)
        assertEquals(7, SyncContract.SCHEMA_VERSION)
    }

    @Test
    fun workflowTablesInWhitelist() {
        listOf("agent_workflows", "workflow_nodes", "workflow_assets").forEach {
            assertTrue(SyncContract.TABLES.containsKey(it), it)
        }
    }

    @Test
    fun roundtripAndIdempotent() {
        val deviceA = JsonObject().apply {
            addProperty("deviceId", "A"); addProperty("schemaVersion", 5); addProperty("lastRev", 0)
            add("changes", JsonObject().apply {
                add("agent_workflows", JsonArray().apply { add(workflow()) })
                add("workflow_nodes", JsonArray().apply { add(node()) })
                add("workflow_assets", JsonArray().apply { add(asset()) })
            })
            add("tombstones", JsonArray())
        }
        val first = sync(deviceA)

        val (status, pulled) = json("POST", "/api/sync", JsonObject().apply {
            addProperty("deviceId", "B"); addProperty("schemaVersion", 5); addProperty("lastRev", 0)
            add("changes", JsonObject()); add("tombstones", JsonArray())
        })
        assertEquals(200, status)
        val changes = pulled.getAsJsonObject("changes")
        assertEquals("w1", changes.getAsJsonArray("agent_workflows")[0].asJsonObject.get("id").asString)
        assertEquals("n1", changes.getAsJsonArray("workflow_nodes")[0].asJsonObject.get("id").asString)
        assertEquals("w1/a.png", changes.getAsJsonArray("workflow_assets")[0].asJsonObject.get("id").asString)
        assertEquals("AQID", changes.getAsJsonArray("workflow_assets")[0].asJsonObject.get("base64").asString)

        sync(deviceA)
        val counts = counts()
        assertEquals(1, counts["agent_workflows"])
        assertEquals(1, counts["workflow_nodes"])
        assertEquals(1, counts["workflow_assets"])
        assertTrue(first.get("rev").asLong >= 3)
    }

    @Test
    fun tombstoneDeletesWorkflowAndBlocksStaleResurrect() {
        sync(JsonObject().apply {
            addProperty("deviceId", "A"); addProperty("schemaVersion", 5); addProperty("lastRev", 0)
            add("changes", JsonObject().apply {
                add("agent_workflows", JsonArray().apply { add(workflow(ts = 1000)) })
            })
            add("tombstones", JsonArray())
        })
        sync(JsonObject().apply {
            addProperty("deviceId", "B"); addProperty("schemaVersion", 5); addProperty("lastRev", 0)
            add("changes", JsonObject())
            add("tombstones", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("tbl", "agent_workflows"); addProperty("id", "w1"); addProperty("deletedAt", 2000)
                })
            })
        })
        assertEquals(0, counts()["agent_workflows"])

        val (status, pulled) = json("POST", "/api/sync", JsonObject().apply {
            addProperty("deviceId", "A"); addProperty("schemaVersion", 5); addProperty("lastRev", 0)
            add("changes", JsonObject()); add("tombstones", JsonArray())
        })
        assertEquals(200, status)
        assertTrue(pulled.getAsJsonArray("tombstones").any { it.asJsonObject.get("id").asString == "w1" })

        sync(JsonObject().apply {
            addProperty("deviceId", "A"); addProperty("schemaVersion", 5); addProperty("lastRev", 0)
            add("changes", JsonObject().apply {
                add("agent_workflows", JsonArray().apply { add(workflow(ts = 1500)) })
            })
            add("tombstones", JsonArray())
        })
        assertTrue(store.adminEntities("agent_workflows", "", 50, 0).getAsJsonArray("rows").isEmpty)
    }

    @Test
    fun resetOnlyClearsRequestedWorkflowTable() {
        sync(JsonObject().apply {
            addProperty("deviceId", "A"); addProperty("schemaVersion", 5); addProperty("lastRev", 0)
            add("changes", JsonObject().apply {
                add("agent_workflows", JsonArray().apply { add(workflow()) })
                add("workflow_nodes", JsonArray().apply { add(node()) })
            })
            add("tombstones", JsonArray())
        })
        val (status, body) = json("POST", "/api/sync/reset", JsonObject().apply {
            addProperty("deviceId", "A"); addProperty("schemaVersion", 5)
            add("tables", JsonArray().apply { add("agent_workflows") })
        })
        assertEquals(200, status)
        assertEquals("agent_workflows", body.getAsJsonArray("tables")[0].asString)
        val counts = counts()
        assertEquals(0, counts["agent_workflows"])
        assertEquals(1, counts["workflow_nodes"])
    }

    @Test
    fun oldClientSchemaAcceptedAndUnknownTableDropped() {
        val (status, body) = json("POST", "/api/sync", JsonObject().apply {
            addProperty("deviceId", "OLD"); addProperty("schemaVersion", 4); addProperty("lastRev", 0)
            add("changes", JsonObject().apply {
                add("not_a_table", JsonArray().apply {
                    add(JsonObject().apply { addProperty("id", "x"); addProperty("updatedAt", 1) })
                })
            })
            add("tombstones", JsonArray())
        })
        assertEquals(200, status)
        assertEquals(7, body.get("schemaVersion").asInt)
        assertFalse(body.getAsJsonObject("changes").has("not_a_table"))
    }

    @Test
    fun newClientAgainstOldServerRejectedWith409() {
        val (status, body) = json("POST", "/api/sync", JsonObject().apply {
            addProperty("deviceId", "FUTURE"); addProperty("schemaVersion", SyncContract.SCHEMA_VERSION + 1); addProperty("lastRev", 0)
            add("changes", JsonObject()); add("tombstones", JsonArray())
        })
        assertEquals(409, status)
        assertEquals("server_outdated", body.get("error").asString)
        assertEquals(SyncContract.SCHEMA_VERSION, body.get("serverSchemaVersion").asInt)
        assertEquals(SyncContract.SCHEMA_VERSION + 1, body.get("clientSchemaVersion").asInt)
    }

    @Test
    fun thirtyMbAssetUploadsDownloadsAndHashMatches() {
        val data = payloadForSize(30 * 1024 * 1024 + 123)
        val assetId = "w1/big.png"
        val sha = sha256(data)

        val (status, plan) = assetInit(assetId, sha, data.size.toLong())
        assertEquals(200, status, plan.toString())
        val chunkSize = plan.get("chunkSize").asInt
        assertEquals((data.size + chunkSize - 1) / chunkSize, plan.getAsJsonArray("missing").size())

        val missing = plan.getAsJsonArray("missing").map { it.asInt }
        val half = missing.size / 2
        missing.take(half).forEach { index ->
            assetChunk(plan.get("uploadId").asString, index,
                data.copyOfRange(index * chunkSize, minOf((index + 1) * chunkSize, data.size)))
        }
        // 分片续传：再 init 只缺后半
        val (status2, plan2) = assetInit(assetId, sha, data.size.toLong())
        assertEquals(200, status2)
        assertEquals(missing.drop(half), plan2.getAsJsonArray("missing").map { it.asInt })

        plan2.getAsJsonArray("missing").forEach { element ->
            val index = element.asInt
            assetChunk(plan2.get("uploadId").asString, index,
                data.copyOfRange(index * chunkSize, minOf((index + 1) * chunkSize, data.size)))
        }
        val (doneStatus, done) = assetComplete(plan2.get("uploadId").asString)
        assertEquals(200, doneStatus, done.toString())
        assertEquals(sha, done.get("sha256").asString)
        assertEquals(data.size.toLong(), done.get("size").asLong)

        val (dlStatus, downloaded) = assetDownload(assetId)
        assertEquals(200, dlStatus)
        assertEquals(data.size, downloaded.size)
        assertEquals(sha, sha256(downloaded))

        val offset = 17 * 1024 * 1024L
        val length = 6 * 1024 * 1024L
        val (partStatus, part) = assetDownload(assetId, offset, length)
        assertEquals(206, partStatus)
        assertTrue(data.copyOfRange(offset.toInt(), (offset + length).toInt()).contentEquals(part))
    }

    @Test
    fun hashMismatchRejectedAndNothingStored() {
        val data = payloadForSize(9 * 1024 * 1024)
        val assetId = "w1/broken.png"
        val sha = sha256(data)
        val plan = uploadAsset(assetId, data, corruptIndex = 1)
        val (status, body) = assetComplete(plan.get("uploadId").asString)
        assertEquals(422, status)
        assertEquals("hash_mismatch", body.get("error").asString)
        assertEquals(sha, body.get("expected").asString)

        val (missingStatus, _) = assetDownload(assetId)
        assertEquals(404, missingStatus)
        assertFalse(File(tmp, "assets/staging/${plan.get("uploadId").asString}").isDirectory)
    }

    @Test
    fun retryAfterHashMismatchSucceeds() {
        val data = payloadForSize(5 * 1024 * 1024 + 7)
        val assetId = "w1/retry.png"
        val plan = uploadAsset(assetId, data, corruptIndex = 0)
        assertEquals(422, assetComplete(plan.get("uploadId").asString).first)

        val plan2 = uploadAsset(assetId, data)
        val (status, done) = assetComplete(plan2.get("uploadId").asString)
        assertEquals(200, status, done.toString())
        val (dlStatus, downloaded) = assetDownload(assetId)
        assertEquals(200, dlStatus)
        assertEquals(sha256(data), sha256(downloaded))
    }

    @Test
    fun deletingWorkflowRemovesAssetFiles() {
        val data = payloadForSize(1024)
        val plan = uploadAsset("w1/a.png", data)
        assertEquals(200, assetComplete(plan.get("uploadId").asString).first)

        sync(JsonObject().apply {
            addProperty("deviceId", "A"); addProperty("schemaVersion", 6); addProperty("lastRev", 0)
            add("changes", JsonObject().apply {
                add("agent_workflows", JsonArray().apply { add(workflow(ts = 1000)) })
                add("workflow_assets", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("id", "w1/a.png"); addProperty("workflowId", "w1")
                        addProperty("name", "a.png"); addProperty("updatedAt", 1000)
                        addProperty("size", data.size); addProperty("sha256", sha256(data))
                        addProperty("storage", "chunked")
                    })
                })
            })
            add("tombstones", JsonArray())
        })

        sync(JsonObject().apply {
            addProperty("deviceId", "B"); addProperty("schemaVersion", 6); addProperty("lastRev", 0)
            add("changes", JsonObject())
            add("tombstones", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("tbl", "agent_workflows"); addProperty("id", "w1"); addProperty("deletedAt", 2000)
                })
            })
        })
        assertEquals(404, assetDownload("w1/a.png").first)
        assertFalse(File(tmp, "assets/files/w1").isDirectory)
    }

    @Test
    fun modelCatalogMatchesPythonShape() {
        val (status, body) = json("GET", "/api/model_catalog", null)
        assertEquals(200, status, body.toString())
        assertTrue(body.get("ok").asBoolean)
        assertTrue(body.get("catalogVersion").asInt >= 1)
        // 毫秒时间戳，旧库里的 Int 溢出值必须被归一化掉。
        assertTrue(body.get("updatedAt").asLong > 1_600_000_000_000L, body.toString())
        val providers = body.getAsJsonObject("providers")
        assertEquals(DefaultModelCatalog.PROVIDERS.keys, providers.keySet())
        val qwenLong = providers.getAsJsonArray("BAILIAN")
            .first { it.asJsonObject.get("id").asString == "qwen-long" }.asJsonObject
        assertEquals(0, qwenLong.getAsJsonArray("thinkingLevels").size())
        val glm = providers.getAsJsonArray("ZHIPU")
            .first { it.asJsonObject.get("id").asString == "glm-4.7" }.asJsonObject
        assertFalse(glm.has("thinkingLevels"))

        val version = body.get("catalogVersion").asInt
        val (unchangedStatus, unchanged) = json("GET", "/api/model_catalog?version=$version", null)
        assertEquals(200, unchangedStatus)
        assertTrue(unchanged.get("unchanged").asBoolean)
        assertEquals(version, unchanged.get("catalogVersion").asInt)
    }
}
