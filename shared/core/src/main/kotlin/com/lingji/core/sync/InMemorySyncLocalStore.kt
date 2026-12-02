package com.lingji.core.sync

/**
 * [SyncLocalStore] 的最简内存实现。
 *
 * 桌面侧在真正接入 Room/JDBC 之前用它跑通同步链路；单元测试也直接使用。
 * 注意：它不做外键级联、不重排提醒，真实实现需要在适配层补齐（见 SyncLocalStore 注释）。
 */
class InMemorySyncLocalStore : SyncLocalStore {
    private val tables = LinkedHashMap<String, LinkedHashMap<String, SyncRow>>()
    private val tombstones = LinkedHashMap<String, SyncTombstone>()
    private val modelReferences = LinkedHashSet<String>()

    override suspend fun rowsUpdatedSince(table: String, since: Long): List<SyncRow> =
        tables[table].orEmpty().values.filter { it.updatedAt > since }

    override suspend fun allRows(table: String): List<SyncRow> =
        tables[table].orEmpty().values.toList()

    override suspend fun applyRow(table: String, row: SyncRow, onlyIfNewer: Boolean): Boolean {
        val bucket = tables.getOrPut(table) { LinkedHashMap() }
        val existing = bucket[row.id]
        if (onlyIfNewer && existing != null && existing.updatedAt >= row.updatedAt) return false
        bucket[row.id] = row
        // 远端实体重新出现时撤销墓碑
        tombstones.remove(key(table, row.id))
        return true
    }

    override suspend fun localUpdatedAt(table: String, id: String): Long? =
        tables[table]?.get(id)?.updatedAt

    override suspend fun applyTombstone(
        table: String,
        tombstone: SyncTombstone,
        onlyIfNewer: Boolean
    ): Boolean {
        if (onlyIfNewer && (localUpdatedAt(table, tombstone.id) ?: -1L) >= tombstone.deletedAt) {
            return false
        }
        val removed = tables[table]?.remove(tombstone.id) != null
        tombstones[key(table, tombstone.id)] = tombstone
        return removed
    }

    override suspend fun tombstonesSince(since: Long): List<SyncTombstone> =
        tombstones.values.filter { it.deletedAt > since }

    override suspend fun deleteTombstonesOlderThan(cutoff: Long) {
        tombstones.values.removeIf { it.deletedAt < cutoff }
    }

    override suspend fun wipe(tables: List<String>) {
        tables.forEach { this.tables.remove(it) }
    }

    override suspend fun deleteTombstonesFor(tables: List<String>) {
        val set = tables.toSet()
        tombstones.values.removeIf { it.table in set }
    }

    override suspend fun clearModelReferences(removedIds: Set<String>) {
        modelReferences.removeAll(removedIds)
    }

    // ── 测试 / 桌面辅助 ──

    @Synchronized
    fun putRow(row: SyncRow) {
        tables.getOrPut(row.table) { LinkedHashMap() }[row.id] = row
    }

    @Synchronized
    fun putTombstone(tombstone: SyncTombstone) {
        tables[tombstone.table]?.remove(tombstone.id)
        tombstones[key(tombstone.table, tombstone.id)] = tombstone
    }

    @Synchronized
    fun rows(table: String): List<SyncRow> = tables[table].orEmpty().values.toList()

    @Synchronized
    fun tombstonesSnapshot(): List<SyncTombstone> = tombstones.values.toList()

    private fun key(table: String, id: String) = "$table\u0000$id"
}
