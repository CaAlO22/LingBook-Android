package com.lingji.core.sync

/** 一条待同步 / 已同步的实体。`json` 为该表整行序列化结果（字段名与 Room 实体一致）。 */
data class SyncRow(
    val table: String,
    val id: String,
    val updatedAt: Long,
    val json: String
)

/** 一条墓碑（本地删除待传播）。 */
data class SyncTombstone(
    val table: String,
    val id: String,
    val deletedAt: Long
)

/**
 * 本地存储适配层：取代 Android 版 SyncRepository 里的 11 个 DAO。
 *
 * 具体实体反序列化、外键级联、`home_messages.read_at` 归零、待办提醒重排等平台细节
 * 都留在实现方；core 只保留同步算法（收集 → 推送 → 应用 → 水位线 / 墓碑）。
 *
 * 所有方法允许在 IO 线程调用，实现方自行切换 Dispatcher。
 */
interface SyncLocalStore {
    /** 指定表中 `updatedAt > since` 的记录。 */
    suspend fun rowsUpdatedSince(table: String, since: Long): List<SyncRow>

    /** 指定表的全量记录（合并恢复的补推用）。 */
    suspend fun allRows(table: String): List<SyncRow>

    /** 应用一条远端记录；`onlyIfNewer` 时实现方需比较本地 `updatedAt`，本地更新则跳过。 */
    suspend fun applyRow(table: String, row: SyncRow, onlyIfNewer: Boolean): Boolean

    /** 本地记录的更新时间；不存在返回 null。 */
    suspend fun localUpdatedAt(table: String, id: String): Long?

    /** 应用一条远端墓碑；`onlyIfNewer` 时本地更新过则不删除。 */
    suspend fun applyTombstone(table: String, tombstone: SyncTombstone, onlyIfNewer: Boolean): Boolean

    /** 本地待传播的墓碑，`deletedAt > since`。 */
    suspend fun tombstonesSince(since: Long): List<SyncTombstone>

    /** 清理过期墓碑。 */
    suspend fun deleteTombstonesOlderThan(cutoff: Long)

    /** 覆盖本地前清空指定表。 */
    suspend fun wipe(tables: List<String>)

    /** 覆盖本地 / 覆盖云端时清空指定表的墓碑。 */
    suspend fun deleteTombstonesFor(tables: List<String>)

    /** 覆盖本地时，清理云端不存在的模型配置引用（非模型表实现方忽略）。 */
    suspend fun clearModelReferences(removedIds: Set<String>) {}
}

/** 日志抽象，取代 `android.util.Log`。 */
interface SyncLogger {
    fun d(tag: String, message: String)
    fun w(tag: String, message: String)
}

object NoopSyncLogger : SyncLogger {
    override fun d(tag: String, message: String) = Unit
    override fun w(tag: String, message: String) = Unit
}

/** 同步落库后的平台钩子。Android：重排待办闹钟；桌面：刷新 UI / 通知。 */
fun interface PostSyncHook {
    fun afterApply()
}

/** 更新源（GitHub / Gitee）令牌快照，仅在开启「访问令牌」同步时随载荷下发。 */
data class SyncTokens(
    val githubToken: String = "",
    val giteeToken: String = "",
    val updatedAt: Long = 0L
)

/** 令牌存储抽象。Android 版由 UpdateChecker 承担，桌面版可接凭据管理器。 */
interface SyncTokenStore {
    fun snapshot(): SyncTokens
    /** 应用远端令牌，返回是否真正写入。`force` 表示覆盖模式。 */
    fun apply(githubToken: String, giteeToken: String, updatedAt: Long, force: Boolean): Boolean
}

object EmptySyncTokenStore : SyncTokenStore {
    override fun snapshot(): SyncTokens = SyncTokens()
    override fun apply(githubToken: String, giteeToken: String, updatedAt: Long, force: Boolean) = false
}
