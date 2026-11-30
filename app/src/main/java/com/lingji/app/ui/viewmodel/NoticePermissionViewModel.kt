package com.lingji.app.ui.viewmodel

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lingji.app.data.dream.DreamScheduler
import com.lingji.app.data.reminder.NoticePermissionHelper
import com.lingji.app.data.reminder.NoticeScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class NoticePermissionViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val noticeScheduler: NoticeScheduler,
    private val dreamScheduler: DreamScheduler
) : ViewModel() {

    private val _showGuidance = MutableStateFlow(false)
    val showGuidance: StateFlow<Boolean> = _showGuidance

    /** 应用打开：补执行到期的 self 通知（保底轨），并按需弹一次权限引导。 */
    fun onAppOpened() {
        viewModelScope.launch {
            noticeScheduler.deliverDueSelfNotices()
            dreamScheduler.onAppOpened()
        }
        _showGuidance.value = NoticePermissionHelper.shouldShowGuidance(context)
    }

    fun guidanceIntent(): Intent =
        NoticePermissionHelper.autoStartIntent(context)
            ?: NoticePermissionHelper.batteryOptimizationIntent(context)

    fun dismissGuidance() {
        NoticePermissionHelper.markGuided(context)
        _showGuidance.value = false
    }
}