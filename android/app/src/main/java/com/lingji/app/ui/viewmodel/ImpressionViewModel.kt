package com.lingji.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lingji.app.data.db.dao.ImpressionDao
import com.lingji.app.data.db.entities.ImpressionEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 印象卡只服务于透明展示；不接入提示词、工具或任何行为决策。 */
@HiltViewModel
class ImpressionViewModel @Inject constructor(
    private val impressionDao: ImpressionDao
) : ViewModel() {

    private val _impression = MutableStateFlow<ImpressionEntity?>(null)
    val impression: StateFlow<ImpressionEntity?> = _impression

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _impression.value = impressionDao.getLatestActive()
        }
    }

    fun dismiss() {
        val current = _impression.value ?: return
        viewModelScope.launch {
            impressionDao.dismiss(current.id, System.currentTimeMillis())
            _impression.value = null
        }
    }

    fun correct(text: String) {
        val current = _impression.value ?: return
        val corrected = text.trim().take(280)
        if (corrected.isEmpty()) return
        viewModelScope.launch {
            impressionDao.correct(current.id, corrected, System.currentTimeMillis())
            _impression.value = current.copy(
                text = corrected,
                userCorrected = true,
                updatedAt = System.currentTimeMillis()
            )
        }
    }
}
