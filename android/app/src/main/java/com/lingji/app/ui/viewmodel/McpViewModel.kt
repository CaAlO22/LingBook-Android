package com.lingji.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lingji.app.data.db.dao.McpServerDao
import com.lingji.app.data.db.entities.McpServerEntity
import com.lingji.app.data.mcp.McpManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class McpViewModel @Inject constructor(
    private val dao: McpServerDao,
    val manager: McpManager
) : ViewModel() {

    private val _servers = MutableStateFlow<List<McpServerEntity>>(emptyList())
    val servers: StateFlow<List<McpServerEntity>> = _servers

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    fun consumeMessage() {
        _message.value = null
    }

    fun load() {
        viewModelScope.launch { _servers.value = dao.getAllOnce() }
    }

    fun save(id: String?, name: String, url: String, token: String, enabled: Boolean) {
        val trimmedName = name.trim()
        val trimmedUrl = url.trim()
        if (trimmedName.isEmpty() || trimmedUrl.isEmpty()) {
            _message.value = "名称和 URL 不能为空"
            return
        }
        if (!trimmedUrl.startsWith("http://") && !trimmedUrl.startsWith("https://")) {
            _message.value = "URL 需以 http:// 或 https:// 开头"
            return
        }
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val serverId = id ?: UUID.randomUUID().toString()
            if (id == null) {
                dao.insert(McpServerEntity(serverId, trimmedName, trimmedUrl, token.trim(), enabled, now, now))
            } else {
                dao.update(serverId, trimmedName, trimmedUrl, token.trim(), enabled, now)
                manager.disconnect(serverId)
            }
            load()
            if (enabled) {
                dao.getByIdOnce(serverId)?.let { manager.connect(it) }
            }
        }
    }

    fun toggle(server: McpServerEntity, enabled: Boolean) {
        viewModelScope.launch {
            dao.update(server.id, server.name, server.url, server.token, enabled, System.currentTimeMillis())
            if (enabled) {
                manager.connect(server.copy(enabled = true))
            } else {
                manager.disconnect(server.id)
            }
            load()
        }
    }

    fun connect(id: String) {
        viewModelScope.launch {
            val server = dao.getByIdOnce(id) ?: return@launch
            if (!manager.connect(server)) {
                _message.value = manager.states.value[id]?.message ?: "连接失败"
            }
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            manager.disconnect(id)
            dao.deleteById(id)
            load()
        }
    }
}