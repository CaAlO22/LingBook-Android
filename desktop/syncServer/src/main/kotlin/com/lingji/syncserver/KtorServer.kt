package com.lingji.syncserver

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.withCharset
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import java.io.File
import java.io.RandomAccessFile

private val gson = Gson()

/** 以 Python `SyncHandler` 为镜像的 Ktor 路由；错误 JSON 形状也保持一致。 */
fun buildSyncServer(
    store: SyncStore,
    token: String?,
    host: String = "127.0.0.1",
    port: Int = DEFAULT_PORT,
): EmbeddedServer<*, *> = embeddedServer(CIO, host = host, port = port) {
    syncModule(store, token)
}

const val DEFAULT_PORT = 8765

fun Application.syncModule(store: SyncStore, token: String?) {
    routing {
        get("/") { call.respondText(AdminHtml.text, ContentType.Text.Html.withCharset(Charsets.UTF_8), HttpStatusCode.OK) }
        get("/admin") { call.respondText(AdminHtml.text, ContentType.Text.Html.withCharset(Charsets.UTF_8), HttpStatusCode.OK) }

        get("/api/ping") {
            if (!call.authorized(token)) return@get call.unauthorized()
            call.respondJson(HttpStatusCode.OK, JsonObject().apply {
                addProperty("ok", true)
                addProperty("serverTime", store.now())
                addProperty("schemaVersion", SyncContract.SCHEMA_VERSION)
            })
        }

        get("/api/model_catalog") {
            if (!call.authorized(token)) return@get call.unauthorized()
            val raw = call.request.queryParameters["version"].orEmpty()
            val known = if (raw.isNotEmpty() && raw.all { it.isDigit() }) raw.toIntOrNull() else null
            call.respondJson(HttpStatusCode.OK, store.catalog(known))
        }

        get("/api/asset") {
            if (!call.authorized(token)) return@get call.unauthorized()
            val assetId = call.request.queryParameters["id"].orEmpty()
            val file = store.readiness(assetId)
            if (file == null) {
                return@get call.respondJson(HttpStatusCode.NotFound, errorJson("asset_not_found"))
            }
            val total = file.length()
            val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L
            val rawLength = call.request.queryParameters["length"]?.toLongOrNull() ?: -1L
            if (call.request.queryParameters["offset"] != null &&
                call.request.queryParameters["offset"]!!.toLongOrNull() == null
            ) {
                return@get call.respondJson(HttpStatusCode.BadRequest, errorJson("invalid offset/length"))
            }
            if (call.request.queryParameters["length"] != null &&
                call.request.queryParameters["length"]!!.toLongOrNull() == null
            ) {
                return@get call.respondJson(HttpStatusCode.BadRequest, errorJson("invalid offset/length"))
            }
            if (offset < 0 || offset > total) {
                return@get call.respondJson(HttpStatusCode.BadRequest, errorJson("invalid offset"))
            }
            val length = if (rawLength < 0 || offset + rawLength > total) total - offset else rawLength
            val status = if (offset == 0L && length == total) HttpStatusCode.OK
            else HttpStatusCode.PartialContent
            call.response.header(HttpHeaders.AcceptRanges, "bytes")
            call.response.header(
                HttpHeaders.ContentRange,
                if (total > 0) "bytes $offset-${offset + length - 1}/$total" else "bytes */0"
            )
            call.respondOutputStream(
                contentType = ContentType.Application.OctetStream,
                status = status,
                contentLength = length,
            ) {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(offset)
                    val buffer = ByteArray(256 * 1024)
                    var remaining = length
                    while (remaining > 0) {
                        val read = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (read <= 0) break
                        write(buffer, 0, read)
                        remaining -= read
                    }
                }
                flush()
            }
        }

        get("/api/admin/overview") {
            if (!call.authorized(token)) return@get call.unauthorized()
            call.respondJson(HttpStatusCode.OK, store.adminOverview())
        }
        get("/api/admin/entities") {
            if (!call.authorized(token)) return@get call.unauthorized()
            val paging = call.parsePaging() ?: return@get
            call.adminCall { store.adminEntities(call.request.queryParameters["tbl"], paging.first, paging.second, paging.third) }
        }
        get("/api/admin/tombstones") {
            if (!call.authorized(token)) return@get call.unauthorized()
            val paging = call.parsePaging() ?: return@get
            call.adminCall { store.adminTombstones(call.request.queryParameters["tbl"], paging.first, paging.second, paging.third) }
        }
        get("/api/admin/changes") {
            if (!call.authorized(token)) return@get call.unauthorized()
            val paging = call.parsePaging() ?: return@get
            call.adminCall {
                store.adminChanges(
                    call.request.queryParameters["tbl"],
                    call.request.queryParameters["action"].orEmpty(),
                    paging.first, paging.second, paging.third,
                )
            }
        }

        post("/api/admin/delete_entity") {
            if (!call.authorized(token)) return@post call.unauthorized()
            val payload = call.readJsonBody() ?: return@post
            call.adminCall {
                store.adminDeleteEntity(
                    payload.get("tbl")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                    payload.get("id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                )
            }
        }
        post("/api/admin/clear_table") {
            if (!call.authorized(token)) return@post call.unauthorized()
            val payload = call.readJsonBody() ?: return@post
            call.adminCall {
                store.adminClearTable(payload.get("tbl")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
            }
        }

        post("/api/asset/init") {
            if (!call.authorized(token)) return@post call.unauthorized()
            val payload = call.readJsonBody() ?: return@post
            val assetId = payload.get("assetId")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val sha = payload.get("sha256")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val sizeElement = payload.get("size")
            val size = sizeElement?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
            call.assetCall { store.assetInit(assetId, sha, size) }
        }
        post("/api/asset/complete") {
            if (!call.authorized(token)) return@post call.unauthorized()
            val payload = call.readJsonBody() ?: return@post
            call.assetCall {
                store.assetComplete(payload.get("uploadId")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
            }
        }

        put("/api/asset/chunk") {
            if (!call.authorized(token)) return@put call.unauthorized()
            val length = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: -1L
            if (length < 0 || length > SyncContract.ASSET_CHUNK_SIZE + 1024 * 1024) {
                return@put call.respondJson(HttpStatusCode.BadRequest, errorJson("bad content length"))
            }
            val body = call.receiveChannel().readRemaining().readByteArray()
            val uploadId = call.request.queryParameters["uploadId"].orEmpty()
            val index = call.request.queryParameters["index"]?.toIntOrNull() ?: -1
            val chunkSha = call.request.headers["X-Chunk-Sha256"]
            call.assetCall { store.assetPutChunk(uploadId, index, body, chunkSha) }
        }

        post("/api/sync") {
            if (!call.authorized(token)) return@post call.unauthorized()
            val payload = call.readJsonBody() ?: return@post
            val clientSchema = payload.get("schemaVersion")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asInt?.takeIf { it >= 1 } ?: 1
            if (clientSchema > SyncContract.SCHEMA_VERSION) {
                return@post call.respondJson(HttpStatusCode.Conflict, JsonObject().apply {
                    addProperty("ok", false)
                    addProperty("error", "server_outdated")
                    addProperty("serverSchemaVersion", SyncContract.SCHEMA_VERSION)
                    addProperty("clientSchemaVersion", clientSchema)
                })
            }
            val deviceId = payload.get("deviceId")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (deviceId.isEmpty()) {
                return@post call.respondJson(HttpStatusCode.BadRequest, errorJson("deviceId required"))
            }
            val lastRev = payload.get("lastRev")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asLong?.takeIf { it >= 0 } ?: 0L
            val changes = payload.get("changes") as? JsonObject
            val tombstones = payload.get("tombstones") as? JsonArray ?: JsonArray()
            try {
                val agent = payload.get("agent")
                if (agent != null && !agent.isJsonObject) throw ApiError(400, "invalid_agent", "expected object")
                val result = store.sync(deviceId, lastRev, changes, tombstones, clientSchema, agent as? JsonObject)
                result.addProperty("schemaVersion", SyncContract.SCHEMA_VERSION)
                call.respondJson(HttpStatusCode.OK, result)
            } catch (e: ApiError) {
                call.respondJson(HttpStatusCode.fromValue(e.status), errorJson(e.code))
            } catch (t: Throwable) {
                call.respondJson(HttpStatusCode.InternalServerError, serverError(t))
            }
        }

        post("/api/sync/reset") {
            if (!call.authorized(token)) return@post call.unauthorized()
            val payload = call.readJsonBody() ?: return@post
            val clientSchema = payload.get("schemaVersion")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asInt?.takeIf { it >= 1 } ?: 1
            if (clientSchema > SyncContract.SCHEMA_VERSION) {
                return@post call.respondJson(HttpStatusCode.Conflict, JsonObject().apply {
                    addProperty("ok", false)
                    addProperty("error", "server_outdated")
                    addProperty("serverSchemaVersion", SyncContract.SCHEMA_VERSION)
                    addProperty("clientSchemaVersion", clientSchema)
                })
            }
            val deviceId = payload.get("deviceId")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (deviceId.isEmpty()) {
                return@post call.respondJson(HttpStatusCode.BadRequest, errorJson("deviceId required"))
            }
            val tablesElement = payload.get("tables")
            if (tablesElement != null && !tablesElement.isJsonArray) {
                return@post call.respondJson(HttpStatusCode.BadRequest, errorJson("tables must be an array"))
            }
            val tables = (tablesElement as? JsonArray)?.mapNotNull {
                it.takeIf { e -> e.isJsonPrimitive }?.asString
            } ?: emptyList()
            try {
                val result = store.reset(tables, deviceId)
                result.addProperty("schemaVersion", SyncContract.SCHEMA_VERSION)
                call.respondJson(HttpStatusCode.OK, result)
            } catch (e: ApiError) {
                call.respondJson(HttpStatusCode.fromValue(e.status), errorJson(e.code))
            } catch (t: Throwable) {
                call.respondJson(HttpStatusCode.InternalServerError, serverError(t))
            }
        }
    }
}

// ── 工具 ──

private fun ApplicationCall.authorized(token: String?): Boolean {
    if (token.isNullOrEmpty()) return true
    return request.headers[HttpHeaders.Authorization] == "Bearer $token"
}

private suspend fun ApplicationCall.unauthorized() =
    respondJson(HttpStatusCode.Unauthorized, errorJson("unauthorized"))

private suspend fun ApplicationCall.respondJson(status: HttpStatusCode, payload: JsonObject) {
    respondText(gson.toJson(payload), ContentType.Application.Json.withCharset(Charsets.UTF_8), status)
}

private fun errorJson(code: String): JsonObject = JsonObject().apply {
    addProperty("ok", false)
    addProperty("error", code)
}

private fun serverError(t: Throwable): JsonObject = JsonObject().apply {
    addProperty("ok", false)
    addProperty("error", t.message ?: t.javaClass.simpleName)
}

/** 读取 JSON body；超出 64 MB / 非法 JSON 时已回包并返回 null。 */
private suspend fun ApplicationCall.readJsonBody(): JsonObject? {
    val length = request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L
    if (length <= 0 || length > SyncContract.MAX_BODY_BYTES) {
        respondJson(HttpStatusCode.BadRequest, errorJson("bad content length"))
        return null
    }
    val text = receiveText()
    val parsed = runCatching { JsonParser.parseString(text) }.getOrNull()
    if (parsed == null || !parsed.isJsonObject) {
        respondJson(HttpStatusCode.BadRequest, errorJson("invalid json"))
        return null
    }
    return parsed.asJsonObject
}

/** 管理台分页参数：返回 (q, limit, offset)；非法时回包并返回 null。 */
private suspend fun ApplicationCall.parsePaging(): Triple<String, Int, Int>? {
    val limit = request.queryParameters["limit"]?.toIntOrNull() ?: 50
    val offset = request.queryParameters["offset"]?.toIntOrNull() ?: 0
    if ((request.queryParameters["limit"] != null && request.queryParameters["limit"]!!.toIntOrNull() == null) ||
        (request.queryParameters["offset"] != null && request.queryParameters["offset"]!!.toIntOrNull() == null)
    ) {
        respondJson(HttpStatusCode.BadRequest, errorJson("invalid limit/offset"))
        return null
    }
    return Triple(request.queryParameters["q"].orEmpty(), limit, offset)
}

private suspend fun ApplicationCall.adminCall(block: () -> JsonObject) {
    try {
        respondJson(HttpStatusCode.OK, block())
    } catch (e: IllegalArgumentException) {
        respondJson(HttpStatusCode.BadRequest, errorJson(e.message ?: "bad request"))
    } catch (t: Throwable) {
        respondJson(HttpStatusCode.InternalServerError, serverError(t))
    }
}

private suspend fun ApplicationCall.assetCall(block: () -> JsonObject) {
    try {
        respondJson(HttpStatusCode.OK, block())
    } catch (e: ApiError) {
        val payload = JsonObject().apply {
            addProperty("ok", false)
            addProperty("error", e.code)
            addProperty("message", e.message.orEmpty())
            e.extra.forEach { (key, value) ->
                when (value) {
                    is Number -> addProperty(key, value)
                    is Boolean -> addProperty(key, value)
                    is String -> addProperty(key, value)
                    is List<*> -> add(key, JsonArray().apply {
                        value.forEach { item ->
                            when (item) {
                                is Number -> add(item as Number)
                                is String -> add(item as String)
                                else -> add(gson.toJsonTree(item))
                            }
                        }
                    })
                    else -> add(key, gson.toJsonTree(value))
                }
            }
        }
        respondJson(HttpStatusCode.fromValue(e.status), payload)
    } catch (t: Throwable) {
        respondJson(HttpStatusCode.InternalServerError, serverError(t))
    }
}
