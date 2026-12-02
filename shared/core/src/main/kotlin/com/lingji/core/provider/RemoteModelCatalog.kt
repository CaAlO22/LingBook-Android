package com.lingji.core.provider

/**
 * 云端下发的模型目录快照（进程内，纯 JVM 实现）。
 *
 * 与 Android 版保持同一语义：服务器 `model_catalog` 是模型列表的唯一可维护来源，
 * 客户端同步拉取后写入这里，[ProviderRegistry] 优先使用这里的列表，取不到再回落到内置列表。
 *
 * 差异说明：Android 版用 `mutableStateOf` 持有快照以便 Compose 重组；core 不依赖 Compose，
 * 改为 `@Volatile` 快照 + 轮询/显式刷新。桌面 UI 需要响应式时在适配层桥接到自己的状态容器。
 */
object RemoteModelCatalog {

    /** 当前生效的目录。 */
    data class Snapshot(
        val version: Int = 0,
        val updatedAt: Long = 0L,
        /** key 为 `APIProvider` 枚举名（OPENAI / DOUBAO / ...）。 */
        val models: Map<String, List<ProviderModel>> = emptyMap()
    )

    @Volatile
    var snapshot: Snapshot = Snapshot()
        private set

    /** 某个供应商的云端模型列表；没下发过（或下发为空）时返回 null，由调用方回落到内置列表。 */
    fun modelsFor(providerId: String): List<ProviderModel>? =
        snapshot.models[providerId]?.takeIf { it.isNotEmpty() }

    @Synchronized
    fun apply(models: Map<String, List<ProviderModel>>, version: Int, updatedAt: Long) {
        snapshot = Snapshot(
            version = version,
            updatedAt = updatedAt,
            // 空列表等同于「未下发」，留着会让下拉框变空
            models = models.filterValues { it.isNotEmpty() }
        )
    }

    @Synchronized
    fun clear() {
        snapshot = Snapshot()
    }
}
