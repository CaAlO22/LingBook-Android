package com.lingji.core.sync

/**
 * 云同步协议版本。
 *
 * 服务器对同步表维护一份**硬编码白名单**（`TABLES`）：App 新增一张表或改变字段语义后，
 * 旧服务器会把新数据静默丢弃 —— 同步显示成功，换设备却发现数据没了。
 * 因此两端各有一个版本号，同步前先比对：
 *
 *  - `server < client`：**客户端拒绝本轮同步**，一个字节都不上传，设置页提示升级服务器；
 *  - `server >= client`：正常同步（旧客户端不认识的新字段本来就会忽略）。
 *
 * 何时 +1：只在**同步载荷结构变化**时（新增/删除同步表、改字段含义、改合并规则）。
 * 纯 UI 改动、客户端内部重构、新增可选接口（如模型目录）都不动它。
 */
object SyncProtocol {

    /**
     * 本端同步数据结构版本。
     *
     * v5：新增工作流（agent_workflows / workflow_nodes / workflow_assets）与
     *     lingent 对话（home_conversations / home_messages），工作流图片以 base64 内嵌；
     * v6：工作流图片改为元数据行 + 分片二进制通道（/api/asset 接口组），JSON 不再携带大图。
     */
    // v7：同步助理记忆、习惯、印象与档案线索，支持带代次的主动执行租约。
    const val SCHEMA_VERSION = 7

    /**
     * 加版本号之前的客户端 / 服务器协议按 1 处理。
     *
     * v1 客户端不认识文件夹嵌套（folders.parentId）：v2 服务器给它们的
     * 同步数据里会去掉该字段，并在这些客户端上传文件夹时保留云端已存的归属。
     */
    const val LEGACY_SCHEMA_VERSION = 1

    /** 服务端上报的版本号归一化：缺失 / 非法值按 [LEGACY_SCHEMA_VERSION] 处理。 */
    fun normalizeServerVersion(raw: Int?): Int =
        raw?.takeIf { it > 0 } ?: LEGACY_SCHEMA_VERSION

    /** 服务端版本是否满足本端要求。 */
    fun isServerCompatible(serverVersion: Int): Boolean = serverVersion >= SCHEMA_VERSION
}
