package com.lingji.app.data.dream

import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.lingji.app.data.db.LingjiDatabase
import com.lingji.app.data.db.entities.AgentNoticeEntity
import com.lingji.app.data.db.entities.DreamStateEntity
import com.lingji.app.data.db.entities.SayCandidateEntity
import com.lingji.app.data.sync.AgentLeaseClient
import com.lingji.app.data.sync.AgentSyncRows
import com.lingji.app.data.sync.SyncConfig
import com.lingji.app.data.sync.SyncConfigStore
import com.lingji.app.data.sync.SyncRepository
import com.lingji.app.data.sync.SyncResult
import com.lingji.app.data.sync.coordinatesAgent
import com.lingji.app.domain.dream.DreamProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** 本地互斥覆盖模型、修复、候选投递；跨设备则在同一次同步中领取租约和最新进度。 */
@Singleton
class DreamExecutionGate @Inject constructor(
    private val db: LingjiDatabase,
    private val config: SyncConfigStore,
    private val sync: SyncRepository,
    private val rows: AgentSyncRows,
    private val client: AgentLeaseClient
) {
    private val mutex = Mutex()
    private val gson = Gson()
    private class Lost : Exception()

    suspend fun <T> execute(skipped: (String) -> T, action: suspend (Ticket) -> T): T =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val target = config.loadConfig()
                if (!target.coordinatesAgent) return@withLock runLocal(target, skipped, action)
                if (!target.isValid || !client.eligible()) return@withLock skipped("本机未参与主动任务")
                val start = client.elapsedNow()
                val result = sync.syncNow(client.request("begin"))
                val reply = (result as? SyncResult.Success)?.agent
                client.received(reply)
                // 同步未建立、被拒或服务端没有返回租约时，回退到本机整理；
                // 只有服务端明确告知其他设备持有执行权时，才跳过以免重复整理。
                if (reply == null) return@withLock runLocal(target, skipped, action, fallback = true)
                if (!reply["active"].asBoolean) return@withLock skipped("其他设备正在负责主动任务")
                val ticket = Ticket(target, reply, start + reply["until"].asLong - reply["serverTime"].asLong)
                try {
                    ticket.ensureCurrent()
                    ticket.restore()
                    action(ticket)
                } catch (e: Lost) {
                    client.received(null)
                    skipped("主动执行权已变化，等待下轮同步")
                }
            }
        }

    private suspend fun <T> runLocal(
        target: SyncConfig,
        skipped: (String) -> T,
        action: suspend (Ticket) -> T,
        fallback: Boolean = false
    ): T = try {
        action(Ticket(target, null, 0, fallback))
    } catch (_: Lost) {
        skipped("同步设置已变化，等待下轮处理")
    }

    inner class Ticket internal constructor(
        private val target: SyncConfig,
        private val lease: JsonObject?,
        private val deadline: Long,
        private val fallback: Boolean = false
    ) {
        private val checkpoint = lease?.getAsJsonObject("checkpoint") ?: JsonObject()
        private val rev = lease?.get("rev")?.asLong ?: 0
        val progress = DreamProgress(checkpoint, lease?.getAsJsonArray("inputs") ?: JsonArray(), rev)
        val shared = lease != null
        private val startedAt = System.currentTimeMillis()

        fun ensureCurrent() {
            if (fallback) return
            val current = config.loadConfig()
            if (current.coordinatesAgent != shared) throw Lost()
            if (shared && (current != target || !config.allowAgent || client.elapsedNow() >= deadline)) throw Lost()
        }

        /** 首次请求和付费修复前都重查，用户可能在同步大文件或生成期间手动接管。 */
        suspend fun beforeModel() {
            ensureCurrent()
            if (lease != null) {
                val status = send(client.request("observe"))
                if (status["active"]?.asBoolean != true || status["epoch"] != lease["epoch"]) throw Lost()
                ensureCurrent()
            }
        }

        private suspend fun send(
            request: JsonObject, changes: JsonObject = JsonObject(), deletions: JsonArray = JsonArray()
        ): JsonObject = try {
            client.command(target, request, changes, deletions)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw Lost()
        }

        internal suspend fun restore() {
            if (checkpoint.size() == 0) return
            db.withTransaction { restoreSharedState() }
        }

        private suspend fun restoreSharedState() {
            checkpoint["state"]?.let {
                val state = gson.fromJson(it, DreamStateEntity::class.java)
                val local = db.dreamStateDao().getOnce()
                db.dreamStateDao().upsert(mergeState(state, local))
            }
            if (target.syncNotes && checkpoint.has("candidates")) {
                val localActive = db.sayCandidateDao().getAllOnce().filter { it.status in ACTIVE_STATUSES }
                val merged = linkedMapOf<String, SayCandidateEntity>()
                checkpoint.getAsJsonArray("candidates").forEach {
                    val candidate = gson.fromJson(it, SayCandidateEntity::class.java)
                    merged[candidate.id] = candidate
                }
                localActive.forEach { local ->
                    val remote = merged[local.id]
                    if (remote == null || local.updatedAt > remote.updatedAt) merged[local.id] = local
                }
                db.sayCandidateDao().clearActive()
                db.sayCandidateDao().restore(merged.values.toList())
                val pendingLocal = db.agentNoticeDao().getPendingOnce().filter { it.isSay() }
                val pendingMerged = linkedMapOf<String, AgentNoticeEntity>()
                checkpoint.getAsJsonArray("notices")?.forEach {
                    val n = gson.fromJson(it, AgentNoticeEntity::class.java)
                    if (n.isSay() && n.target == "user" && n.status == "pending") pendingMerged[n.id] = n
                }
                pendingLocal.filter { it.target == "user" }.forEach { local ->
                    val remote = pendingMerged[local.id]
                    if (remote == null || local.updatedAt > remote.updatedAt) pendingMerged[local.id] = local
                }
                db.agentNoticeDao().clearPendingSay()
                pendingMerged.values.forEach { db.agentNoticeDao().insert(it) }
            }
        }

        private suspend fun snapshot() {
            val state = db.dreamStateDao().getOnce()
            if (state != null) checkpoint.add("state", gson.toJsonTree(state))
            for (key in listOf("lightRev", "dailyRev")) {
                if (!checkpoint.has(key)) checkpoint.addProperty(key, rev)
            }
            if (target.syncNotes) {
                val cutoff = System.currentTimeMillis() - 30L * 86_400_000
                checkpoint.add("candidates", gson.toJsonTree(db.sayCandidateDao().getAllOnce().filter {
                    it.updatedAt >= cutoff || it.status !in setOf("SENT", "VOID")
                }))
                checkpoint.add("notices", gson.toJsonTree(db.agentNoticeDao().getPendingOnce().filter { it.isSay() }))
            }
        }

        /**
         * 只有最后一次有 5 秒上限的提交在 Room 写事务里。服务端同时验证 epoch/seq、
         * 写结果并推进进度。失权或响应丢失回滚本地，下一轮从旧 lastRev 拉取权威结果。
         */
        suspend fun <T> commit(block: suspend () -> T): T {
            if (lease == null) {
                if (fallback) return sync.exclusive { db.withTransaction { block() } }
                if (config.loadConfig().coordinatesAgent) throw Lost()
                return db.withTransaction { block() }
            }
            return sync.exclusive {
                db.withTransaction {
                    ensureCurrent()
                    val before = if (target.syncNotes) rows.rows(-1).associateBy { it.table to it.id } else emptyMap()
                    val result = block()
                    val changes = JsonObject()
                    val deletions = JsonArray()
                    fun add(table: String, row: Any) {
                        val array = changes.getAsJsonArray(table) ?: JsonArray().also { changes.add(table, it) }
                        array.add(gson.toJsonTree(row))
                    }
                    if (target.syncNotes) {
                        val after = rows.rows(-1).associateBy { it.table to it.id }
                        for ((key, row) in after) if (row != before[key]) add(row.table, row.entity)
                        for ((table, id) in before.keys - after.keys) {
                            deletions.add(JsonObject().apply {
                                addProperty("tbl", table)
                                addProperty("id", id)
                                addProperty("deletedAt", maxOf(System.currentTimeMillis(), before.getValue(table to id).updatedAt + 1))
                            })
                        }
                        db.diaryDao().getUpdatedSince(startedAt - 1).forEach { add("diary", it) }
                    }
                    if (target.syncChat) {
                        val chat = db.homeChatDao()
                        chat.getConversationsUpdatedSince(startedAt - 1).filter { it.id.startsWith("proactive:") }
                            .forEach { add("home_conversations", it) }
                        chat.getMessagesUpdatedSince(startedAt - 1).filter { it.conversation_id.startsWith("proactive:") }
                            .forEach { add("home_messages", it.copy(read_at = 0)) }
                    }
                    snapshot()
                    ensureCurrent()
                    val request = client.request("commit").apply {
                        add("epoch", lease["epoch"])
                        add("seq", lease["seq"])
                        add("checkpoint", checkpoint)
                    }
                    if (send(request, changes, deletions)["committed"]?.asBoolean != true) throw Lost()
                    result
                }
            }
        }
    }

    private fun AgentNoticeEntity.isSay() = id.startsWith("say:") || id.startsWith("urgent:")

    companion object {
        private val ACTIVE_STATUSES = setOf("POOL", "SCHEDULED", "BLOCKED", "RETRY_WAIT")

        /** 共享执行恢复时合并本机在失联期间完成的整理进度，不让旧进度回退或重做。 */
        internal fun mergeState(server: DreamStateEntity, local: DreamStateEntity?): DreamStateEntity {
            if (local == null) return server
            val quota = when {
                local.quotaDate > server.quotaDate -> local
                local.quotaDate < server.quotaDate -> server
                else -> server.copy(
                    chatQuota = maxOf(server.chatQuota, local.chatQuota),
                    chatUsed = maxOf(server.chatUsed, local.chatUsed)
                )
            }
            return server.copy(
                watermark = maxOf(server.watermark, local.watermark),
                lastDreamAt = maxOf(server.lastDreamAt, local.lastDreamAt),
                lastImportanceAt = maxOf(server.lastImportanceAt, local.lastImportanceAt),
                lastDailyAt = maxOf(server.lastDailyAt, local.lastDailyAt),
                lastDeepSleepAt = maxOf(server.lastDeepSleepAt, local.lastDeepSleepAt),
                quotaDate = quota.quotaDate,
                chatQuota = quota.chatQuota,
                chatUsed = quota.chatUsed
            )
        }
    }
}
