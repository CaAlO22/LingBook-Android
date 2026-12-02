package com.lingji.app.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import com.lingji.app.data.permissions.StartupPermissionGuide
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/**
 * 信息岛：3.0 更新后的启动权限体检。
 * 版本更新后首次打开应用检查一次，缺失项非空时弹出引导；用户处理完返回应用会自动复检。
 */
@HiltViewModel
class StartupPermissionViewModel @Inject constructor(
    @ApplicationContext private val context: Context
) : ViewModel() {

    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible

    private val _items = MutableStateFlow<List<StartupPermissionGuide.Item>>(emptyList())
    val items: StateFlow<List<StartupPermissionGuide.Item>> = _items

    private var checkedThisLaunch = false

    fun onAppOpened() {
        if (checkedThisLaunch) return
        checkedThisLaunch = true
        if (!StartupPermissionGuide.shouldCheckOnLaunch(context)) return
        StartupPermissionGuide.markChecked(context)
        refresh()
        _visible.value = _items.value.isNotEmpty()
    }

    /** 从系统设置或权限弹窗返回后重新体检，已开启的条目实时移除，全部开启自动关闭。 */
    fun refresh() {
        _items.value = StartupPermissionGuide.missingItems(context)
        if (_items.value.isEmpty()) _visible.value = false
    }

    fun dismiss() {
        _visible.value = false
    }
}
