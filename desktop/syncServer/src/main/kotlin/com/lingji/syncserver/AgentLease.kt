package com.lingji.syncserver

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.sql.Connection

/** 一份同步库只有一个执行者。与 SyncStore 的实体变更共用写事务，不能由普通 LWW 覆盖。 */
internal class AgentLease {
    var owner = ""
    var label = ""
    var epoch = 0L
    var until = 0L
    var seq = 0L
    var preferred = ""
    var preferUntil = 0L
    var begunUntil = 0L
    var begun = false
    var checkpoint = JsonObject()

    companion object {
        private const val TTL = 600_000L
        private const val INPUTS = "('subjects','notebook_pages','fragments','todo_items','home_messages','agent_workflows')"
        private val gson = Gson()

        fun apply(c: Connection, req: JsonObject, rev: Int, now: Long): JsonObject {
            val who = req.get("instance")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val op = req.get("op")?.takeIf { it.isJsonPrimitive }?.asString
            if (!who.matches(Regex("[a-zA-Z0-9_-]{1,80}")) ||
                op !in setOf("observe", "acquire", "release", "take", "prefer", "auto", "begin", "commit")
            ) throw ApiError(400, "invalid_agent", "invalid instance or operation")
            val s = c.createStatement().use { st ->
                st.executeQuery("SELECT data FROM agent_control WHERE id=1").use { rs ->
                    if (rs.next()) gson.fromJson(rs.getString(1), AgentLease::class.java) else AgentLease()
                }
            }
            if (now >= s.begunUntil) s.begun = false
            if (now >= s.until) {
                s.owner = ""
                s.until = 0
            }
            when (op) {
                "commit" -> {
                    if (s.owner != who || req.get("epoch")?.asLong != s.epoch ||
                        req.get("seq")?.asLong != s.seq || !s.begun
                    ) throw ApiError(412, "agent_stale", "lease expired or superseded")
                    s.checkpoint = req.get("checkpoint") as? JsonObject
                        ?: throw ApiError(400, "invalid_checkpoint", "expected object")
                    s.begun = false
                }
                "release" -> {
                    if (s.owner == who) {
                        s.owner = ""
                        s.until = 0
                        s.begun = false
                    }
                    if (s.preferred == who) s.preferUntil = 0
                }
                "auto" -> {
                    s.preferred = ""
                    s.preferUntil = 0
                }
                "acquire", "take", "prefer", "begin" -> {
                    if (op == "prefer") s.preferred = who
                    if (s.preferred == who) s.preferUntil = now + TTL
                    val free = s.owner.isEmpty() && (s.preferred == who || now >= s.preferUntil)
                    val preferredReady = s.preferred == who && !s.begun
                    if (s.owner != who && (free || op == "take" || preferredReady)) {
                        s.owner = who
                        s.epoch++
                        s.begun = false
                    }
                    if (s.owner == who) {
                        s.until = now + TTL
                        s.label = req.get("label")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().take(48)
                    }
                }
            }
            val active = s.owner == who
            val out = JsonObject().apply {
                addProperty("owner", s.owner)
                addProperty("label", if (s.owner.isEmpty()) "" else s.label)
                addProperty("epoch", s.epoch)
                addProperty("until", s.until)
                addProperty("preferred", s.preferred)
                addProperty("active", active)
                addProperty("serverTime", now)
            }
            val cp = s.checkpoint
            val light = cp.get("lightRev")?.asLong ?: rev.toLong()
            if (op == "begin" && active) {
                s.begun = true
                s.begunUntil = s.until
                out.addProperty("seq", ++s.seq)
                out.add("checkpoint", cp)
                out.addProperty("rev", rev)
                val inputs = JsonArray()
                c.prepareStatement("SELECT rev,tbl,id,updated_at FROM entities WHERE rev>? AND tbl IN $INPUTS ORDER BY rev").use { ps ->
                    ps.setLong(1, minOf(light, cp.get("dailyRev")?.asLong ?: rev.toLong()))
                    ps.executeQuery().use { rs ->
                        while (rs.next()) inputs.add(JsonArray().apply {
                            add(rs.getLong(1))
                            add(rs.getString(2))
                            add(rs.getString(3))
                            add(rs.getLong(4))
                        })
                    }
                }
                out.add("inputs", inputs)
            }
            if (active && op == "acquire") {
                c.prepareStatement("SELECT 1 FROM entities WHERE rev>? AND tbl IN $INPUTS LIMIT 1").use { ps ->
                    ps.setLong(1, light)
                    ps.executeQuery().use { out.addProperty("pending", cp.get("lightPending")?.asBoolean == true || it.next()) }
                    out.addProperty("dailyPending", cp.get("dailyPending")?.asBoolean == true)
                }
                out.addProperty("dailyDate", cp.get("dailyDate")?.asString.orEmpty())
                out.addProperty("lastDeepSleepAt", cp.getAsJsonObject("state")?.get("lastDeepSleepAt")?.asLong ?: 0L)
            }
            if (op != "observe") {
                c.prepareStatement("INSERT OR REPLACE INTO agent_control(id,data) VALUES(1,?)").use { ps ->
                    ps.setString(1, gson.toJson(s))
                    ps.executeUpdate()
                }
            }
            return out
        }
    }
}
