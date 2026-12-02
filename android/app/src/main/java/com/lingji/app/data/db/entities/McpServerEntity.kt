package com.lingji.app.data.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 用户配置的 MCP 服务器（Streamable HTTP 传输）。token 可选，作为 Bearer 认证。 */
@Entity(tableName = "mcp_servers")
data class McpServerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val url: String,
    val token: String,
    val enabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long
)