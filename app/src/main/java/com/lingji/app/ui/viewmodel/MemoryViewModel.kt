package com.lingji.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.domain.tool.memory.MemoryTools
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class MemoryViewModel @Inject constructor(
    private val dao: AgentMemoryDao
) : ViewModel() {

    private val _memories = MutableStateFlow<List<AgentMemoryEntity>>(emptyList())
    val memories: StateFlow<List<AgentMemoryEntity>> = _memories

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    fun consumeMessage() {
        _message.value = null
    }

    fun load() {
        viewModelScope.launch { _memories.value = dao.getAllOnce() }
    }

    fun save(id: String?, content: String, category: String) {
        val text = content.trim()
        if (text.isEmpty()) {
            _message.value = "内容不能为空"
            return
        }
        if (category !in MemoryTools.CATEGORIES) {
            _message.value = "类别无效"
            return
        }
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            if (id == null) {
                if (category == MemoryTools.PROFILE_CATEGORY &&
                    dao.countByCategory(MemoryTools.PROFILE_CATEGORY) >= 20
                ) {
                    _message.value = "档案已满（20 条），请先合并或删除旧条目"
                    return@launch
                }
                dao.insert(AgentMemoryEntity(UUID.randomUUID().toString(), text, category, now, now))
            } else {
                dao.update(id, text, category, now)
            }
            load()
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            dao.deleteById(id)
            load()
        }
    }
}